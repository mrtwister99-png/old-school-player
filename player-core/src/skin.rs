//! Veřejný formát skinů v1 – jeden validační kontrakt pro aplikaci i nástroje autorů.
//!
//! Skin je deklarativní balíček: `skin.json` (manifest), `style.css`, volitelně obrázky,
//! lokální fonty a `preview.png|jpg|webp` (náhled ve správci skinů). Žádný JavaScript,
//! HTML, SVG ani jiný aktivní obsah; žádné odkazy ven z balíčku.
//!
//! Každé odmítnutí má stabilní `code` (pro nástroje a dokumentaci), lidskou zprávu
//! a případně soubor, kterého se týká. Viz `docs/SKINS.md`.

use std::collections::BTreeMap;
use std::io::{Cursor, Read, Write};
use std::path::Path;

use serde_json::{json, Value};

/// Nejvyšší verze formátu, kterou tato aplikace umí.
pub const FORMAT_VERSION: u64 = 1;
pub const MAX_ARCHIVE_BYTES: usize = 8 * 1024 * 1024;
pub const MAX_FILES: usize = 64;
pub const MAX_FILE_BYTES: u64 = 2 * 1024 * 1024;
pub const MAX_TOTAL_BYTES: u64 = 8 * 1024 * 1024;
pub const MAX_PATH_DEPTH: usize = 4;
pub const ALLOWED_EXTENSIONS: &[&str] =
    &["json", "css", "png", "jpg", "jpeg", "webp", "gif", "woff", "woff2", "ttf", "otf", "txt", "md"];
/// Id vestavěných skinů; komunitní skin je použít nesmí.
pub const RESERVED_IDS: &[&str] = &["raster", "sleeve", "deck", "default", "starter"];

#[derive(Debug, Clone, PartialEq)]
pub struct Rejection {
    pub code: &'static str,
    pub message: String,
    pub file: Option<String>,
    /// Řádek v souboru (od 1), pokud ho lze určit (CSS, JSON manifestu).
    pub line: Option<usize>,
}

impl Rejection {
    pub fn new(code: &'static str, message: impl Into<String>) -> Self {
        Rejection { code, message: message.into(), file: None, line: None }
    }
    pub fn at(code: &'static str, file: &str, message: impl Into<String>) -> Self {
        Rejection { code, message: message.into(), file: Some(file.to_string()), line: None }
    }
    pub fn with_line(mut self, line: usize) -> Self {
        self.line = Some(line);
        self
    }
    pub fn to_json(&self) -> Value {
        json!({"ok": false, "code": self.code, "message": self.message, "file": self.file, "line": self.line})
    }
}

impl std::fmt::Display for Rejection {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match (&self.file, self.line) {
            (Some(file), Some(line)) => write!(f, "[{}] {}:{}: {}", self.code, file, line, self.message),
            (Some(file), None) => write!(f, "[{}] {}: {}", self.code, file, self.message),
            _ => write!(f, "[{}] {}", self.code, self.message),
        }
    }
}

/// Číslo řádku (od 1) pro bajtovou pozici v textu.
fn line_of(text: &str, byte: usize) -> usize {
    text.as_bytes()[..byte.min(text.len())].iter().filter(|&&b| b == b'\n').count() + 1
}

#[derive(Debug, Clone, PartialEq)]
pub struct Manifest {
    pub format: u64,
    pub id: String,
    pub name: String,
    pub version: String,
    pub author: Option<String>,
    pub description: Option<String>,
    /** Barvy pro nativní widget (`background`, `foreground`, `accent`), volitelné. */
    pub widget: Option<BTreeMap<String, String>>,
}

impl Manifest {
    pub fn to_json(&self) -> Value {
        json!({"format": self.format, "id": self.id, "name": self.name, "version": self.version,
               "author": self.author, "description": self.description, "widget": self.widget})
    }
}

fn is_hex_color(s: &str) -> bool {
    let h = s.strip_prefix('#').unwrap_or("");
    (h.len() == 3 || h.len() == 6) && h.chars().all(|c| c.is_ascii_hexdigit())
}

