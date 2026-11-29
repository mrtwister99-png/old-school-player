use std::fs::File;
use std::path::PathBuf;

use oldschool_core::library::{norm, read_cover, read_meta, Library, SCHEMA_VERSION};
use serde_json::{json, Value};

fn fx(name: &str) -> PathBuf {
    PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("../tests/fixtures/library").join(name)
}

const FILES: &[(&str, &str)] = &[
    ("a1_rano.mp3", "Album"),
    ("a2_vecer.flac", "Album"),
    ("bez_tagu.mp3", "Volné/Pokus"),
    ("poskozeny_tag.mp3", ""),
];

/// Simuluje sken Androidu: pro každý soubor scan_check a případně read_meta + upsert.
fn scan(lib: &mut Library, root: i64, files: &[(&str, &str)], completed: bool) -> (usize, Value) {
    let scan_id = lib.call("scan_begin", &json!({"rootId": root})).unwrap()["scanId"].as_i64().unwrap();
    let mut reads = 0;
    for (name, folder) in files {
        let path = fx(name);
        let md = std::fs::metadata(&path).unwrap();
        let uri = format!("content://test/{folder}/{name}");
        let base = json!({"uri": uri, "rootId": root, "scanId": scan_id, "size": md.len(), "mtime": 1000,
                          "folder": folder, "fileName": name, "ext": name.rsplit('.').next().unwrap(), "now": 1});
        let need = lib.call("scan_check", &base).unwrap()["needsRead"].as_bool().unwrap();
        if need {
            reads += 1;
            let meta = read_meta(File::open(&path).unwrap());
            lib.scan_upsert(&base, &meta).unwrap();
        }
    }
    let fin = lib.call("scan_finish", &json!({"rootId": root, "scanId": scan_id, "completed": completed, "now": 2})).unwrap();
    (reads, fin)
}

fn count(v: &Value) -> usize {
    v.as_array().unwrap().len()
}

#[test]
fn reads_tags_and_cover() {
    let m = read_meta(File::open(fx("a1_rano.mp3")).unwrap());
    assert_eq!(m.title.as_deref(), Some("Ráno"));
    assert_eq!(m.artist.as_deref(), Some("Žluťoučký Kůň"));
    assert_eq!(m.album.as_deref(), Some("Testovací album"));
    assert_eq!(m.track_no, Some(1));
    assert_eq!(m.year, Some(2021));
    assert!(m.has_embedded_art);
    assert!(m.duration_ms.unwrap() > 900);
    let cover = read_cover(File::open(fx("a1_rano.mp3")).unwrap()).expect("vložený obal");
    assert_eq!(&cover[1..4], b"PNG");

    let f = read_meta(File::open(fx("a2_vecer.flac")).unwrap());
    assert_eq!(f.title.as_deref(), Some("Večer"));
    assert_eq!(f.track_no, Some(2));
    assert!(!f.has_embedded_art);
    assert!(read_cover(File::open(fx("a2_vecer.flac")).unwrap()).is_none());
}

#[test]
fn corrupted_tag_does_not_break_scan() {
    // Nesmí panikařit. Tolerantní parser může ze smetí přečíst „název“ – ten ale nesmí
    // obsahovat řídicí znaky; délka zvuku se přečte i tak.
    let m = read_meta(File::open(fx("poskozeny_tag.mp3")).unwrap());
    assert_eq!(m.title, None, "binární smetí se jako název nepoužije");
    assert!(m.tag_error.is_some(), "nečitelný tag je zaznamenán");
    assert!(m.duration_ms.is_some(), "délka zvuku se přečte i tak");
    assert!(oldschool_core::library::plausible_text("Žluťoučký Kůň – Ráno (live) #2"));
    assert!(!oldschool_core::library::plausible_text("!$'*-0369<?BEHKNQTWZ]`cfilorux{~ ¢¥¨«®±´"));
    let mut lib = Library::open_in_memory().unwrap();
    let root = lib.call("root_add", &json!({"uri": "content://test", "name": "Test", "now": 1})).unwrap()["id"].as_i64().unwrap();
    scan(&mut lib, root, FILES, true);
    let tracks = lib.call("tracks", &json!({})).unwrap();
    assert_eq!(count(&tracks), 4, "i soubor s poškozeným tagem je v knihovně");
    assert!(tracks.as_array().unwrap().iter().any(|t| t["title"] == "bez_tagu"), "bez tagu: název souboru jako fallback");
    assert!(tracks.as_array().unwrap().iter().any(|t| t["title"] == "poskozeny_tag"), "nečitelný tag: název souboru");
    assert_eq!(lib.call("stats", &json!({})).unwrap()["tagErrors"], 1);
}

