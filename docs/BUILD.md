# Sestavení

## Potřebné nástroje (ověřeno na Windows 11)

| Nástroj | Verze použitá při vývoji |
|---|---|
| JDK | 21 (Temurin) |
| Android SDK | platforma 37.1, build-tools 36 |
| Android NDK | 27.1.12297006 (připnuto v `app/build.gradle.kts`) |
| Rust | 1.97 + targety `aarch64-linux-android`, `armv7-linux-androideabi`, `x86_64-linux-android` |
| cargo-ndk | 4.1.2 (`cargo install cargo-ndk`) |
| Gradle | 9.5.0 přes wrapper, AGP 9.3.3 |
| ffmpeg | jen pro generování testovacích zvuků |

```sh
rustup target add aarch64-linux-android armv7-linux-androideabi x86_64-linux-android
cargo install cargo-ndk
```

V `android-app/local.properties` musí být `sdk.dir` (Android Studio ho vytvoří samo; soubor se necommituje).

## Podporovaná ABI

`arm64-v8a` (telefony), `armeabi-v7a` (starší 32bit telefony), `x86_64` (emulátor). Minimální Android 8.0 (API 26).

## Čisté sestavení

```sh
cd android-app
./gradlew clean assembleDebug        # Windows: gradlew.bat
```

Gradle task `cargoNdkBuild` přeloží `player-core` přes cargo-ndk pro všechna ABI do
`app/build/generated/rustJniLibs`; task `webAssets` zkopíruje `ui/` a vestavěné skiny ze `skins/`
do assets. Nic z toho se ručně nekopíruje ani necommituje.

Výsledek: `android-app/app/build/outputs/apk/debug/app-debug.apk`

```sh
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

## Testy

```sh
cd player-core && cargo test                     # dekodér MP3/FLAC a knihovna (SQLite, tagy) nad tests/fixtures
cd player-core && cargo run --bin osp-skin -- validate <složka|zip>     # validátor skinů (stejný jako v aplikaci)
cd player-core && cargo build --release --bin osp-skin                 # nástroj pro autory skinů (docs/CREATE_SKIN.md)
```

## Pomocné skripty

- `tools/make-test-audio.sh` – znovu vygeneruje `tests/fixtures`.
- `tools/make-test-audio.sh device build/device-music` – delší skladby s různými parametry pro ruční test.
- `tools/pack-skin.sh <složka> [výstup.zip]` – zabalí skin do instalovatelného ZIPu.
- `python tools/make-test-library.py [výstup] [alb] [skladeb_na_album]` – reprodukovatelná testovací
  knihovna (výchozí 30 × 10 skladeb s tagy, obaly, vnořenými složkami a poškozenými soubory).

Měření na zařízení: `adb logcat -s OSP-Perf OSP-Library` (první použitelný seznam, hledání, sken, dotazy).

Pozn. pro Git Bash na Windows: u `adb push/shell` s cestami `/sdcard/...` nastav `MSYS_NO_PATHCONV=1`.