/// Volitelné barvy widgetu: jen tyto tři klíče a jen barvy #rgb / #rrggbb (widget nepřebírá CSS).
fn parse_widget(v: &Value) -> Result<Option<BTreeMap<String, String>>, Rejection> {
    let Some(w) = v.get("widget") else { return Ok(None) };
    let obj = w.as_object().ok_or_else(|| Rejection::at("bad-manifest", "skin.json", "„widget“ musí být objekt s barvami"))?;
    let mut out = BTreeMap::new();
    for (k, val) in obj {
        if !matches!(k.as_str(), "background" | "foreground" | "accent") {
            return Err(Rejection::at("bad-manifest", "skin.json", format!("„widget.{k}“ – povolené jsou jen background, foreground, accent")));
        }
        let c = val.as_str().filter(|c| is_hex_color(c))
            .ok_or_else(|| Rejection::at("bad-manifest", "skin.json", format!("„widget.{k}“ musí být barva #rgb nebo #rrggbb")))?;
        out.insert(k.clone(), c.to_ascii_lowercase());
    }
    Ok((!out.is_empty()).then_some(out))
}

#[derive(Debug, Clone)]
pub struct SkinPackage {
    pub manifest: Manifest,
    /// Cesta v balíčku → obsah. Vždy obsahuje `skin.json` a `style.css`.
    pub files: BTreeMap<String, Vec<u8>>,
}

impl SkinPackage {
    pub fn preview(&self) -> Option<&str> {
        ["preview.png", "preview.jpg", "preview.webp"].into_iter().find(|p| self.files.contains_key(*p))
    }
}

/// Pravidla, která se liší pro vestavěné skiny (ty smějí mít vyhrazené id).
#[derive(Debug, Clone, Copy, Default)]
pub struct Options {
    pub allow_reserved_id: bool,
}

// ----------------------------------------------------------------------- cesty

fn check_path(name: &str) -> Result<(), Rejection> {
    let bad = name.is_empty()
        || name.len() > 200
        || name.starts_with('/')
        || name.contains('\\')
        || name.contains(':')
        || name.chars().any(|c| c.is_control())
        || name.split('/').any(|seg| seg == ".." || seg == ".");
    if bad {
        return Err(Rejection::at("bad-path", name, "nepovolená cesta (.., absolutní cesta, \\ nebo :)"));
    }
    if name.trim_end_matches('/').matches('/').count() >= MAX_PATH_DEPTH {
        return Err(Rejection::at("too-deep", name, format!("soubor je zanořený hlouběji než {MAX_PATH_DEPTH} úrovně")));
    }
    Ok(())
}

fn is_junk(name: &str) -> bool {
    name.starts_with("__MACOSX/")
        || matches!(name.rsplit('/').next().unwrap_or(""), ".DS_Store" | "Thumbs.db" | "desktop.ini")
}

fn extension(name: &str) -> String {
    name.rsplit_once('.').map(|(_, e)| e.to_ascii_lowercase()).unwrap_or_default()
}

fn check_type(name: &str) -> Result<(), Rejection> {
    let ext = extension(name);
    if !ALLOWED_EXTENSIONS.contains(&ext.as_str()) {
        return Err(Rejection::at(
            "forbidden-type",
            name,
            format!("typ .{ext} není povolen – skin smí obsahovat jen CSS, JSON, obrázky (png, jpg, webp, gif) a fonty; žádný JavaScript, HTML ani SVG"),
        ));
    }
    Ok(())
}

// -------------------------------------------------------------------- čtení

/// Přečte a ověří skin ze ZIPu (v paměti).
pub fn read_zip(bytes: &[u8], opts: Options) -> Result<SkinPackage, Rejection> {
    if bytes.len() > MAX_ARCHIVE_BYTES {
        return Err(Rejection::new("too-large", format!("archiv je větší než {} MB", MAX_ARCHIVE_BYTES / 1024 / 1024)));
    }
    let mut zip = zip::ZipArchive::new(Cursor::new(bytes))
        .map_err(|e| Rejection::new("not-zip", format!("soubor není platný ZIP ({e})")))?;
    if zip.len() > MAX_FILES * 2 {
        return Err(Rejection::new("too-many-files", format!("archiv má příliš mnoho položek (max. {MAX_FILES} souborů)")));
    }
    let mut files = BTreeMap::new();
    let mut total = 0u64;
    for i in 0..zip.len() {
        let mut f = zip.by_index(i).map_err(|e| Rejection::new("not-zip", format!("poškozený ZIP ({e})")))?;
        let name = f.name().map_err(|e| Rejection::new("bad-path", format!("nečitelný název souboru ({e})")))?.to_string();
        check_path(&name)?;
        if f.is_dir() || is_junk(&name) {
            continue;
        }
        if files.len() >= MAX_FILES {
            return Err(Rejection::new("too-many-files", format!("archiv má příliš mnoho souborů (max. {MAX_FILES})")));
        }
        check_type(&name)?;
        // Počítá se skutečně rozbalená velikost (ne údaj z hlavičky) – ochrana proti „zip bombám“.
        let mut data = Vec::new();
        let limit = MAX_FILE_BYTES.min(MAX_TOTAL_BYTES - total) + 1;
        f.by_ref()
            .take(limit)
            .read_to_end(&mut data)
            .map_err(|e| Rejection::at("not-zip", &name, format!("soubor nelze rozbalit ({e})")))?;
        if data.len() as u64 > MAX_FILE_BYTES {
            return Err(Rejection::at("file-too-large", &name, format!("soubor je po rozbalení větší než {} MB", MAX_FILE_BYTES / 1024 / 1024)));
        }
        total += data.len() as u64;
        if total > MAX_TOTAL_BYTES {
            return Err(Rejection::new("too-large", format!("rozbalený skin je větší než {} MB", MAX_TOTAL_BYTES / 1024 / 1024)));
        }
        if files.insert(name.clone(), data).is_some() {
            return Err(Rejection::at("duplicate", &name, "soubor je v archivu dvakrát"));
        }
    }
    validate(strip_single_top_folder(files), opts)
}