#[test]
fn rescan_does_not_duplicate_and_skips_unchanged() {
    let mut lib = Library::open_in_memory().unwrap();
    let root = lib.call("root_add", &json!({"uri": "content://test", "name": "Test", "now": 1})).unwrap()["id"].as_i64().unwrap();
    let (reads1, _) = scan(&mut lib, root, FILES, true);
    let (reads2, _) = scan(&mut lib, root, FILES, true);
    assert_eq!(reads1, 4);
    assert_eq!(reads2, 0, "nezměněné soubory se podruhé nečtou");
    let stats = lib.call("stats", &json!({})).unwrap();
    assert_eq!(stats["tracks"], 4);
    assert_eq!(stats["albums"], 1);
    assert_eq!(stats["artists"], 1);
    // Druhé přidání stejné složky nevytvoří nový kořen.
    let again = lib.call("root_add", &json!({"uri": "content://test", "name": "Test", "now": 3})).unwrap()["id"].as_i64().unwrap();
    assert_eq!(again, root);
}

#[test]
fn missing_files_hide_only_after_complete_scan_and_keep_playlists() {
    let mut lib = Library::open_in_memory().unwrap();
    let root = lib.call("root_add", &json!({"uri": "content://test", "name": "Test", "now": 1})).unwrap()["id"].as_i64().unwrap();
    scan(&mut lib, root, FILES, true);
    let ids: Vec<i64> = lib.call("tracks", &json!({})).unwrap().as_array().unwrap().iter().map(|t| t["id"].as_i64().unwrap()).collect();
    let pl = lib.call("playlist_create", &json!({"name": "Moje", "now": 1})).unwrap()["id"].as_i64().unwrap();
    lib.call("playlist_add", &json!({"id": pl, "trackIds": ids})).unwrap();

    // Přerušený sken (složka nedostupná) nic neskryje.
    scan(&mut lib, root, &FILES[..1], false);
    assert_eq!(lib.call("stats", &json!({})).unwrap()["tracks"], 4);

    // Úplný sken bez dvou souborů je skryje, ale playlist má pořád 4 položky.
    let (_, fin) = scan(&mut lib, root, &FILES[..2], true);
    assert_eq!(fin["hidden"], 2);
    assert_eq!(lib.call("stats", &json!({})).unwrap()["tracks"], 2);
    let items = lib.call("playlist_items", &json!({"id": pl})).unwrap();
    assert_eq!(count(&items["items"]), 4);
    assert_eq!(items["items"].as_array().unwrap().iter().filter(|i| i["available"] == false).count(), 2);

    // Soubor se vrátí → znovu dostupný, stejné id.
    scan(&mut lib, root, FILES, true);
    let ids2: Vec<i64> = lib.call("tracks", &json!({})).unwrap().as_array().unwrap().iter().map(|t| t["id"].as_i64().unwrap()).collect();
    let mut a = ids.clone();
    let mut b = ids2.clone();
    a.sort();
    b.sort();
    assert_eq!(a, b);
}

