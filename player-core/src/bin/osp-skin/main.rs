//! osp-skin – nástroj pro autory skinů Old School Playeru.
//!
//! Používá **stejný validátor jako aplikace** (`oldschool_core::skin`), takže co projde tady,
//! projde i v telefonu. Vše běží lokálně; náhled poslouchá jen na 127.0.0.1.
//!
//!   osp-skin new <složka> [--id moje-id] [--name "Název"]
//!   osp-skin validate <složka|soubor.zip>
//!   osp-skin pack <složka> [výstup.zip]
//!   osp-skin preview <složka> [--port 8790]
//!   osp-skin device <složka> [--serial XYZ] [--once]

use std::collections::BTreeMap;
use std::io::{BufRead, BufReader, Write};
use std::net::{TcpListener, TcpStream};
use std::path::{Path, PathBuf};
use std::process::{Command, ExitCode, Stdio};
use std::sync::{Arc, Mutex};
use std::time::{Duration, SystemTime};

use oldschool_core::skin::{self, Options, Rejection, SkinPackage};
use serde_json::{json, Value};

const USAGE: &str = "\
osp-skin – nástroj pro autory skinů Old School Playeru

  osp-skin new <složka> [--id moje-id] [--name \"Název\"]   nový skin ze vzoru
  osp-skin validate <složka|soubor.zip>                     kontrola (stejná jako v aplikaci)
  osp-skin pack <složka> [výstup.zip]                       kontrola + instalovatelný ZIP
  osp-skin preview <složka> [--port 8790]                   náhled v prohlížeči, obnovuje se sám
  osp-skin device <složka> [--serial XYZ] [--once]          živý náhled v telefonu (debug build, adb)

Návod: docs/CREATE_SKIN.md";

// Vzor a společné UI jsou přímo v nástroji – náhled používá přesně stejné HTML, CSS a JS jako aplikace.
const STARTER_JSON: &str = include_str!("../../../../skins/starter/skin.json");
const STARTER_CSS: &str = include_str!("../../../../skins/starter/style.css");
const UI_INDEX: &str = include_str!("../../../../ui/index.html");
const UI_BASE: &str = include_str!("../../../../ui/base.css");
const UI_APP: &str = include_str!("../../../../ui/app.js");
const HARNESS_HTML: &str = include_str!("harness.html");
const HARNESS_CSS: &str = include_str!("harness.css");
const HARNESS_JS: &str = include_str!("harness.js");
const BRIDGE_JS: &str = include_str!("bridge.js");

const APP_ID: &str = "cz.osp.player";
const DEV_RECEIVER: &str = "cz.osp.player/.dev.DevSkinReceiver";
const DEV_ACTION: &str = "cz.osp.player.dev.SKIN";

fn main() -> ExitCode {
    #[cfg(windows)]
    enable_utf8_console();
    let args: Vec<String> = std::env::args().skip(1).collect();
    let Some(cmd) = args.first() else {
        println!("{USAGE}");
        return ExitCode::from(2);
    };
    let rest = &args[1..];
    let positional: Vec<&String> = positional(rest);
    let result = match (cmd.as_str(), positional.first()) {
        ("new", Some(dir)) => cmd_new(Path::new(dir), flag(rest, "--id"), flag(rest, "--name")),
        ("validate", Some(p)) => cmd_validate(Path::new(p)),
        ("pack", Some(dir)) => cmd_pack(Path::new(dir), positional.get(1).map(PathBuf::from)),
        ("preview", Some(dir)) => {
            let port = flag(rest, "--port").and_then(|p| p.parse().ok()).unwrap_or(8790);
            cmd_preview(Path::new(dir), port)
        }
        ("device", Some(dir)) => cmd_device(Path::new(dir), flag(rest, "--serial"), rest.iter().any(|a| a == "--once")),
        ("help" | "--help" | "-h", _) => {
            println!("{USAGE}");
            Ok(())
        }
        _ => {
            eprintln!("{USAGE}");
            return ExitCode::from(2);
        }
    };
    match result {
        Ok(()) => ExitCode::SUCCESS,
        Err(msg) => {
            eprintln!("✗ {msg}");
            ExitCode::FAILURE
        }
    }
}

#[cfg(windows)]
fn enable_utf8_console() {
    // Konzole ve Windows jinak ukáže háčky a čárky rozbitě.
    extern "system" {
        fn SetConsoleOutputCP(id: u32) -> i32;
    }
    unsafe {
        SetConsoleOutputCP(65001);
    }
}

fn flag(args: &[String], name: &str) -> Option<String> {
    args.iter().position(|a| a == name).and_then(|i| args.get(i + 1)).cloned()
}

fn positional(args: &[String]) -> Vec<&String> {
    let mut out = Vec::new();
    let mut skip = false;
    for a in args {
        if skip {
            skip = false;
            continue;
        }
        if matches!(a.as_str(), "--id" | "--name" | "--port" | "--serial") {
            skip = true;
        } else if !a.starts_with("--") {
            out.push(a);
        }
    }
    out
}

fn load(p: &Path) -> Result<SkinPackage, Rejection> {
    if p.is_dir() {
        skin::read_dir(p, Options::default())
    } else if p.is_file() {
        let bytes = std::fs::read(p).map_err(|e| Rejection::new("not-found", e.to_string()))?;
        skin::read_zip(&bytes, Options::default())
    } else {
        Err(Rejection::new("not-found", format!("„{}“ neexistuje", p.display())))
    }
}

/// Chyba čitelně: soubor:řádek, důvod, kód (podle kódu se dá hledat v docs/SKINS.md).
fn describe(r: &Rejection) -> String {
    let place = match (&r.file, r.line) {
        (Some(f), Some(l)) => format!("{f}, řádek {l}: "),
        (Some(f), None) => format!("{f}: "),
        _ => String::new(),
    };
    format!("{place}{} [{}]", r.message, r.code)
}

fn summary(pkg: &SkinPackage) -> String {
    let m = &pkg.manifest;
    format!("{} ({}) v{} – formát {}, {} souborů{}", m.name, m.id, m.version, m.format, pkg.files.len(),
            pkg.preview().map(|p| format!(", náhled {p}")).unwrap_or_default())
}

// ------------------------------------------------------------------------ new

fn cmd_new(dir: &Path, id: Option<String>, name: Option<String>) -> Result<(), String> {
    if dir.exists() && std::fs::read_dir(dir).map(|mut d| d.next().is_some()).unwrap_or(true) {
        return Err(format!("složka „{}“ už existuje a není prázdná", dir.display()));
    }
    let folder = dir.file_name().map(|n| n.to_string_lossy().to_string()).unwrap_or_default();
    let id = id.unwrap_or_else(|| slug(&folder));
    let name = name.unwrap_or_else(|| folder.clone());
    // Nahradit jen hodnoty – pořadí klíčů a formát vzoru zůstanou, jak je autor zná z návodu.
    let manifest = STARTER_JSON
        .replacen("\"id\": \"muj-skin\"", &format!("\"id\": {}", json!(id)), 1)
        .replacen("\"name\": \"Můj skin\"", &format!("\"name\": {}", json!(name)), 1);
    // Kontrola dřív, než se cokoli zapíše (např. id „deck“ je vyhrazené).
    skin::parse_manifest(manifest.as_bytes(), Options::default()).map_err(|r| describe(&r))?;
    std::fs::create_dir_all(dir).map_err(|e| e.to_string())?;
    std::fs::write(dir.join("skin.json"), manifest).map_err(|e| e.to_string())?;
    std::fs::write(dir.join("style.css"), STARTER_CSS).map_err(|e| e.to_string())?;
    let pkg = load(dir).map_err(|r| describe(&r))?;
    println!("✓ vytvořen {} ve složce {}", summary(&pkg), dir.display());
    println!("  Další krok: osp-skin preview {}", dir.display());
    Ok(())
}

/// Id ze jména složky: malá písmena bez diakritiky, číslice a pomlčky.
fn slug(s: &str) -> String {
    use unicode_normalization::UnicodeNormalization;
    let mut out = String::new();
    for c in s.nfd().filter(|c| c.is_ascii() || c.is_alphanumeric()) {
        let c = c.to_ascii_lowercase();
        if c.is_ascii_lowercase() || c.is_ascii_digit() {
            out.push(c);
        } else if !out.ends_with('-') && !out.is_empty() && c.is_ascii() {
            out.push('-');
        }
    }
    let out = out.trim_matches('-').chars().take(40).collect::<String>();
    if out.len() < 2 { "muj-skin".into() } else { out }
}

// ------------------------------------------------------------- validate, pack

fn cmd_validate(p: &Path) -> Result<(), String> {
    let pkg = load(p).map_err(|r| describe(&r))?;
    println!("✓ {}", summary(&pkg));
    Ok(())
}

fn cmd_pack(dir: &Path, out: Option<PathBuf>) -> Result<(), String> {
    if !dir.is_dir() {
        return Err(format!("„{}“ není složka se skinem", dir.display()));
    }
    let pkg = load(dir).map_err(|r| describe(&r))?;
    let out = out.unwrap_or_else(|| PathBuf::from(format!("{}-{}.zip", pkg.manifest.id, pkg.manifest.version)));
    let zip = skin::to_zip(&pkg);
    // Pojistka: zabalený ZIP musí projít i čtením ze ZIPu (přesně jako při instalaci v telefonu).
    skin::read_zip(&zip, Options::default()).map_err(|r| format!("zabalený ZIP neprošel kontrolou: {}", describe(&r)))?;
    std::fs::write(&out, &zip).map_err(|e| format!("zápis {} selhal: {e}", out.display()))?;
    println!("✓ {}", summary(&pkg));
    println!("✓ zabaleno do {} ({} kB) – otevři ho v telefonu nebo ☰ → Importovat skin", out.display(), zip.len().div_ceil(1024));
    Ok(())
}

// -------------------------------------------------------------------- hlídání

/// Otisk složky: cesta, velikost a čas změny každého souboru.
fn fingerprint(dir: &Path) -> Vec<(String, u64, SystemTime)> {
    fn walk(base: &Path, d: &Path, out: &mut Vec<(String, u64, SystemTime)>) {
        let Ok(rd) = std::fs::read_dir(d) else { return };
        for e in rd.flatten() {
            let p = e.path();
            let Ok(md) = e.metadata() else { continue };
            if md.is_dir() {
                walk(base, &p, out);
            } else {
                let rel = p.strip_prefix(base).unwrap_or(&p).to_string_lossy().replace('\\', "/");
                out.push((rel, md.len(), md.modified().unwrap_or(SystemTime::UNIX_EPOCH)));
            }
        }
    }
    let mut out = Vec::new();
    walk(dir, dir, &mut out);
    out.sort();
    out
}

/// Zavolá `on_change` při startu a pak po každé změně souborů (s krátkým zpožděním,
/// aby editor stihl soubor dopsat).
fn watch(dir: &Path, mut on_change: impl FnMut(Result<SkinPackage, Rejection>)) -> ! {
    let mut last = None;
    loop {
        let fp = fingerprint(dir);
        if last.as_ref() != Some(&fp) {
            std::thread::sleep(Duration::from_millis(120));
            let settled = fingerprint(dir);
            if settled == fp {
                last = Some(fp);
                on_change(skin::read_dir(dir, Options::default()));
            }
        }
        std::thread::sleep(Duration::from_millis(300));
    }
}

fn clock() -> String {
    let s = SystemTime::now().duration_since(SystemTime::UNIX_EPOCH).map(|d| d.as_secs()).unwrap_or(0);
    // Místní čas bez závislostí neznáme – stačí relativní značka pro konzoli.
    format!("{:02}:{:02}:{:02} UTC", (s / 3600) % 24, (s / 60) % 60, s % 60)
}

// -------------------------------------------------------------------- preview

#[derive(Default)]
struct Preview {
    /// Poslední FUNKČNÍ verze skinu – při chybě se nemění.
    files: BTreeMap<String, Vec<u8>>,
    manifest: Value,
    /// Zvyšuje se jen při nové funkční verzi.
    version: u64,
    /// Zvyšuje se při každé kontrole (i neúspěšné).
    checks: u64,
    error: Option<Value>,
}

fn cmd_preview(dir: &Path, port: u16) -> Result<(), String> {
    if !dir.is_dir() {
        return Err(format!("„{}“ není složka se skinem (nový vytvoříš: osp-skin new {})", dir.display(), dir.display()));
    }
    let listener = TcpListener::bind(("127.0.0.1", port))
        .map_err(|e| format!("port {port} nejde otevřít ({e}) – zkus jiný: --port 8791"))?;
    let state = Arc::new(Mutex::new(Preview::default()));
    let url = format!("http://127.0.0.1:{port}/");
    println!("Náhled skinu ze složky {}", dir.display());
    println!("  Otevři v prohlížeči: {url}");
    println!("  Po uložení souboru se náhled sám obnoví. Ukončení: Ctrl+C.");

    let st = state.clone();
    let watched = dir.to_path_buf();
    std::thread::spawn(move || {
        watch(&watched, |r| {
            let mut s = st.lock().unwrap();
            s.checks += 1;
            match r {
                Ok(pkg) => {
                    s.version += 1;
                    s.manifest = pkg.manifest.to_json();
                    s.files = pkg.files.clone();
                    s.error = None;
                    println!("[{}] ✓ verze {} – {}", clock(), s.version, summary(&pkg));
                }
                Err(rej) => {
                    println!("[{}] ✗ {}", clock(), describe(&rej));
                    if s.version > 0 {
                        println!("           náhled ukazuje poslední funkční verzi {}", s.version);
                    }
                    s.error = Some(rej.to_json());
                }
            }
        })
    });

    for stream in listener.incoming().flatten() {
        let st = state.clone();
        std::thread::spawn(move || {
            let _ = serve(stream, &st);
        });
    }
    Ok(())
}

fn serve(mut stream: TcpStream, state: &Mutex<Preview>) -> std::io::Result<()> {
    stream.set_read_timeout(Some(Duration::from_secs(5)))?;
    let mut reader = BufReader::new(stream.try_clone()?);
    let mut request = String::new();
    reader.read_line(&mut request)?;
    // Hlavičky přečíst a zahodit.
    loop {
        let mut line = String::new();
        if reader.read_line(&mut line)? == 0 || line == "\r\n" || line == "\n" {
            break;
        }
    }
    let mut parts = request.split_whitespace();
    let method = parts.next().unwrap_or("");
    let target = parts.next().unwrap_or("/");
    if method != "GET" && method != "HEAD" {
        return respond(&mut stream, 405, "text/plain; charset=utf-8", b"jen GET");
    }
    let path = percent_decode(target.split(['?', '#']).next().unwrap_or("/"));
    let text = |s: &str| s.as_bytes().to_vec();
    let (status, ctype, body): (u16, &str, Vec<u8>) = match path.as_str() {
        "/" | "/index.html" => (200, "text/html; charset=utf-8", text(HARNESS_HTML)),
        "/harness.css" => (200, "text/css; charset=utf-8", text(HARNESS_CSS)),
        "/harness.js" => (200, "text/javascript; charset=utf-8", text(HARNESS_JS)),
        "/app/index.html" => (200, "text/html; charset=utf-8", text(&app_index())),
        "/app/base.css" => (200, "text/css; charset=utf-8", text(UI_BASE)),
        "/app/app.js" => (200, "text/javascript; charset=utf-8", text(UI_APP)),
        "/app/bridge.js" => (200, "text/javascript; charset=utf-8", text(BRIDGE_JS)),
        "/__status" => {
            let s = state.lock().unwrap();
            let j = json!({"version": s.version, "checks": s.checks, "error": s.error, "manifest": s.manifest,
                           "files": s.files.keys().collect::<Vec<_>>()});
            (200, "application/json; charset=utf-8", j.to_string().into_bytes())
        }
        p if p.starts_with("/skin/") => {
            let rel = &p["/skin/".len()..];
            let s = state.lock().unwrap();
            match s.files.get(rel) {
                Some(data) => (200, content_type(rel), data.clone()),
                None => (404, "text/plain; charset=utf-8", text("ve skinu není")),
            }
        }
        _ => (404, "text/plain; charset=utf-8", text("nenalezeno")),
    };
    let body = if method == "HEAD" { Vec::new() } else { body };
    respond(&mut stream, status, ctype, &body)
}

/// Stejné index.html jako v aplikaci; přidá se jen most k náhledu (místo nativní strany).
fn app_index() -> String {
    UI_INDEX.replacen("<link rel=\"stylesheet\" href=\"base.css\">",
                      "<script src=\"bridge.js\"></script>\n  <link rel=\"stylesheet\" href=\"base.css\">", 1)
}

fn respond(stream: &mut TcpStream, status: u16, ctype: &str, body: &[u8]) -> std::io::Result<()> {
    let reason = match status {
        200 => "OK",
        404 => "Not Found",
        _ => "Method Not Allowed",
    };
    write!(stream, "HTTP/1.1 {status} {reason}\r\nContent-Type: {ctype}\r\nContent-Length: {}\r\n\
                    Cache-Control: no-store\r\nX-Content-Type-Options: nosniff\r\nConnection: close\r\n\r\n", body.len())?;
    stream.write_all(body)?;
    stream.flush()
}

fn content_type(name: &str) -> &'static str {
    match name.rsplit('.').next().unwrap_or("").to_ascii_lowercase().as_str() {
        "css" => "text/css; charset=utf-8",
        "json" => "application/json; charset=utf-8",
        "png" => "image/png",
        "jpg" | "jpeg" => "image/jpeg",
        "webp" => "image/webp",
        "gif" => "image/gif",
        "woff" => "font/woff",
        "woff2" => "font/woff2",
        "ttf" => "font/ttf",
        "otf" => "font/otf",
        _ => "text/plain; charset=utf-8",
    }
}