/// Přečte a ověří skin ze složky (nástroje autorů, testy vestavěných skinů).
pub fn read_dir(dir: &Path, opts: Options) -> Result<SkinPackage, Rejection> {
    let mut files = BTreeMap::new();
    let mut total = 0u64;
    fn walk(base: &Path, dir: &Path, files: &mut BTreeMap<String, Vec<u8>>, total: &mut u64) -> Result<(), Rejection> {
        let mut entries: Vec<_> = std::fs::read_dir(dir)
            .map_err(|e| Rejection::new("not-found", format!("složku nelze číst ({e})")))?
            .flatten()
            .collect();
        entries.sort_by_key(|e| e.file_name());
        for e in entries {
            let path = e.path();
            let rel = path.strip_prefix(base).unwrap().to_string_lossy().replace('\\', "/");
            if is_junk(&rel) || rel.starts_with('.') {
                continue;
            }
            check_path(&rel)?;
            if path.is_dir() {
                walk(base, &path, files, total)?;
                continue;
            }
            if files.len() >= MAX_FILES {
                return Err(Rejection::new("too-many-files", format!("příliš mnoho souborů (max. {MAX_FILES})")));
            }
            check_type(&rel)?;
            let data = std::fs::read(&path).map_err(|e| Rejection::at("not-found", &rel, e.to_string()))?;
            if data.len() as u64 > MAX_FILE_BYTES {
                return Err(Rejection::at("file-too-large", &rel, format!("soubor je větší než {} MB", MAX_FILE_BYTES / 1024 / 1024)));
            }
            *total += data.len() as u64;
            if *total > MAX_TOTAL_BYTES {
                return Err(Rejection::new("too-large", format!("skin je větší než {} MB", MAX_TOTAL_BYTES / 1024 / 1024)));
            }
            files.insert(rel, data);
        }
        Ok(())
    }
    walk(dir, dir, &mut files, &mut total)?;
    validate(files, opts)
}

/// Když autor zabalil celou složku, jsou soubory v jediném podadresáři.
fn strip_single_top_folder(files: BTreeMap<String, Vec<u8>>) -> BTreeMap<String, Vec<u8>> {
    if files.contains_key("skin.json") {
        return files;
    }
    let tops: std::collections::BTreeSet<&str> = files.keys().map(|k| k.split('/').next().unwrap_or("")).collect();
    if tops.len() != 1 || !files.keys().all(|k| k.contains('/')) {
        return files;
    }
    let prefix = format!("{}/", tops.into_iter().next().unwrap());
    files.into_iter().map(|(k, v)| (k[prefix.len()..].to_string(), v)).collect()
}

fn validate(files: BTreeMap<String, Vec<u8>>, opts: Options) -> Result<SkinPackage, Rejection> {
    if files.is_empty() {
        return Err(Rejection::new("not-zip", "archiv je prázdný"));
    }
    let manifest_bytes = files
        .get("skin.json")
        .ok_or_else(|| Rejection::new("missing-manifest", "chybí skin.json (musí být v kořeni nebo v jediné složce)"))?;
    let manifest = parse_manifest(manifest_bytes, opts)?;
    let css = files.get("style.css").ok_or_else(|| Rejection::new("missing-css", "chybí style.css"))?;
    let css = std::str::from_utf8(css).map_err(|_| Rejection::at("bad-css", "style.css", "soubor není v kódování UTF-8"))?;
    check_css(css, &files)?;
    Ok(SkinPackage { manifest, files })
}

// ------------------------------------------------------------------ manifest