#[test]
fn search_ignores_case_and_diacritics() {
    let mut lib = Library::open_in_memory().unwrap();
    let root = lib.call("root_add", &json!({"uri": "content://test", "name": "Test", "now": 1})).unwrap()["id"].as_i64().unwrap();
    scan(&mut lib, root, FILES, true);
    assert_eq!(count(&lib.call("tracks", &json!({"q": "kun"})).unwrap()), 2);
    assert_eq!(count(&lib.call("tracks", &json!({"q": "VECER"})).unwrap()), 1);
    assert_eq!(count(&lib.call("tracks", &json!({"q": "pokus"})).unwrap()), 1, "hledá i ve složce");
    assert_eq!(count(&lib.call("tracks", &json!({"q": "100%"})).unwrap()), 0);
    assert_eq!(count(&lib.call("albums", &json!({"q": "testovaci"})).unwrap()), 1);
    assert_eq!(count(&lib.call("artists", &json!({"q": "zlutoucky"})).unwrap()), 1);
    assert_eq!(norm("  Žluťoučký KŮŇ "), "zlutoucky kun");
}

#[test]
fn browsing_albums_artists_folders() {
    let mut lib = Library::open_in_memory().unwrap();
    let root = lib.call("root_add", &json!({"uri": "content://test", "name": "Test", "now": 1})).unwrap()["id"].as_i64().unwrap();
    scan(&mut lib, root, FILES, true);
    let album = &lib.call("albums", &json!({})).unwrap()[0];
    assert_eq!(album["trackCount"], 2);
    assert_eq!(album["year"], 2021);
    let at = lib.call("album_tracks", &json!({"id": album["id"]})).unwrap();
    assert_eq!(at[0]["title"], "Ráno");
    assert_eq!(at[1]["title"], "Večer");
    let artist = &lib.call("artists", &json!({})).unwrap()[0];
    assert_eq!(count(&lib.call("artist_tracks", &json!({"id": artist["id"]})).unwrap()), 2);

    let top = lib.call("folders", &json!({"rootId": root, "path": ""})).unwrap();
    let names: Vec<&str> = top["folders"].as_array().unwrap().iter().map(|f| f["name"].as_str().unwrap()).collect();
    assert_eq!(names, vec!["Album", "Volné"]);
    assert_eq!(count(&top["tracks"]), 1, "poškozený soubor leží přímo v kořeni");
    let volne = lib.call("folders", &json!({"rootId": root, "path": "Volné"})).unwrap();
    assert_eq!(volne["folders"][0]["path"], "Volné/Pokus");
    assert_eq!(count(&volne["tracks"]), 0);
    assert_eq!(count(&lib.call("folders", &json!({"rootId": root, "path": "Volné/Pokus"})).unwrap()["tracks"]), 1);

    let covers = lib.call("covers_needed", &json!({})).unwrap();
    assert_eq!(count(&covers), 1);
    assert!(covers[0]["embeddedUri"].as_str().unwrap().ends_with("a1_rano.mp3"));
    lib.call("cover_set", &json!({"albumId": album["id"], "found": true})).unwrap();
    assert_eq!(count(&lib.call("covers_needed", &json!({})).unwrap()), 0);
    assert_eq!(lib.call("albums", &json!({})).unwrap()[0]["cover"], 1);
    lib.call("covers_reset", &json!({})).unwrap();
    assert_eq!(count(&lib.call("covers_needed", &json!({})).unwrap()), 1, "po smazání cache se obal hledá znovu");
}

