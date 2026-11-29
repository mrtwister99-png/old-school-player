use std::io::{Cursor, Write};
use std::path::PathBuf;

use oldschool_core::skin::{self, Options, MAX_FILES, MAX_FILE_BYTES};

const MANIFEST: &str = r#"{"format":1,"id":"amber","name":"Amber","author":"Test","version":"1.0.0"}"#;
const CSS: &str = ".display { color: #ffb000; } .a::before { content: \"x\"; } .b { background: url(img/bg.png); }";

fn zip(entries: &[(&str, &[u8])]) -> Vec<u8> {
    let mut buf = Cursor::new(Vec::new());
    {
        let mut w = zip::ZipWriter::new(&mut buf);
        let o = zip::write::SimpleFileOptions::default().compression_method(zip::CompressionMethod::Deflated);
        for (n, d) in entries {
            w.start_file(*n, o).unwrap();
            w.write_all(d).unwrap();
        }
        w.finish().unwrap();
    }
    buf.into_inner()
}

fn valid(prefix: &str) -> Vec<(String, Vec<u8>)> {
    vec![
        (format!("{prefix}skin.json"), MANIFEST.as_bytes().to_vec()),
        (format!("{prefix}style.css"), CSS.as_bytes().to_vec()),
        (format!("{prefix}img/bg.png"), vec![1, 2, 3]),
    ]
}

fn zip_owned(e: &[(String, Vec<u8>)]) -> Vec<u8> {
    let refs: Vec<(&str, &[u8])> = e.iter().map(|(n, d)| (n.as_str(), d.as_slice())).collect();
    zip(&refs)
}

fn code(bytes: &[u8]) -> &'static str {
    match skin::read_zip(bytes, Options::default()) {
        Ok(_) => "ok",
        Err(r) => {
            assert!(!r.message.is_empty());
            r.code
        }
    }
}

fn with(extra: &[(&str, &[u8])]) -> Vec<u8> {
    let mut e = valid("");
    for (n, d) in extra {
        e.push((n.to_string(), d.to_vec()));
    }
    zip_owned(&e)
}

#[test]
fn accepts_valid_skin_and_reports_preview() {
    let pkg = skin::read_zip(&with(&[("preview.png", &[9])]), Options::default()).unwrap();
    assert_eq!(pkg.manifest.id, "amber");
    assert_eq!(pkg.manifest.version, "1.0.0");
    assert_eq!(pkg.preview(), Some("preview.png"));
    let j = skin::summary_json(&pkg);
    assert_eq!(j["manifest"]["format"], 1);
}

#[test]
fn strips_single_top_folder() {
    assert_eq!(code(&zip_owned(&valid("amber/"))), "ok");
}

#[test]
fn rejects_paths() {
    assert_eq!(code(&with(&[("../evil.css", b"x")])), "bad-path");
    assert_eq!(code(&with(&[("/etc/x.css", b"x")])), "bad-path");
    assert_eq!(code(&with(&[("a\\b.css", b"x")])), "bad-path");
    assert_eq!(code(&with(&[("c:/x.css", b"x")])), "bad-path");
    assert_eq!(code(&with(&[("a/b/c/d/e.png", b"x")])), "too-deep");
}

#[test]
fn rejects_active_and_unknown_types() {
    assert_eq!(code(&with(&[("evil.js", b"alert(1)")])), "forbidden-type");
    assert_eq!(code(&with(&[("x.html", b"<p>")])), "forbidden-type");
    assert_eq!(code(&with(&[("x.svg", b"<svg/>")])), "forbidden-type");
    assert_eq!(code(&with(&[("bez-pripony", b"x")])), "forbidden-type");
}