fn opt_text(v: &Value, key: &str, max: usize) -> Result<Option<String>, Rejection> {
    match v.get(key) {
        None | Some(Value::Null) => Ok(None),
        Some(Value::String(s)) => {
            let s = s.trim();
            if s.chars().count() > max {
                Err(Rejection::at("bad-manifest", "skin.json", format!("„{key}“ smí mít nejvýš {max} znaků")))
            } else {
                Ok((!s.is_empty()).then(|| s.to_string()))
            }
        }
        Some(_) => Err(Rejection::at("bad-manifest", "skin.json", format!("„{key}“ musí být text"))),
    }
}

pub fn parse_manifest(bytes: &[u8], opts: Options) -> Result<Manifest, Rejection> {
    let v: Value = serde_json::from_slice(bytes)
        .map_err(|e| Rejection::at("bad-manifest", "skin.json", format!("není platný JSON ({e})")).with_line(e.line().max(1)))?;
    if !v.is_object() {
        return Err(Rejection::at("bad-manifest", "skin.json", "musí obsahovat objekt { … }"));
    }
    let format = v
        .get("format")
        .and_then(Value::as_u64)
        .ok_or_else(|| Rejection::at("bad-manifest", "skin.json", "chybí „format“ (verze formátu skinu, teď 1)"))?;
    if format == 0 {
        return Err(Rejection::at("bad-manifest", "skin.json", "„format“ musí být 1"));
    }
    if format > FORMAT_VERSION {
        return Err(Rejection::at(
            "unsupported-format",
            "skin.json",
            format!("skin vyžaduje formát {format}, tato aplikace umí nejvýš {FORMAT_VERSION} – aktualizuj aplikaci"),
        ));
    }
    let id = v.get("id").and_then(Value::as_str).unwrap_or("");
    let id_ok = id.len() >= 2
        && id.len() <= 40
        && id.chars().next().is_some_and(|c| c.is_ascii_lowercase() || c.is_ascii_digit())
        && id.chars().all(|c| c.is_ascii_lowercase() || c.is_ascii_digit() || c == '-');
    if !id_ok {
        return Err(Rejection::at("bad-manifest", "skin.json", "„id“ musí mít 2–40 znaků a-z, 0-9 nebo pomlčku a začínat písmenem či číslicí"));
    }
    if !opts.allow_reserved_id && RESERVED_IDS.contains(&id) {
        return Err(Rejection::at("reserved-id", "skin.json", format!("id „{id}“ je vyhrazené pro vestavěný skin")));
    }
    let name = opt_text(&v, "name", 60)?
        .ok_or_else(|| Rejection::at("bad-manifest", "skin.json", "„name“ je povinný (1–60 znaků)"))?;
    let version = opt_text(&v, "version", 20)?
        .ok_or_else(|| Rejection::at("bad-manifest", "skin.json", "„version“ je povinná (např. 1.0.0)"))?;
    if !version.chars().all(|c| c.is_ascii_alphanumeric() || matches!(c, '.' | '-' | '+')) {
        return Err(Rejection::at("bad-manifest", "skin.json", "„version“ smí obsahovat jen písmena, číslice, tečky, - a +"));
    }
    Ok(Manifest {
        format,
        id: id.to_string(),
        name,
        version,
        author: opt_text(&v, "author", 80)?,
        description: opt_text(&v, "description", 300)?,
        widget: parse_widget(&v)?,
    })
}

// ----------------------------------------------------------------------- CSS

/// Nahradí komentáře mezerami; konce řádků zachová, aby pozice odpovídaly řádkům originálu.
fn strip_comments(css: &str) -> String {
    let mut out = String::with_capacity(css.len());
    let mut rest = css;
    while let Some(start) = rest.find("/*") {
        out.push_str(&rest[..start]);
        let body_end = rest[start + 2..].find("*/").map(|e| start + 2 + e + 2);
        let comment = &rest[start..body_end.unwrap_or(rest.len())];
        out.push(' ');
        out.extend(comment.chars().filter(|&c| c == '\n'));
        match body_end {
            Some(end) => rest = &rest[end..],
            None => {
                rest = "";
                break;
            }
        }
    }
    out.push_str(rest);
    out
}

/// Vrací obsah všech `url(...)` v CSS (bez uvozovek) s bajtovou pozicí.
fn urls(css: &str) -> Vec<(usize, String)> {
    let lower = css.to_ascii_lowercase();
    let mut out = Vec::new();
    let mut from = 0;
    while let Some(pos) = lower[from..].find("url(") {
        let start = from + pos + 4;
        let Some(end_rel) = css[start..].find(')') else { break };
        let raw = css[start..start + end_rel].trim();
        let unq = raw.trim_matches(|c| c == '"' || c == '\'').trim();
        out.push((start, unq.to_string()));
        from = start + end_rel + 1;
    }
    out
}

