//! Hudební knihovna: čtení tagů (lofty) a index v SQLite (rusqlite).
//!
//! Identifikátorem skladby je URI dokumentu (od Androidu), nikdy název. Opakovaný sken
//! skladby jen aktualizuje (UPSERT podle URI). Skladby se nikdy nemažou: když soubor při
//! *úplném* skenu chybí, označí se `available = 0`, takže playlisty zůstanou celé.
//! Nedokončený (zrušený, selhaný) sken nic neoznačuje.
//!
//! Veřejné rozhraní je [`Library::call`]: metoda + JSON argumenty → JSON. Stejné volání
//! používá JNI i testy.

use std::fs::File;
use std::io::{BufReader, Read, Seek};

use lofty::config::{ParseOptions, ParsingMode};
use lofty::file::{AudioFile, TaggedFileExt};
use lofty::picture::PictureType;
use lofty::probe::Probe;
use lofty::tag::{Accessor, ItemKey};
use rusqlite::{params, Connection, OptionalExtension};
use serde_json::{json, Value};
use unicode_normalization::char::is_combining_mark;
use unicode_normalization::UnicodeNormalization;

pub type LibResult<T> = Result<T, String>;

fn db<E: std::fmt::Display>(e: E) -> String {
    format!("databáze: {e}")
}

/// Klíč pro hledání a řazení: malá písmena bez diakritiky.
pub fn norm(s: &str) -> String {
    s.nfd().filter(|c| !is_combining_mark(*c)).collect::<String>().to_lowercase().trim().to_string()
}

// ---------------------------------------------------------------------------
// Metadata
// ---------------------------------------------------------------------------

#[derive(Debug, Default, Clone, PartialEq)]
pub struct TrackMeta {
    pub title: Option<String>,
    pub artist: Option<String>,
    pub album: Option<String>,
    pub album_artist: Option<String>,
    pub track_no: Option<u32>,
    pub disc_no: Option<u32>,
    pub year: Option<u32>,
    pub duration_ms: Option<u64>,
    pub has_embedded_art: bool,
    /// ReplayGain (dB) a špičky (lineárně), pokud je soubor má v tagu.
    pub rg_track_gain: Option<f32>,
    pub rg_track_peak: Option<f32>,
    pub rg_album_gain: Option<f32>,
    pub rg_album_peak: Option<f32>,
    /// Tag nešel přečíst – skladba se přesto zaindexuje (s názvem souboru).
    pub tag_error: Option<String>,
}

/// Odstraní řídicí znaky (poškozené tagy je umí obsahovat), sloučí mezery, omezí délku.
/// Text, který zjevně není text (binární smetí přečtené jako Latin-1), zahodí.
fn clean_str(v: &str) -> Option<String> {
    let s: String = v.chars().map(|c| if c.is_control() { ' ' } else { c }).collect();
    let s = s.split_whitespace().collect::<Vec<_>>().join(" ");
    (!s.is_empty() && plausible_text(&s)).then(|| s.chars().take(300).collect())
}

/// Text tagu je uvěřitelný, když aspoň 3/4 znaků jsou písmena, číslice, mezery nebo běžná
/// interpunkce a zároveň neobsahuje 4 a více „technických“ symbolů (typické pro binární
/// data přečtená jako Latin-1: `¥ª¯´¹¾×<>{}|^@…`). Skutečné názvy jich mají nejvýš pár.
pub fn plausible_text(s: &str) -> bool {
    let total = s.chars().count();
    if total == 0 || s.contains('\u{FFFD}') {
        return false;
    }
    let ok = s
        .chars()
        .filter(|c| c.is_alphanumeric() || c.is_whitespace() || "-'’.,&()[]!?:;/+#\"_~*".contains(*c))
        .count();
    let odd = s
        .chars()
        .filter(|c| matches!(*c, '\u{A1}'..='\u{BF}' | '\u{D7}' | '\u{F7}') || "<>{}|^`@$%=\\".contains(*c))
        .count();
    ok * 4 >= total * 3 && odd < 4
}

fn clean(s: Option<std::borrow::Cow<'_, str>>) -> Option<String> {
    s.as_deref().and_then(clean_str)
}

/// Přečte tagy. Nikdy nepanikaří kvůli poškozenému tagu – chyba skončí v `tag_error`.
pub fn read_meta<R: Read + Seek>(reader: R) -> TrackMeta {
    let options = ParseOptions::new()
        .parsing_mode(ParsingMode::BestAttempt)
        .read_cover_art(true)
        .read_properties(true);
    let result = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        Probe::new(BufReader::new(reader)).options(options).guess_file_type().map_err(|e| e.to_string())?.read().map_err(|e| e.to_string())
    }));
    let tagged = match result {
        Ok(Ok(t)) => t,
        Ok(Err(e)) => return TrackMeta { tag_error: Some(e), ..Default::default() },
        Err(_) => return TrackMeta { tag_error: Some("čtení tagu selhalo (panic)".into()), ..Default::default() },
    };
    let mut meta = TrackMeta::default();
    let d = tagged.properties().duration().as_millis() as u64;
    if d > 0 {
        meta.duration_ms = Some(d);
    }
    if let Some(tag) = tagged.primary_tag().or_else(|| tagged.first_tag()) {
        if tag.title().is_some_and(|t| !t.trim().is_empty()) && clean(tag.title()).is_none() {
            meta.tag_error = Some("tag obsahuje nečitelný text".into());
        }
        meta.title = clean(tag.title());
        meta.artist = clean(tag.artist());
        meta.album = clean(tag.album());
        meta.album_artist = tag.get_string(ItemKey::AlbumArtist).and_then(clean_str);
        meta.track_no = tag.track().filter(|n| *n > 0);
        meta.disc_no = tag.disk().filter(|n| *n > 0);
        meta.year = tag.date().map(|t| t.year as u32).filter(|y| (1000..=3000).contains(y));
        meta.rg_track_gain = tag.get_string(ItemKey::ReplayGainTrackGain).and_then(parse_rg_number).filter(|g| g.abs() <= 60.0);
        meta.rg_track_peak = tag.get_string(ItemKey::ReplayGainTrackPeak).and_then(parse_rg_number).filter(|p| *p > 0.0 && *p < 10.0);
        meta.rg_album_gain = tag.get_string(ItemKey::ReplayGainAlbumGain).and_then(parse_rg_number).filter(|g| g.abs() <= 60.0);
        meta.rg_album_peak = tag.get_string(ItemKey::ReplayGainAlbumPeak).and_then(parse_rg_number).filter(|p| *p > 0.0 && *p < 10.0);
    }
    meta.has_embedded_art = tagged.tags().iter().any(|t| !t.pictures().is_empty());
    meta
}