#[test]
fn playlist_order_survives_reopen() {
    let dir = std::env::temp_dir().join(format!("osp-lib-{}", std::process::id()));
    std::fs::create_dir_all(&dir).unwrap();
    let path = dir.join("library.db");
    let _ = std::fs::remove_file(&path);
    let path_s = path.to_str().unwrap();
    let pl;
    {
        let mut lib = Library::open(path_s).unwrap();
        assert_eq!(lib.schema_version(), SCHEMA_VERSION);
        let root = lib.call("root_add", &json!({"uri": "content://test", "name": "Test", "now": 1})).unwrap()["id"].as_i64().unwrap();
        scan(&mut lib, root, FILES, true);
        let ids: Vec<i64> = lib.call("tracks", &json!({"sort": "title"})).unwrap().as_array().unwrap().iter().map(|t| t["id"].as_i64().unwrap()).collect();
        pl = lib.call("playlist_create", &json!({"name": "Pořadí", "now": 1})).unwrap()["id"].as_i64().unwrap();
        lib.call("playlist_add", &json!({"id": pl, "trackIds": ids})).unwrap();
        // Stejná skladba smí být v playlistu dvakrát.
        lib.call("playlist_add", &json!({"id": pl, "trackIds": [ids[0]]})).unwrap();
        let items = lib.call("playlist_items", &json!({"id": pl})).unwrap();
        let last = items["items"][4]["itemId"].as_i64().unwrap();
        lib.call("playlist_move_item", &json!({"itemId": last, "to": 0})).unwrap();
        let second = items["items"][1]["itemId"].as_i64().unwrap();
        lib.call("playlist_remove_item", &json!({"itemId": second})).unwrap();
        assert!(lib.call("playlist_create", &json!({"name": "   "})).is_err());
    }
    let mut lib = Library::open(path_s).unwrap(); // „restart aplikace“
    let items = lib.call("playlist_items", &json!({"id": pl})).unwrap();
    let titles: Vec<&str> = items["items"].as_array().unwrap().iter().map(|i| i["title"].as_str().unwrap()).collect();
    let positions: Vec<i64> = items["items"].as_array().unwrap().iter().map(|i| i["position"].as_i64().unwrap()).collect();
    assert_eq!(positions, vec![0, 1, 2, 3]);
    assert_eq!(titles.len(), 4);
    assert_eq!(titles[0], titles[1], "přesunutá kopie první skladby je teď první, původní druhá");
    assert_eq!(items["name"], "Pořadí");
    drop(lib);
    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn migrations_are_idempotent() {
    let dir = std::env::temp_dir().join(format!("osp-mig-{}", std::process::id()));
    std::fs::create_dir_all(&dir).unwrap();
    let p = dir.join("m.db");
    let _ = std::fs::remove_file(&p);
    for _ in 0..3 {
        let lib = Library::open(p.to_str().unwrap()).unwrap();
        assert_eq!(lib.schema_version(), SCHEMA_VERSION);
    }
    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn replaygain_and_lyrics_link() {
    let m = read_meta(File::open(fx("replaygain.mp3")).unwrap());
    assert_eq!(m.rg_track_gain, Some(-7.25));
    assert_eq!(m.rg_track_peak, Some(0.988));
    assert_eq!(m.rg_album_gain, Some(-6.1));
    assert_eq!(oldschool_core::library::parse_rg_number("+1,5 dB"), Some(1.5));

    let mut lib = Library::open_in_memory().unwrap();
    let root = lib.call("root_add", &json!({"uri": "content://t", "name": "T"})).unwrap()["id"].as_i64().unwrap();
    let scan_id = lib.call("scan_begin", &json!({"rootId": root})).unwrap()["scanId"].as_i64().unwrap();
    let a = json!({"uri": "content://t/rg", "rootId": root, "scanId": scan_id, "size": 1, "mtime": 1,
                   "folder": "", "fileName": "replaygain.mp3", "ext": "mp3", "lrcUri": "content://t/rg.lrc"});
    lib.scan_upsert(&a, &m).unwrap();
    lib.call("scan_finish", &json!({"rootId": root, "scanId": scan_id, "completed": true})).unwrap();
    let id = lib.call("tracks", &json!({})).unwrap()[0]["id"].as_i64().unwrap();
    let t = &lib.call("tracks_by_ids", &json!({"ids": [id]})).unwrap()[0];
    assert!((t["rgTrackGain"].as_f64().unwrap() + 7.25).abs() < 1e-4);
    assert_eq!(t["lrcUri"], "content://t/rg.lrc");

    let text = std::fs::read_to_string(fx("replaygain.lrc")).unwrap();
    let lines = lib.call("parse_lrc", &json!({"text": text})).unwrap();
    assert_eq!(lines[1]["t"], 500);
    assert_eq!(lines[1]["text"], "Polovina");
}