fn check_css(css_raw: &str, files: &BTreeMap<String, Vec<u8>>) -> Result<(), Rejection> {
    let css = strip_comments(css_raw);
    let lower = css.to_ascii_lowercase();
    let reject = |code, at: usize, msg: String| Err(Rejection::at(code, "style.css", msg).with_line(line_of(&css, at)));
    if let Some(i) = lower.find("@import") {
        return reject("css-import", i, "@import není povolen – vše dej do jednoho style.css".into());
    }
    for bad in ["expression(", "javascript:", "-moz-binding", "behavior:", "vbscript:"] {
        if let Some(i) = lower.find(bad) {
            return reject("css-active", i, format!("konstrukce „{bad}“ není povolena"));
        }
    }
    // Schémata i mimo url() (např. image-set("https://…")). „content:“ je CSS vlastnost, schéma je až „content://“.
    for scheme in ["http:", "https:", "ftp:", "ws:", "wss:", "file:", "blob:", "intent:", "content://", "android-app:"] {
        if let Some(i) = lower.find(scheme) {
            let prev = lower[..i].chars().last();
            if prev.is_none_or(|c| !c.is_ascii_alphanumeric() && c != '-') {
                return reject("css-external", i, format!("odkaz se schématem „{scheme}“ není povolen – skin nesmí komunikovat se sítí ani číst soubory telefonu"));
            }
        }
    }
    if let Some(i) = lower.find("src(") {
        return reject("css-active", i, "funkce src() není povolena – použij url() s relativní cestou".into());
    }
    for (at, u) in urls(&css) {
        if u.is_empty() || u.starts_with('#') {
            continue;
        }
        let ul = u.to_ascii_lowercase();
        if ul.starts_with("data:") {
            let ok = ["data:image/png", "data:image/jpeg", "data:image/gif", "data:image/webp"].iter().any(|p| ul.starts_with(p));
            if !ok {
                return reject("css-external", at, format!("data: odkaz „{}…“ – povoleny jsou jen data:image/png|jpeg|gif|webp", &u.chars().take(30).collect::<String>()));
            }
            continue;
        }
        if u.starts_with("//") || u.contains(':') {
            return reject("css-external", at, format!("externí odkaz „{}“ není povolen", u.chars().take(60).collect::<String>()));
        }
        let path = u.split(['?', '#']).next().unwrap_or("").trim_start_matches("./");
        if path.starts_with('/') || path.split('/').any(|s| s == "..") {
            return reject("css-outside", at, format!("odkaz „{u}“ míří mimo skin"));
        }
        if !files.contains_key(path) {
            return reject("css-missing-file", at, format!("odkazovaný soubor „{path}“ v balíčku chybí"));
        }
    }
    Ok(())
}

// ------------------------------------------------------------------- zápis

/// Zapíše ověřený skin do (neexistující) složky `dir`.
pub fn write_to(dir: &Path, pkg: &SkinPackage) -> std::io::Result<()> {
    std::fs::create_dir_all(dir)?;
    let root = dir.canonicalize()?;
    for (path, data) in &pkg.files {
        let target = root.join(path);
        // Cesty jsou ověřené, ale pro jistotu znovu: nic mimo cílovou složku.
        if !target.starts_with(&root) {
            return Err(std::io::Error::other("cesta mimo složku skinu"));
        }
        if let Some(p) = target.parent() {
            std::fs::create_dir_all(p)?;
        }
        std::fs::write(target, data)?;
    }
    Ok(())
}

/// Zabalí ověřený skin do ZIPu (soubory v kořeni).
pub fn to_zip(pkg: &SkinPackage) -> Vec<u8> {
    let mut buf = Cursor::new(Vec::new());
    {
        let mut w = zip::ZipWriter::new(&mut buf);
        let opts = zip::write::SimpleFileOptions::default().compression_method(zip::CompressionMethod::Deflated);
        for (path, data) in &pkg.files {
            w.start_file(path.as_str(), opts).expect("zip");
            w.write_all(data).expect("zip");
        }
        w.finish().expect("zip");
    }
    buf.into_inner()
}

pub fn summary_json(pkg: &SkinPackage) -> Value {
    json!({"ok": true, "manifest": pkg.manifest.to_json(), "files": pkg.files.keys().collect::<Vec<_>>(),
           "preview": pkg.preview(), "bytes": pkg.files.values().map(|v| v.len()).sum::<usize>()})
}