/// „-6.52 dB“, „+1,3 dB“, „0.98765“ → číslo.
pub fn parse_rg_number(s: &str) -> Option<f32> {
    let t: String = s.trim().chars().take_while(|c| c.is_ascii_digit() || matches!(c, '-' | '+' | '.' | ',')).collect();
    t.replace(',', ".").parse::<f32>().ok().filter(|v| v.is_finite())
}

/// Vrátí data vloženého obalu (přednostně přední strana obalu).
pub fn read_cover<R: Read + Seek>(reader: R) -> Option<Vec<u8>> {
    let options = ParseOptions::new().parsing_mode(ParsingMode::BestAttempt).read_cover_art(true).read_properties(false);
    let tagged = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        Probe::new(BufReader::new(reader)).options(options).guess_file_type().ok()?.read().ok()
    }))
    .ok()??;
    let pics: Vec<_> = tagged.tags().iter().flat_map(|t| t.pictures().iter()).collect();
    pics.iter()
        .find(|p| p.pic_type() == PictureType::CoverFront)
        .or_else(|| pics.first())
        .map(|p| p.data().to_vec())
        .filter(|d| !d.is_empty())
}

// ---------------------------------------------------------------------------
// Schéma a migrace
// ---------------------------------------------------------------------------

/// Každá položka je jedna migrace; index + 1 = `PRAGMA user_version` po jejím provedení.
/// Existující migrace se nikdy nemění – jen se přidávají nové.
const MIGRATIONS: &[&str] = &[
    // 1: základní knihovna a playlisty
    r#"
    CREATE TABLE roots(
        id INTEGER PRIMARY KEY,
        uri TEXT NOT NULL UNIQUE,
        name TEXT NOT NULL,
        added_at INTEGER NOT NULL,
        removed INTEGER NOT NULL DEFAULT 0,
        last_scan_at INTEGER,
        last_scan_ok INTEGER
    );
    CREATE TABLE artists(
        id INTEGER PRIMARY KEY,
        name TEXT NOT NULL,
        sort_key TEXT NOT NULL UNIQUE
    );
    CREATE TABLE albums(
        id INTEGER PRIMARY KEY,
        title TEXT NOT NULL,
        artist_id INTEGER REFERENCES artists(id),
        key TEXT NOT NULL UNIQUE,
        sort_key TEXT NOT NULL,
        year INTEGER,
        cover_state INTEGER NOT NULL DEFAULT 0, -- 0 neznámý, 1 má obal, 2 bez obalu
        cover_version INTEGER NOT NULL DEFAULT 0
    );
    CREATE TABLE tracks(
        id INTEGER PRIMARY KEY,
        root_id INTEGER NOT NULL REFERENCES roots(id),
        uri TEXT NOT NULL UNIQUE,
        folder TEXT NOT NULL,
        file_name TEXT NOT NULL,
        ext TEXT NOT NULL,
        size INTEGER NOT NULL,
        mtime INTEGER NOT NULL,
        title TEXT NOT NULL,
        title_key TEXT NOT NULL,
        artist_id INTEGER REFERENCES artists(id),
        album_id INTEGER REFERENCES albums(id),
        track_no INTEGER,
        disc_no INTEGER,
        year INTEGER,
        duration_ms INTEGER,
        has_embedded_art INTEGER NOT NULL DEFAULT 0,
        tag_error TEXT,
        search_key TEXT NOT NULL,
        available INTEGER NOT NULL DEFAULT 1,
        seen_scan INTEGER NOT NULL DEFAULT 0,
        added_at INTEGER NOT NULL
    );
    CREATE INDEX tracks_root ON tracks(root_id, folder);
    CREATE INDEX tracks_album ON tracks(album_id);
    CREATE INDEX tracks_artist ON tracks(artist_id);
    CREATE INDEX tracks_title ON tracks(title_key);
    CREATE TABLE playlists(
        id INTEGER PRIMARY KEY,
        name TEXT NOT NULL,
        created_at INTEGER NOT NULL,
        updated_at INTEGER NOT NULL
    );
    CREATE TABLE playlist_items(
        id INTEGER PRIMARY KEY,
        playlist_id INTEGER NOT NULL REFERENCES playlists(id) ON DELETE CASCADE,
        track_id INTEGER NOT NULL REFERENCES tracks(id),
        position INTEGER NOT NULL
    );
    CREATE INDEX playlist_items_order ON playlist_items(playlist_id, position);
    CREATE TABLE state(key TEXT PRIMARY KEY, value INTEGER NOT NULL);
    "#,
    // 2: čtení tagů nově zahazuje nečitelný text → při příštím skenu přečíst tagy znovu
    //    (size = -1 nikdy nesedí se skutečnou velikostí, takže scan_check vrátí needsRead).
    r#"
    UPDATE tracks SET size = -1;
    "#,
    // 3: ReplayGain a lokální texty (.lrc); tagy se při příštím skenu přečtou znovu.
    r#"
    ALTER TABLE tracks ADD COLUMN rg_track_gain REAL;
    ALTER TABLE tracks ADD COLUMN rg_track_peak REAL;
    ALTER TABLE tracks ADD COLUMN rg_album_gain REAL;
    ALTER TABLE tracks ADD COLUMN rg_album_peak REAL;
    ALTER TABLE tracks ADD COLUMN lrc_uri TEXT;
    UPDATE tracks SET size = -1;
    "#,
];

pub const SCHEMA_VERSION: i64 = MIGRATIONS.len() as i64;

/// Kolik zápisů skenu se spojí do jedné transakce.
const SCAN_BATCH: u32 = 200;

pub struct Library {
    conn: Connection,
    in_scan_tx: bool,
    scan_ops: u32,
}