fn percent_decode(s: &str) -> String {
    let b = s.as_bytes();
    let mut out = Vec::with_capacity(b.len());
    let mut i = 0;
    while i < b.len() {
        if b[i] == b'%' && i + 2 < b.len() {
            let hex = std::str::from_utf8(&b[i + 1..i + 3]).ok().and_then(|h| u8::from_str_radix(h, 16).ok());
            if let Some(v) = hex {
                out.push(v);
                i += 3;
                continue;
            }
        }
        out.push(b[i]);
        i += 1;
    }
    String::from_utf8_lossy(&out).into_owned()
}

// --------------------------------------------------------------------- device

/// Živý náhled v telefonu: skin se ověří tady, zabalí a přes adb pošle do aplikace.
/// Funguje jen s debug buildem aplikace (release vývojový přijímač vůbec neobsahuje)
/// a jen s telefonem připojeným přes USB/adb se zapnutým laděním.
fn cmd_device(dir: &Path, serial: Option<String>, once: bool) -> Result<(), String> {
    if !dir.is_dir() {
        return Err(format!("„{}“ není složka se skinem", dir.display()));
    }
    let adb = Adb { serial };
    let devices = adb.run(&["get-state"]).map_err(|e| format!("adb: {e}\n  Připoj telefon kabelem, zapni ladění USB a ověř `adb devices`."))?;
    if devices.trim() != "device" {
        return Err(format!("telefon není připojený (adb get-state: {})", devices.trim()));
    }
    // run-as projde jen u debug buildu (android:debuggable) – release se tím zapnout nedá.
    adb.run(&["shell", "run-as", APP_ID, "true"])
        .map_err(|_| "v telefonu není debug build Old School Playeru (run-as selhal). Živý náhled funguje jen s debug buildem.".to_string())?;
    println!("Živý náhled v telefonu ze složky {} – po uložení se skin pošle znovu. Ukončení: Ctrl+C.", dir.display());
    let mut sent = 0u32;
    let mut push = |r: Result<SkinPackage, Rejection>| {
        let status = match &r {
            Ok(pkg) => json!({"ok": true, "name": pkg.manifest.name}),
            Err(rej) => rej.to_json(),
        };
        let res = (|| -> Result<(), String> {
            if let Ok(pkg) = &r {
                adb.write_app_file("files/devskin-in/skin.zip", &skin::to_zip(pkg))?;
            }
            adb.write_app_file("files/devskin-in/status.json", status.to_string().as_bytes())?;
            adb.run(&["shell", "am", "broadcast", "-n", DEV_RECEIVER, "-a", DEV_ACTION]).map(|_| ())
        })();
        match (&r, res) {
            (_, Err(e)) => println!("[{}] ✗ odeslání do telefonu selhalo: {e}", clock()),
            (Ok(pkg), Ok(())) => {
                sent += 1;
                println!("[{}] ✓ v telefonu: {} (odesláno {}×)", clock(), summary(pkg), sent);
            }
            (Err(rej), Ok(())) => println!("[{}] ✗ {} – telefon dál ukazuje poslední funkční verzi", clock(), describe(rej)),
        }
    };
    if once {
        push(skin::read_dir(dir, Options::default()));
        return Ok(());
    }
    watch(dir, push)
}