#[test]
fn rejects_sizes() {
    let many: Vec<(String, Vec<u8>)> = (0..=MAX_FILES).map(|i| (format!("f{i}.txt"), vec![1])).collect();
    let mut e = valid("");
    e.extend(many);
    assert_eq!(code(&zip_owned(&e)), "too-many-files");
    let big = vec![0u8; MAX_FILE_BYTES as usize + 1]; // nuly se zkomprimují na pár kB – „zip bomba“ v malém
    assert_eq!(code(&with(&[("big.png", &big)])), "file-too-large");
    let five: Vec<(String, Vec<u8>)> = (0..5).map(|i| (format!("p{i}.png"), vec![0u8; 1_900_000])).collect();
    let mut e = valid("");
    e.extend(five);
    assert_eq!(code(&zip_owned(&e)), "too-large");
    assert_eq!(code(&vec![0u8; skin::MAX_ARCHIVE_BYTES + 1]), "too-large");
}

#[test]
fn rejects_bad_archives_and_manifests() {
    assert_eq!(code(b"ahoj"), "not-zip");
    assert_eq!(code(&zip(&[("style.css", b"a{}")])), "missing-manifest");
    assert_eq!(code(&zip(&[("skin.json", MANIFEST.as_bytes())])), "missing-css");
    let m = |j: &str| zip(&[("skin.json", j.as_bytes()), ("style.css", b"a{}")]);
    assert_eq!(code(&m("{nope")), "bad-manifest");
    assert_eq!(code(&m(r#"{"id":"abc","name":"x","version":"1"}"#)), "bad-manifest", "chybí format");
    assert_eq!(code(&m(r#"{"format":2,"id":"abc","name":"x","version":"1"}"#)), "unsupported-format");
    assert_eq!(code(&m(r#"{"format":1,"id":"Bad Id","name":"x","version":"1"}"#)), "bad-manifest");
    assert_eq!(code(&m(r#"{"format":1,"id":"raster","name":"x","version":"1"}"#)), "reserved-id");
    assert_eq!(code(&m(r#"{"format":1,"id":"abc","name":"","version":"1"}"#)), "bad-manifest");
    assert_eq!(code(&m(r#"{"format":1,"id":"abc","name":"x"}"#)), "bad-manifest", "chybí version");
    assert_eq!(code(&m(r#"{"format":1,"id":"abc","name":"x","version":"1 0"}"#)), "bad-manifest");
    assert_eq!(code(&m(r#"{"format":1,"id":"abc","name":"x","version":"1.2.3-beta+5","budouci":true}"#)), "ok", "neznámé klíče se ignorují");
    assert_eq!(code(&m(r##"{"format":1,"id":"abc","name":"x","version":"1","widget":{"background":"#112233","foreground":"#fff","accent":"#ABCDEF"}}"##)), "ok");
    assert_eq!(code(&m(r##"{"format":1,"id":"abc","name":"x","version":"1","widget":{"background":"red"}}"##)), "bad-manifest", "jen hex barvy");
    assert_eq!(code(&m(r##"{"format":1,"id":"abc","name":"x","version":"1","widget":{"font":"#fff"}}"##)), "bad-manifest", "jen tři klíče");
    assert_eq!(code(&m(r##"{"format":1,"id":"abc","name":"x","version":"1","widget":"#fff"}"##)), "bad-manifest");
}

#[test]
fn css_rules() {
    let c = |css: &str| code(&zip(&[("skin.json", MANIFEST.as_bytes()), ("style.css", css.as_bytes()), ("img/bg.png", &[1])]));
    assert_eq!(c("@import url(other.css);"), "css-import");
    assert_eq!(c("a{background:url(https://evil.example/x.png)}"), "css-external");
    assert_eq!(c("a{background:url(//evil.example/x.png)}"), "css-external");
    assert_eq!(c("a{background:image-set(\"http://evil.example/x.png\" 1x)}"), "css-external");
    assert_eq!(c("a{background:url(content://media/x)}"), "css-external");
    assert_eq!(c("a{background:url(data:image/svg+xml,<svg/>)}"), "css-external");
    assert_eq!(c("a{background:url(../x.png)}"), "css-outside");
    assert_eq!(c("a{background:url(/x.png)}"), "css-outside");
    assert_eq!(c("a{background:url(missing.png)}"), "css-missing-file");
    assert_eq!(c("a{width:expression(alert(1))}"), "css-active");
    assert_eq!(c("a{background:src(x.png)}"), "css-active");
    // Povoleno: URL v komentáři, vlastnost content:, data:image, relativní odkazy s uvozovkami i bez.
    assert_eq!(c("/* https://example.com */ a::before{content:\"▶\"} b{background:url('img/bg.png')} c{background:url(\"./img/bg.png\")} d{background:url(data:image/png;base64,AA==)}"), "ok");
}

#[test]
fn write_and_roundtrip_zip() {
    let pkg = skin::read_zip(&with(&[]), Options::default()).unwrap();
    let dir = std::env::temp_dir().join(format!("osp-skin-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&dir);
    skin::write_to(&dir, &pkg).unwrap();
    assert!(dir.join("img/bg.png").is_file());
    let again = skin::read_dir(&dir, Options::default()).unwrap();
    assert_eq!(again.files, pkg.files);
    let z = skin::to_zip(&pkg);
    assert_eq!(skin::read_zip(&z, Options::default()).unwrap().files, pkg.files);
    std::fs::remove_dir_all(&dir).unwrap();
}

/// Oficiální skiny musí používat jen veřejné možnosti – projdou stejným validátorem.
#[test]
fn builtin_and_example_skins_pass_the_public_contract() {
    let root = PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("..");
    let builtin = Options { allow_reserved_id: true };
    for name in ["raster", "sleeve", "deck"] {
        let dir = root.join("skins").join(name);
        let pkg = skin::read_dir(&dir, builtin).unwrap_or_else(|e| panic!("skins/{name}: {e}"));
        assert_eq!(pkg.manifest.id, name);
    }
    // Vzor pro autory musí projít pravidly pro komunitní skiny (bez výjimek pro vestavěné).
    let starter = skin::read_dir(&root.join("skins/starter"), Options::default()).unwrap_or_else(|e| panic!("skins/starter: {e}"));
    assert_eq!(starter.manifest.id, "muj-skin");
    // Příklady pro autory (docs/CREATE_SKIN.md) musí projít jako komunitní skiny.
    let mut examples = 0;
    for e in std::fs::read_dir(root.join("skins/examples")).unwrap().flatten() {
        let pkg = skin::read_dir(&e.path(), Options::default()).unwrap_or_else(|err| panic!("{}: {err}", e.path().display()));
        assert!(pkg.manifest.id.starts_with("priklad-"));
        examples += 1;
    }
    assert_eq!(examples, 5);
    let amber = skin::read_dir(&root.join("tests/fixtures/skins/amber"), Options::default()).unwrap();
    assert_eq!(amber.manifest.id, "amber");
}

/// Chyba v CSS i v manifestu nese řádek (pro nástroje autorů); komentáře řádky neposunou.
#[test]
fn rejections_carry_line_numbers() {
    let rej = |m: &str, css: &str| {
        skin::read_zip(&zip(&[("skin.json", m.as_bytes()), ("style.css", css.as_bytes()), ("img/bg.png", &[1])]), Options::default())
            .unwrap_err()
    };
    let css = "/* hlavička\n   na dva řádky */\n.a { color: red; }\n\n.b { background: url(chybi.png); }\n";
    let r = rej(MANIFEST, css);
    assert_eq!((r.code, r.file.as_deref(), r.line), ("css-missing-file", Some("style.css"), Some(5)));
    assert!(r.to_string().contains("style.css:5:"), "{r}");
    assert_eq!(skin::read_zip(&zip(&[("skin.json", MANIFEST.as_bytes()), ("style.css", b"a{}\n@import x;")]), Options::default()).unwrap_err().line, Some(2));
    let r = rej("{\n  \"format\": 1,\n  \"id\": \"x1\"\n  \"name\": \"chybí čárka\"\n}", ".a{}");
    assert_eq!((r.code, r.line), ("bad-manifest", Some(4)));
    assert_eq!(r.to_json()["line"], 4);
}