fn now_arg(a: &Value) -> i64 {
    a.get("now").and_then(Value::as_i64).unwrap_or(0)
}
fn s_arg<'a>(a: &'a Value, k: &str) -> LibResult<&'a str> {
    a.get(k).and_then(Value::as_str).ok_or_else(|| format!("chybí argument „{k}“"))
}
fn i_arg(a: &Value, k: &str) -> LibResult<i64> {
    a.get(k).and_then(Value::as_i64).ok_or_else(|| format!("chybí číselný argument „{k}“"))
}
fn opt_s<'a>(a: &'a Value, k: &str) -> &'a str {
    a.get(k).and_then(Value::as_str).unwrap_or("")
}

impl Library {
    pub fn open(path: &str) -> LibResult<Self> {
        let conn = Connection::open(path).map_err(db)?;
        Self::init(conn)
    }

    pub fn open_in_memory() -> LibResult<Self> {
        Self::init(Connection::open_in_memory().map_err(db)?)
    }

    fn init(conn: Connection) -> LibResult<Self> {
        conn.pragma_update(None, "journal_mode", "WAL").map_err(db)?;
        conn.pragma_update(None, "synchronous", "NORMAL").map_err(db)?;
        conn.pragma_update(None, "foreign_keys", "ON").map_err(db)?;
        let mut lib = Library { conn, in_scan_tx: false, scan_ops: 0 };
        lib.migrate()?;
        Ok(lib)
    }

    /// Každá migrace běží ve vlastní transakci spolu se zvýšením verze – přerušená
    /// migrace se celá vrátí a při příštím spuštění proběhne znovu.
    fn migrate(&mut self) -> LibResult<()> {
        let current: i64 = self.conn.query_row("PRAGMA user_version", [], |r| r.get(0)).map_err(db)?;
        if current > SCHEMA_VERSION {
            return Err(format!("databáze je z novější verze aplikace (schéma {current})"));
        }
        for (i, sql) in MIGRATIONS.iter().enumerate().skip(current as usize) {
            let tx = self.conn.transaction().map_err(db)?;
            tx.execute_batch(sql).map_err(db)?;
            tx.pragma_update(None, "user_version", (i + 1) as i64).map_err(db)?;
            tx.commit().map_err(db)?;
        }
        Ok(())
    }

    pub fn schema_version(&self) -> i64 {
        self.conn.query_row("PRAGMA user_version", [], |r| r.get(0)).unwrap_or(-1)
    }

    /// Jednotné rozhraní pro JNI i testy.
    pub fn call(&mut self, method: &str, args: &Value) -> LibResult<Value> {
        match method {
            "roots" => self.roots(),
            "root_add" => self.root_add(s_arg(args, "uri")?, s_arg(args, "name")?, now_arg(args)),
            "root_remove" => self.root_remove(i_arg(args, "id")?),
            "scan_begin" => self.scan_begin(i_arg(args, "rootId")?),
            "scan_check" => self.scan_check(args),
            "scan_finish" => self.scan_finish(i_arg(args, "rootId")?, i_arg(args, "scanId")?, args["completed"].as_bool().unwrap_or(false), now_arg(args)),
            "covers_needed" => self.covers_needed(),
            "cover_set" => self.cover_set(i_arg(args, "albumId")?, args["found"].as_bool().unwrap_or(false)),
            "covers_reset" => {
                // Cache obalů byla smazána: při příštím skenu je vytvořit znovu.
                let n = self.conn.execute("UPDATE albums SET cover_state = 0", []).map_err(db)?;
                Ok(json!({"albums": n}))
            }
            "stats" => self.stats(),
            "tracks" => self.tracks(opt_s(args, "q"), opt_s(args, "sort")),
            "albums" => self.albums(opt_s(args, "q"), opt_s(args, "sort")),
            "artists" => self.artists(opt_s(args, "q")),
            "album_tracks" => self.album_tracks(i_arg(args, "id")?),
            "artist_tracks" => self.artist_tracks(i_arg(args, "id")?),
            "folders" => self.folders(args.get("rootId").and_then(Value::as_i64), opt_s(args, "path")),
            "tracks_by_ids" => self.tracks_by_ids(args),
            "parse_lrc" => Ok(crate::lyrics::parse_json(s_arg(args, "text")?)),
            "playlists" => self.playlists(),
            "playlist_items" => self.playlist_items(i_arg(args, "id")?),
            "playlist_create" => self.playlist_create(s_arg(args, "name")?, now_arg(args)),
            "playlist_rename" => self.playlist_rename(i_arg(args, "id")?, s_arg(args, "name")?, now_arg(args)),
            "playlist_delete" => self.playlist_delete(i_arg(args, "id")?),
            "playlist_add" => self.playlist_add(i_arg(args, "id")?, args, now_arg(args)),
            "playlist_remove_item" => self.playlist_remove_item(i_arg(args, "itemId")?, now_arg(args)),
            "playlist_move_item" => self.playlist_move_item(i_arg(args, "itemId")?, i_arg(args, "to")?, now_arg(args)),
            other => Err(format!("neznámá metoda knihovny „{other}“")),
        }
    }

    // ------------------------------------------------------------------ složky