struct Adb {
    serial: Option<String>,
}

impl Adb {
    fn command(&self) -> Command {
        let mut c = Command::new("adb");
        if let Some(s) = &self.serial {
            c.args(["-s", s]);
        }
        c
    }

    fn run(&self, args: &[&str]) -> Result<String, String> {
        let out = self.command().args(args).output().map_err(|e| format!("adb nelze spustit ({e}) – je Android platform-tools v PATH?"))?;
        let text = String::from_utf8_lossy(&out.stdout).to_string() + &String::from_utf8_lossy(&out.stderr);
        if !out.status.success() {
            return Err(text.trim().to_string());
        }
        Ok(text)
    }

    /// Zapíše soubor do soukromé složky aplikace (jen debug build: run-as). `exec-in` přenáší
    /// data binárně beze změn.
    fn write_app_file(&self, rel: &str, data: &[u8]) -> Result<(), String> {
        let dir = rel.rsplit_once('/').map(|(d, _)| d).unwrap_or(".");
        // adb předá příkaz vzdálenému shellu jako jeden řádek – skript proto v uvozovkách.
        // umask 077: soubory čte jen aplikace. Zápis do .part, kontrola velikosti a teprve pak
        // přejmenování (aplikace tak nikdy nevidí napůl zapsaný ZIP). Přejmenování je samostatný
        // příkaz: adb po konci vstupu spojení zavře a co je za `cat`, už se nemusí stihnout.
        let remote = format!("run-as {APP_ID} sh -c 'umask 077; mkdir -p {dir} && cat > {rel}.part'");
        let mut child = self
            .command()
            .args(["exec-in", &remote])
            .stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .stderr(Stdio::piped())
            .spawn()
            .map_err(|e| format!("adb nelze spustit ({e})"))?;
        child.stdin.take().unwrap().write_all(data).map_err(|e| e.to_string())?;
        let out = child.wait_with_output().map_err(|e| e.to_string())?;
        if !out.status.success() {
            return Err(String::from_utf8_lossy(&out.stderr).trim().to_string());
        }
        let expect = data.len();
        let check = format!("run-as {APP_ID} sh -c 'test $(stat -c %s {rel}.part) = {expect} && mv -f {rel}.part {rel} && echo OK'");
        let mut ok = false;
        for _ in 0..20 {
            if self.run(&["shell", &check]).map(|o| o.contains("OK")).unwrap_or(false) {
                ok = true;
                break;
            }
            std::thread::sleep(Duration::from_millis(50));
        }
        if !ok {
            return Err(format!("{rel} se do telefonu nezapsal celý"));
        }
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn slug_from_folder_names() {
        assert_eq!(slug("Můj Skin 2"), "muj-skin-2");
        assert_eq!(slug("Žluťoučký kůň"), "zlutoucky-kun");
        assert_eq!(slug("x"), "muj-skin");
    }

    #[test]
    fn percent_decoding() {
        assert_eq!(percent_decode("/skin/img/m%C5%AFj%20obr.png"), "/skin/img/můj obr.png");
        assert_eq!(percent_decode("/a%2"), "/a%2");
    }

    #[test]
    fn app_index_gets_bridge_before_app_script() {
        let html = app_index();
        let bridge = html.find("bridge.js").expect("most");
        assert!(bridge < html.find("app.js").unwrap());
        // CSP zůstává stejně přísná jako v aplikaci.
        assert!(html.contains("connect-src 'none'"));
    }
}
