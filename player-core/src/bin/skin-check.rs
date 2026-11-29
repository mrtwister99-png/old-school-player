//! Nástroj pro autory skinů – stejný validátor, jaký používá aplikace.
//!
//!   skin-check validate <složka|soubor.zip>
//!   skin-check pack <složka> <výstup.zip>     (nejdřív ověří, pak zabalí)

use std::path::Path;
use std::process::ExitCode;

use oldschool_core::skin::{self, Options};

fn load(p: &Path) -> Result<skin::SkinPackage, skin::Rejection> {
    if p.is_dir() {
        skin::read_dir(p, Options::default())
    } else {
        let bytes = std::fs::read(p).map_err(|e| skin::Rejection { code: "not-found", message: e.to_string(), file: None })?;
        skin::read_zip(&bytes, Options::default())
    }
}

fn main() -> ExitCode {
    let args: Vec<String> = std::env::args().collect();
    let usage = "použití: skin-check validate <složka|zip>  |  skin-check pack <složka> <výstup.zip>";
    let (cmd, src) = match (args.get(1), args.get(2)) {
        (Some(c), Some(s)) => (c.as_str(), Path::new(s)),
        _ => {
            eprintln!("{usage}");
            return ExitCode::from(2);
        }
    };
    let pkg = match load(src) {
        Ok(p) => p,
        Err(e) => {
            eprintln!("✗ {e}");
            return ExitCode::FAILURE;
        }
    };
    let m = &pkg.manifest;
    println!("✓ {} ({}) v{} – formát {}, {} souborů{}", m.name, m.id, m.version, m.format, pkg.files.len(),
             pkg.preview().map(|p| format!(", náhled {p}")).unwrap_or_default());
    match cmd {
        "validate" => ExitCode::SUCCESS,
        "pack" => {
            let Some(out) = args.get(3) else {
                eprintln!("{usage}");
                return ExitCode::from(2);
            };
            match std::fs::write(out, skin::to_zip(&pkg)) {
                Ok(()) => {
                    println!("✓ zabaleno do {out}");
                    ExitCode::SUCCESS
                }
                Err(e) => {
                    eprintln!("✗ zápis selhal: {e}");
                    ExitCode::FAILURE
                }
            }
        }
        _ => {
            eprintln!("{usage}");
            ExitCode::from(2)
        }
    }
}