    fn roots(&self) -> LibResult<Value> {
        let mut st = self.conn.prepare(
            "SELECT r.id, r.uri, r.name, r.last_scan_at, r.last_scan_ok,
                    (SELECT COUNT(*) FROM tracks t WHERE t.root_id = r.id AND t.available = 1)
             FROM roots r WHERE r.removed = 0 ORDER BY r.name COLLATE NOCASE").map_err(db)?;
        let rows = st.query_map([], |r| {
            Ok(json!({"id": r.get::<_, i64>(0)?, "uri": r.get::<_, String>(1)?, "name": r.get::<_, String>(2)?,
                      "lastScanAt": r.get::<_, Option<i64>>(3)?, "lastScanOk": r.get::<_, Option<i64>>(4)?.map(|v| v == 1),
                      "trackCount": r.get::<_, i64>(5)?}))
        }).map_err(db)?;
        Ok(Value::Array(rows.collect::<Result<_, _>>().map_err(db)?))
    }

    fn root_add(&mut self, uri: &str, name: &str, now: i64) -> LibResult<Value> {
        self.conn.execute(
            "INSERT INTO roots(uri, name, added_at) VALUES(?1, ?2, ?3)
             ON CONFLICT(uri) DO UPDATE SET removed = 0, name = excluded.name",
            params![uri, name, now]).map_err(db)?;
        let id: i64 = self.conn.query_row("SELECT id FROM roots WHERE uri = ?1", [uri], |r| r.get(0)).map_err(db)?;
        Ok(json!({"id": id}))
    }

    /// Odebrání složky uživatelem: skladby se skryjí, ale nemažou (playlisty zůstanou).
    fn root_remove(&mut self, id: i64) -> LibResult<Value> {
        let tx = self.conn.transaction().map_err(db)?;
        tx.execute("UPDATE roots SET removed = 1 WHERE id = ?1", [id]).map_err(db)?;
        tx.execute("UPDATE tracks SET available = 0 WHERE root_id = ?1", [id]).map_err(db)?;
        tx.commit().map_err(db)?;
        Ok(json!({"ok": true}))
    }

    // -------------------------------------------------------------------- sken

    fn scan_begin(&mut self, root_id: i64) -> LibResult<Value> {
        self.end_scan_tx()?;
        self.conn.execute("INSERT INTO state(key, value) VALUES('scan_counter', 1)
                           ON CONFLICT(key) DO UPDATE SET value = value + 1", []).map_err(db)?;
        let scan_id: i64 = self.conn.query_row("SELECT value FROM state WHERE key = 'scan_counter'", [], |r| r.get(0)).map_err(db)?;
        let exists: bool = self.conn.query_row("SELECT COUNT(*) FROM roots WHERE id = ?1 AND removed = 0", [root_id], |r| r.get::<_, i64>(0)).map_err(db)? > 0;
        if !exists {
            return Err("složka není v knihovně".into());
        }
        Ok(json!({"scanId": scan_id}))
    }

    fn begin_scan_tx(&mut self) -> LibResult<()> {
        if !self.in_scan_tx {
            self.conn.execute_batch("BEGIN").map_err(db)?;
            self.in_scan_tx = true;
            self.scan_ops = 0;
        }
        Ok(())
    }

    fn end_scan_tx(&mut self) -> LibResult<()> {
        if self.in_scan_tx {
            self.conn.execute_batch("COMMIT").map_err(db)?;
            self.in_scan_tx = false;
        }
        Ok(())
    }

    fn bump_scan_tx(&mut self) -> LibResult<()> {
        self.scan_ops += 1;
        if self.scan_ops >= SCAN_BATCH {
            self.end_scan_tx()?;
        }
        Ok(())
    }

    /// Rychlá cesta opakovaného skenu: soubor se stejnou velikostí a časem změny se
    /// znovu nečte. Vrací `{"needsRead": bool}`.
    fn scan_check(&mut self, a: &Value) -> LibResult<Value> {
        let uri = s_arg(a, "uri")?;
        let size = i_arg(a, "size")?;
        let mtime = i_arg(a, "mtime")?;
        let scan_id = i_arg(a, "scanId")?;
        let root_id = i_arg(a, "rootId")?;
        self.begin_scan_tx()?;
        let n = self.conn.execute(
            "UPDATE tracks SET seen_scan = ?1, available = 1, lrc_uri = ?6
             WHERE uri = ?2 AND root_id = ?3 AND size = ?4 AND mtime = ?5",
            params![scan_id, uri, root_id, size, mtime, a.get("lrcUri").and_then(Value::as_str)]).map_err(db)?;
        self.bump_scan_tx()?;
        Ok(json!({"needsRead": n == 0}))
    }

    fn artist_id(&self, name: Option<&str>) -> LibResult<Option<i64>> {
        let Some(name) = name else { return Ok(None) };
        let key = norm(name);
        if key.is_empty() {
            return Ok(None);
        }
        self.conn.execute("INSERT OR IGNORE INTO artists(name, sort_key) VALUES(?1, ?2)", params![name, key]).map_err(db)?;
        self.conn.query_row("SELECT id FROM artists WHERE sort_key = ?1", [key], |r| r.get(0)).map(Some).map_err(db)
    }

    fn album_id(&self, meta: &TrackMeta, artist_id: Option<i64>, album_artist_id: Option<i64>) -> LibResult<Option<i64>> {
        let Some(title) = meta.album.as_deref() else { return Ok(None) };
        let owner = album_artist_id.or(artist_id);
        let key = format!("{}\u{1f}{}", owner.unwrap_or(0), norm(title));
        self.conn.execute(
            "INSERT INTO albums(title, artist_id, key, sort_key, year) VALUES(?1, ?2, ?3, ?4, ?5)
             ON CONFLICT(key) DO UPDATE SET year = COALESCE(albums.year, excluded.year)",
            params![title, owner, key, norm(title), meta.year]).map_err(db)?;
        self.conn.query_row("SELECT id FROM albums WHERE key = ?1", [key], |r| r.get(0)).map(Some).map_err(db)
    }

    /// Zapíše (nebo aktualizuje) skladbu podle URI. Nikdy nevytvoří duplicitu.
    pub fn scan_upsert(&mut self, a: &Value, meta: &TrackMeta) -> LibResult<Value> {
        let uri = s_arg(a, "uri")?;
        let root_id = i_arg(a, "rootId")?;
        let scan_id = i_arg(a, "scanId")?;
        let folder = opt_s(a, "folder");
        let file_name = s_arg(a, "fileName")?;
        let ext = opt_s(a, "ext");
        let size = i_arg(a, "size")?;
        let mtime = i_arg(a, "mtime")?;
        let now = now_arg(a);
        let lrc_uri = a.get("lrcUri").and_then(Value::as_str);
        self.begin_scan_tx()?;

        let artist_id = self.artist_id(meta.artist.as_deref())?;
        let album_artist_id = self.artist_id(meta.album_artist.as_deref())?;
        let album_id = self.album_id(meta, artist_id, album_artist_id)?;
        let fallback = file_name.rsplit_once('.').map(|(b, _)| b).unwrap_or(file_name);
        let title = meta.title.clone().unwrap_or_else(|| fallback.to_string());
        let search_key = norm(&[
            title.as_str(), meta.artist.as_deref().unwrap_or(""), meta.album.as_deref().unwrap_or(""),
            meta.album_artist.as_deref().unwrap_or(""), file_name, folder,
        ].join(" "));

        self.conn.execute(
            "INSERT INTO tracks(root_id, uri, folder, file_name, ext, size, mtime, title, title_key, artist_id, album_id,
                                track_no, disc_no, year, duration_ms, has_embedded_art, tag_error, search_key,
                                available, seen_scan, added_at,
                                rg_track_gain, rg_track_peak, rg_album_gain, rg_album_peak, lrc_uri)
             VALUES(?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11, ?12, ?13, ?14, ?15, ?16, ?17, ?18, 1, ?19, ?20,
                    ?21, ?22, ?23, ?24, ?25)
             ON CONFLICT(uri) DO UPDATE SET
                root_id = excluded.root_id, folder = excluded.folder, file_name = excluded.file_name, ext = excluded.ext,
                size = excluded.size, mtime = excluded.mtime, title = excluded.title, title_key = excluded.title_key,
                artist_id = excluded.artist_id, album_id = excluded.album_id, track_no = excluded.track_no,
                disc_no = excluded.disc_no, year = excluded.year, duration_ms = excluded.duration_ms,
                has_embedded_art = excluded.has_embedded_art, tag_error = excluded.tag_error,
                search_key = excluded.search_key, available = 1, seen_scan = excluded.seen_scan,
                rg_track_gain = excluded.rg_track_gain, rg_track_peak = excluded.rg_track_peak,
                rg_album_gain = excluded.rg_album_gain, rg_album_peak = excluded.rg_album_peak,
                lrc_uri = excluded.lrc_uri",
            params![root_id, uri, folder, file_name, ext, size, mtime, title, norm(&title), artist_id, album_id,
                    meta.track_no, meta.disc_no, meta.year, meta.duration_ms.map(|d| d as i64), meta.has_embedded_art,
                    meta.tag_error, search_key, scan_id, now,
                    meta.rg_track_gain, meta.rg_track_peak, meta.rg_album_gain, meta.rg_album_peak, lrc_uri]).map_err(db)?;
        // Album s novou skladbou s vloženým obalem si obal zkusí najít znovu.
        if let (Some(al), true) = (album_id, meta.has_embedded_art) {
            self.conn.execute("UPDATE albums SET cover_state = 0 WHERE id = ?1 AND cover_state = 2", [al]).map_err(db)?;
        }
        self.bump_scan_tx()?;
        Ok(json!({"ok": true, "tagError": meta.tag_error}))
    }

    /// Ukončí sken. Jen úplný sken smí skrýt soubory, které už nebyly nalezeny.
    fn scan_finish(&mut self, root_id: i64, scan_id: i64, completed: bool, now: i64) -> LibResult<Value> {
        self.end_scan_tx()?;
        let mut hidden = 0;
        if completed {
            hidden = self.conn.execute(
                "UPDATE tracks SET available = 0 WHERE root_id = ?1 AND seen_scan <> ?2 AND available = 1",
                params![root_id, scan_id]).map_err(db)?;
        }
        self.conn.execute("UPDATE roots SET last_scan_at = ?1, last_scan_ok = ?2 WHERE id = ?3",
                          params![now, completed, root_id]).map_err(db)?;
        Ok(json!({"hidden": hidden}))
    }

    /// Alba bez rozhodnutého obalu: složka(y) a skladby s vloženým obrázkem.
    fn covers_needed(&self) -> LibResult<Value> {
        let mut st = self.conn.prepare(
            "SELECT a.id,
                    (SELECT t.uri FROM tracks t WHERE t.album_id = a.id AND t.available = 1 AND t.has_embedded_art = 1 LIMIT 1),
                    (SELECT t.ext FROM tracks t WHERE t.album_id = a.id AND t.available = 1 AND t.has_embedded_art = 1 LIMIT 1),
                    (SELECT t.root_id FROM tracks t WHERE t.album_id = a.id AND t.available = 1 LIMIT 1),
                    (SELECT t.folder FROM tracks t WHERE t.album_id = a.id AND t.available = 1 LIMIT 1)
             FROM albums a WHERE a.cover_state = 0
               AND EXISTS(SELECT 1 FROM tracks t WHERE t.album_id = a.id AND t.available = 1)").map_err(db)?;
        let rows = st.query_map([], |r| {
            Ok(json!({"albumId": r.get::<_, i64>(0)?, "embeddedUri": r.get::<_, Option<String>>(1)?,
                      "embeddedExt": r.get::<_, Option<String>>(2)?, "rootId": r.get::<_, Option<i64>>(3)?,
                      "folder": r.get::<_, Option<String>>(4)?}))
        }).map_err(db)?;
        Ok(Value::Array(rows.collect::<Result<_, _>>().map_err(db)?))
    }

    fn cover_set(&mut self, album_id: i64, found: bool) -> LibResult<Value> {
        self.conn.execute(
            "UPDATE albums SET cover_state = ?1, cover_version = cover_version + ?2 WHERE id = ?3",
            params![if found { 1 } else { 2 }, found as i64, album_id]).map_err(db)?;
        Ok(json!({"ok": true}))
    }

    fn stats(&self) -> LibResult<Value> {
        let q = |sql: &str| -> LibResult<i64> { self.conn.query_row(sql, [], |r| r.get(0)).map_err(db) };
        Ok(json!({
            "tracks": q("SELECT COUNT(*) FROM tracks WHERE available = 1")?,
            "hiddenTracks": q("SELECT COUNT(*) FROM tracks WHERE available = 0")?,
            "albums": q("SELECT COUNT(DISTINCT album_id) FROM tracks WHERE available = 1 AND album_id IS NOT NULL")?,
            "artists": q("SELECT COUNT(DISTINCT artist_id) FROM tracks WHERE available = 1 AND artist_id IS NOT NULL")?,
            "playlists": q("SELECT COUNT(*) FROM playlists")?,
            "tagErrors": q("SELECT COUNT(*) FROM tracks WHERE available = 1 AND tag_error IS NOT NULL")?,
            "schema": self.schema_version(),
        }))
    }

    // ------------------------------------------------------------------ dotazy

    const TRACK_COLS: &'static str =
        "t.id, t.title, ar.name, al.title, t.album_id, t.duration_ms, t.track_no, t.disc_no, t.ext,
         CASE WHEN al.cover_state = 1 THEN al.cover_version ELSE 0 END, t.available, t.folder, t.year";

    fn track_row(r: &rusqlite::Row<'_>) -> rusqlite::Result<Value> {
        Ok(json!({
            "id": r.get::<_, i64>(0)?, "title": r.get::<_, String>(1)?, "artist": r.get::<_, Option<String>>(2)?,
            "album": r.get::<_, Option<String>>(3)?, "albumId": r.get::<_, Option<i64>>(4)?,
            "durationMs": r.get::<_, Option<i64>>(5)?, "trackNo": r.get::<_, Option<i64>>(6)?,
            "discNo": r.get::<_, Option<i64>>(7)?, "format": r.get::<_, String>(8)?.to_uppercase(),
            "cover": r.get::<_, i64>(9)?, "available": r.get::<_, i64>(10)? == 1,
            "folder": r.get::<_, String>(11)?, "year": r.get::<_, Option<i64>>(12)?,
        }))
    }

    fn query_tracks(&self, where_sql: &str, order: &str, p: &[&dyn rusqlite::ToSql]) -> LibResult<Value> {
        let sql = format!(
            "SELECT {} FROM tracks t LEFT JOIN artists ar ON ar.id = t.artist_id LEFT JOIN albums al ON al.id = t.album_id
             WHERE {where_sql} ORDER BY {order}", Self::TRACK_COLS);
        let mut st = self.conn.prepare_cached(&sql).map_err(db)?;
        let rows = st.query_map(p, Self::track_row).map_err(db)?;
        Ok(Value::Array(rows.collect::<Result<_, _>>().map_err(db)?))
    }

    fn like(q: &str) -> String {
        let n = norm(q).replace('\\', "\\\\").replace('%', "\\%").replace('_', "\\_");
        format!("%{n}%")
    }

    fn tracks(&self, q: &str, sort: &str) -> LibResult<Value> {
        let order = match sort {
            "artist" => "ar.sort_key IS NULL, ar.sort_key, al.sort_key, t.disc_no, t.track_no, t.title_key",
            "album" => "al.sort_key IS NULL, al.sort_key, t.disc_no, t.track_no, t.title_key",
            "added" => "t.added_at DESC, t.id DESC",
            "duration" => "t.duration_ms IS NULL, t.duration_ms, t.title_key",
            _ => "t.title_key, t.id",
        };
        if q.trim().is_empty() {
            self.query_tracks("t.available = 1", order, &[])
        } else {
            let like = Self::like(q);
            self.query_tracks("t.available = 1 AND t.search_key LIKE ?1 ESCAPE '\\'", order, &[&like])
        }
    }

    fn albums(&self, q: &str, sort: &str) -> LibResult<Value> {
        let order = match sort {
            "artist" => "ar.sort_key IS NULL, ar.sort_key, a.sort_key",
            "year" => "a.year IS NULL, a.year DESC, a.sort_key",
            _ => "a.sort_key, ar.sort_key",
        };
        let filter = if q.trim().is_empty() { "" } else { "AND (a.sort_key LIKE ?1 ESCAPE '\\' OR ar.sort_key LIKE ?1 ESCAPE '\\')" };
        let sql = format!(
            "SELECT a.id, a.title, ar.name, a.year, COUNT(t.id), CASE WHEN a.cover_state = 1 THEN a.cover_version ELSE 0 END,
                    SUM(COALESCE(t.duration_ms, 0))
             FROM albums a JOIN tracks t ON t.album_id = a.id AND t.available = 1
             LEFT JOIN artists ar ON ar.id = a.artist_id
             WHERE 1 {filter} GROUP BY a.id ORDER BY {order}");
        let mut st = self.conn.prepare_cached(&sql).map_err(db)?;
        let map = |r: &rusqlite::Row<'_>| -> rusqlite::Result<Value> {
            Ok(json!({"id": r.get::<_, i64>(0)?, "title": r.get::<_, String>(1)?, "artist": r.get::<_, Option<String>>(2)?,
                      "year": r.get::<_, Option<i64>>(3)?, "trackCount": r.get::<_, i64>(4)?, "cover": r.get::<_, i64>(5)?,
                      "durationMs": r.get::<_, i64>(6)?}))
        };
        let rows: Vec<Value> = if filter.is_empty() {
            st.query_map([], map).map_err(db)?.collect::<Result<_, _>>().map_err(db)?
        } else {
            st.query_map([Self::like(q)], map).map_err(db)?.collect::<Result<_, _>>().map_err(db)?
        };
        Ok(Value::Array(rows))
    }

    fn artists(&self, q: &str) -> LibResult<Value> {
        let filter = if q.trim().is_empty() { "" } else { "AND ar.sort_key LIKE ?1 ESCAPE '\\'" };
        let sql = format!(
            "SELECT ar.id, ar.name, COUNT(t.id), COUNT(DISTINCT t.album_id)
             FROM artists ar JOIN tracks t ON t.artist_id = ar.id AND t.available = 1
             WHERE 1 {filter} GROUP BY ar.id ORDER BY ar.sort_key");
        let mut st = self.conn.prepare_cached(&sql).map_err(db)?;
        let map = |r: &rusqlite::Row<'_>| -> rusqlite::Result<Value> {
            Ok(json!({"id": r.get::<_, i64>(0)?, "name": r.get::<_, String>(1)?,
                      "trackCount": r.get::<_, i64>(2)?, "albumCount": r.get::<_, i64>(3)?}))
        };
        let rows: Vec<Value> = if filter.is_empty() {
            st.query_map([], map).map_err(db)?.collect::<Result<_, _>>().map_err(db)?
        } else {
            st.query_map([Self::like(q)], map).map_err(db)?.collect::<Result<_, _>>().map_err(db)?
        };
        Ok(Value::Array(rows))
    }

    fn album_tracks(&self, id: i64) -> LibResult<Value> {
        self.query_tracks("t.available = 1 AND t.album_id = ?1", "t.disc_no, t.track_no, t.title_key", &[&id])
    }

    fn artist_tracks(&self, id: i64) -> LibResult<Value> {
        self.query_tracks("t.available = 1 AND t.artist_id = ?1",
                          "al.year IS NULL, al.year, al.sort_key, t.disc_no, t.track_no, t.title_key", &[&id])
    }

    /// Bez `rootId`: seznam kořenových složek. S `rootId`: podsložky a skladby v `path`.
    fn folders(&self, root_id: Option<i64>, path: &str) -> LibResult<Value> {
        let Some(root_id) = root_id else {
            return Ok(json!({"folders": self.roots()?, "tracks": []}));
        };
        let path = path.trim_matches('/');
        let prefix = if path.is_empty() { String::new() } else { format!("{path}/") };
        let mut st = self.conn.prepare_cached(
            "SELECT folder, COUNT(*) FROM tracks WHERE root_id = ?1 AND available = 1 GROUP BY folder").map_err(db)?;
        let mut subs: std::collections::BTreeMap<String, i64> = Default::default();
        let rows = st.query_map([root_id], |r| Ok((r.get::<_, String>(0)?, r.get::<_, i64>(1)?))).map_err(db)?;
        for row in rows {
            let (folder, n) = row.map_err(db)?;
            // Podsložky „path“: složky, které začínají „path/“ (nebo všechny neprázdné v kořeni).
            let rest = if prefix.is_empty() { Some(folder.as_str()) } else { folder.strip_prefix(&prefix) };
            if let Some(rest) = rest.filter(|r| !r.is_empty()) {
                let name = rest.split('/').next().unwrap_or(rest).to_string();
                *subs.entry(name).or_default() += n;
            }
        }
        let mut folders: Vec<(String, i64)> = subs.into_iter().collect();
        folders.sort_by_key(|(n, _)| norm(n));
        let folders: Vec<Value> = folders.into_iter()
            .map(|(name, n)| json!({"name": name, "path": format!("{prefix}{name}"), "trackCount": n}))
            .collect();
        let tracks = self.query_tracks("t.available = 1 AND t.root_id = ?1 AND t.folder = ?2",
                                       "t.disc_no, t.track_no, t.file_name COLLATE NOCASE", &[&root_id, &path])?;
        Ok(json!({"folders": folders, "tracks": tracks}))
    }

    /// Pro nativní frontu: URI a přípona podle id (v zadaném pořadí; nedostupné vynechá).
    fn tracks_by_ids(&self, a: &Value) -> LibResult<Value> {
        let ids: Vec<i64> = a.get("ids").and_then(Value::as_array).map(|v| v.iter().filter_map(Value::as_i64).collect()).unwrap_or_default();
        let mut st = self.conn.prepare_cached(
            "SELECT t.id, t.uri, t.ext, t.title, ar.name, al.title, t.album_id,
                    CASE WHEN al.cover_state = 1 THEN al.cover_version ELSE 0 END, t.file_name, t.duration_ms,
                    t.rg_track_gain, t.rg_track_peak, t.rg_album_gain, t.rg_album_peak, t.lrc_uri
             FROM tracks t LEFT JOIN artists ar ON ar.id = t.artist_id LEFT JOIN albums al ON al.id = t.album_id
             WHERE t.id = ?1 AND t.available = 1").map_err(db)?;
        let mut out = Vec::with_capacity(ids.len());
        for id in ids {
            if let Some(v) = st.query_row([id], |r| Ok(json!({
                "id": r.get::<_, i64>(0)?, "uri": r.get::<_, String>(1)?, "ext": r.get::<_, String>(2)?,
                "title": r.get::<_, String>(3)?, "artist": r.get::<_, Option<String>>(4)?, "album": r.get::<_, Option<String>>(5)?,
                "albumId": r.get::<_, Option<i64>>(6)?, "cover": r.get::<_, i64>(7)?, "fileName": r.get::<_, String>(8)?,
                "durationMs": r.get::<_, Option<i64>>(9)?,
                "rgTrackGain": r.get::<_, Option<f64>>(10)?, "rgTrackPeak": r.get::<_, Option<f64>>(11)?,
                "rgAlbumGain": r.get::<_, Option<f64>>(12)?, "rgAlbumPeak": r.get::<_, Option<f64>>(13)?,
                "lrcUri": r.get::<_, Option<String>>(14)?,
            }))).optional().map_err(db)? {
                out.push(v);
            }
        }
        Ok(Value::Array(out))
    }

    // --------------------------------------------------------------- playlisty

    fn playlists(&self) -> LibResult<Value> {
        let mut st = self.conn.prepare_cached(
            "SELECT p.id, p.name, COUNT(i.id), SUM(CASE WHEN t.available = 1 THEN 1 ELSE 0 END)
             FROM playlists p LEFT JOIN playlist_items i ON i.playlist_id = p.id LEFT JOIN tracks t ON t.id = i.track_id
             GROUP BY p.id ORDER BY p.name COLLATE NOCASE, p.id").map_err(db)?;
        let rows = st.query_map([], |r| Ok(json!({
            "id": r.get::<_, i64>(0)?, "name": r.get::<_, String>(1)?,
            "itemCount": r.get::<_, i64>(2)?, "availableCount": r.get::<_, Option<i64>>(3)?.unwrap_or(0),
        }))).map_err(db)?;
        Ok(Value::Array(rows.collect::<Result<_, _>>().map_err(db)?))
    }

    fn playlist_items(&self, id: i64) -> LibResult<Value> {
        let sql = format!(
            "SELECT i.id, i.position, {} FROM playlist_items i JOIN tracks t ON t.id = i.track_id
             LEFT JOIN artists ar ON ar.id = t.artist_id LEFT JOIN albums al ON al.id = t.album_id
             WHERE i.playlist_id = ?1 ORDER BY i.position", Self::TRACK_COLS.replace("t.id,", "t.id AS tid,"));
        let mut st = self.conn.prepare_cached(&sql).map_err(db)?;
        let rows = st.query_map([id], |r| {
            let item_id: i64 = r.get(0)?;
            let pos: i64 = r.get(1)?;
            let mut v = json!({
                "id": r.get::<_, i64>(2)?, "title": r.get::<_, String>(3)?, "artist": r.get::<_, Option<String>>(4)?,
                "album": r.get::<_, Option<String>>(5)?, "albumId": r.get::<_, Option<i64>>(6)?,
                "durationMs": r.get::<_, Option<i64>>(7)?, "format": r.get::<_, String>(10)?.to_uppercase(),
                "cover": r.get::<_, i64>(11)?, "available": r.get::<_, i64>(12)? == 1,
            });
            v["itemId"] = json!(item_id);
            v["position"] = json!(pos);
            Ok(v)
        }).map_err(db)?;
        let name: Option<String> = self.conn.query_row("SELECT name FROM playlists WHERE id = ?1", [id], |r| r.get(0)).optional().map_err(db)?;
        let Some(name) = name else { return Err("playlist neexistuje".into()) };
        Ok(json!({"id": id, "name": name, "items": rows.collect::<Result<Vec<_>, _>>().map_err(db)?}))
    }

    fn clean_name(name: &str) -> LibResult<String> {
        let n = name.trim();
        if n.is_empty() || n.chars().count() > 100 {
            return Err("Název playlistu musí mít 1–100 znaků".into());
        }
        Ok(n.to_string())
    }

    fn playlist_create(&mut self, name: &str, now: i64) -> LibResult<Value> {
        let name = Self::clean_name(name)?;
        self.conn.execute("INSERT INTO playlists(name, created_at, updated_at) VALUES(?1, ?2, ?2)", params![name, now]).map_err(db)?;
        Ok(json!({"id": self.conn.last_insert_rowid()}))
    }

    fn playlist_rename(&mut self, id: i64, name: &str, now: i64) -> LibResult<Value> {
        let name = Self::clean_name(name)?;
        self.conn.execute("UPDATE playlists SET name = ?1, updated_at = ?2 WHERE id = ?3", params![name, now, id]).map_err(db)?;
        Ok(json!({"ok": true}))
    }

    fn playlist_delete(&mut self, id: i64) -> LibResult<Value> {
        self.conn.execute("DELETE FROM playlists WHERE id = ?1", [id]).map_err(db)?;
        Ok(json!({"ok": true}))
    }

    fn playlist_add(&mut self, id: i64, a: &Value, now: i64) -> LibResult<Value> {
        let ids: Vec<i64> = a.get("trackIds").and_then(Value::as_array).map(|v| v.iter().filter_map(Value::as_i64).collect()).unwrap_or_default();
        let tx = self.conn.transaction().map_err(db)?;
        let exists: i64 = tx.query_row("SELECT COUNT(*) FROM playlists WHERE id = ?1", [id], |r| r.get(0)).map_err(db)?;
        if exists == 0 {
            return Err("playlist neexistuje".into());
        }
        let mut pos: i64 = tx.query_row("SELECT COALESCE(MAX(position), -1) FROM playlist_items WHERE playlist_id = ?1", [id], |r| r.get(0)).map_err(db)?;
        let mut added = 0;
        for t in ids {
            let ok: i64 = tx.query_row("SELECT COUNT(*) FROM tracks WHERE id = ?1", [t], |r| r.get(0)).map_err(db)?;
            if ok == 0 { continue; }
            pos += 1;
            tx.execute("INSERT INTO playlist_items(playlist_id, track_id, position) VALUES(?1, ?2, ?3)", params![id, t, pos]).map_err(db)?;
            added += 1;
        }
        tx.execute("UPDATE playlists SET updated_at = ?1 WHERE id = ?2", params![now, id]).map_err(db)?;
        tx.commit().map_err(db)?;
        Ok(json!({"added": added}))
    }

    /// Přečísluje pořadí playlistu na 0..n-1 podle daného seznamu položek.
    fn renumber(tx: &rusqlite::Transaction<'_>, items: &[i64]) -> LibResult<()> {
        for (i, item) in items.iter().enumerate() {
            tx.execute("UPDATE playlist_items SET position = ?1 WHERE id = ?2", params![i as i64, item]).map_err(db)?;
        }
        Ok(())
    }

    fn items_of(tx: &rusqlite::Transaction<'_>, playlist: i64) -> LibResult<Vec<i64>> {
        let mut st = tx.prepare("SELECT id FROM playlist_items WHERE playlist_id = ?1 ORDER BY position, id").map_err(db)?;
        let rows = st.query_map([playlist], |r| r.get(0)).map_err(db)?;
        rows.collect::<Result<_, _>>().map_err(db)
    }

    fn playlist_remove_item(&mut self, item_id: i64, now: i64) -> LibResult<Value> {
        let tx = self.conn.transaction().map_err(db)?;
        let pl: Option<i64> = tx.query_row("SELECT playlist_id FROM playlist_items WHERE id = ?1", [item_id], |r| r.get(0)).optional().map_err(db)?;
        let Some(pl) = pl else { return Err("položka neexistuje".into()) };
        tx.execute("DELETE FROM playlist_items WHERE id = ?1", [item_id]).map_err(db)?;
        let items = Self::items_of(&tx, pl)?;
        Self::renumber(&tx, &items)?;
        tx.execute("UPDATE playlists SET updated_at = ?1 WHERE id = ?2", params![now, pl]).map_err(db)?;
        tx.commit().map_err(db)?;
        Ok(json!({"ok": true}))
    }

    fn playlist_move_item(&mut self, item_id: i64, to: i64, now: i64) -> LibResult<Value> {
        let tx = self.conn.transaction().map_err(db)?;
        let pl: Option<i64> = tx.query_row("SELECT playlist_id FROM playlist_items WHERE id = ?1", [item_id], |r| r.get(0)).optional().map_err(db)?;
        let Some(pl) = pl else { return Err("položka neexistuje".into()) };
        let mut items = Self::items_of(&tx, pl)?;
        let from = items.iter().position(|i| *i == item_id).ok_or("položka neexistuje")?;
        let item = items.remove(from);
        let to = (to.max(0) as usize).min(items.len());
        items.insert(to, item);
        Self::renumber(&tx, &items)?;
        tx.execute("UPDATE playlists SET updated_at = ?1 WHERE id = ?2", params![now, pl]).map_err(db)?;
        tx.commit().map_err(db)?;
        Ok(json!({"ok": true}))
    }
}

/// Pomocník pro JNI: přečte metadata z otevřeného souboru (deskriptor zavře drop).
pub fn read_meta_file(file: File) -> TrackMeta {
    read_meta(file)
}
