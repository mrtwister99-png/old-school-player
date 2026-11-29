# Stav projektu

_Poslední aktualizace: 2026-11-29 (běh 1)._
Aktuální fáze: **Fáze 1 · v0.1** – implementace hotová, **ruční test na zařízení zatím neproveden**.

## Co je implementováno

| Krok fáze 1 | Stav |
|---|---|
| 1. Kostra: Rust knihovna, Android app, JNI, WebView, Gradle wrapper, ABI | hotovo |
| 2. Výběr složky (SAF, trvalé oprávnění, MP3+FLAC, řazení podle názvu, jen `content://`) | hotovo |
| 3. Dekódování MP3/FLAC v Rustu (Symphonia 0.6.1), vlastnictví fd, PCM/konec/chyba | hotovo |
| 4. `AudioTrack` na vlastním vlákně, fronta, play/pause/prev/next, auto-přechod, průběh | hotovo |
| 5. `MediaSessionService` + adaptér `SimpleBasePlayer`, audio focus | hotovo |
| 6. Společný HTML dokument UI | hotovo |
| 7. Skiny Raster a Sleeve | hotovo |
| 8. Přepnutí skinu za běhu (bez reloadu, rollback při chybě, uložení volby) | hotovo |
| 9. Import lokálního ZIPu s bezpečnostními limity | hotovo |

Klíčová místa v kódu:
- `player-core/src/decoder.rs` – dekodér; `player-core/src/jni_api.rs` – JNI a **vlastnictví deskriptoru**
  (Kotlin `detachFd()` → Rust `File::from_raw_fd`; zavře se přesně jednou: při chybě v `nativeOpen`, jinak v `nativeClose`).
- `android-app/.../playback/PlayerEngine.kt` – jediný vlastník stavu přehrávání, vlákno `osp-playback`
  (ruční přepnutí = `pause()+flush()`, přirozený konec = `stop()` a čekání na hlavu přehrávání).
- `.../playback/EnginePlayer.kt` – Media3 adaptér bez vlastního dekodéru; `PlaybackService.kt` – session.
- `.../ui/MainActivity.kt` – WebView (WebViewAssetLoader, WebMessageListener jen pro origin aplikace,
  blokace všech cizích požadavků), nativní ☰ Nabídka se záchranou „Obnovit výchozí skin“ (vytvoří nové WebView).
- `.../skins/SkinZip.kt` – validace ZIPu; `SkinManager.kt` – instalace přes dočasnou složku, výměna až po úspěchu.
- `ui/` – `index.html`, `base.css`, `app.js`; `skins/raster`, `skins/sleeve`.

## Co bylo ověřeno a čím

**Automatické testy (spuštěno, prošlo):**
- `cd player-core && cargo test` – **5/5**: MP3 44,1 kHz stereo (frekvence, kanály, délka ±2 rámce, nenulový signál),
  FLAC 48 kHz mono 24 bit (přesně 72 000 framů), textový soubor jako .mp3 → chyba bez paniky, prázdný soubor → chyba.
- `cd android-app && ./gradlew testDebugUnitTest` – **15/15** (`SkinZipTest`): platný skin, skin v jediné složce,
  zip-slip `../`, absolutní cesta, `\`, `.js`, `.html`, `.svg`, příliš mnoho souborů, příliš velký soubor,
  chybějící CSS/manifest, neplatný manifest, vyhrazené id, ne-ZIP, pravidla CSS (`@import`, externí URL,
  `image-set("http://…")`, `../`, chybějící soubor, `expression`; povoleno `content:`, `data:image`, relativní cesty).
- `./gradlew assembleDebug` – sestavení včetně Rust knihoven pro `arm64-v8a`, `armeabi-v7a`, `x86_64`.
- Sloučený manifest: **bez** `INTERNET` i `ACCESS_NETWORK_STATE`.

**Na telefonu (Samsung SM-S938B, Android API 37, arm64):**
- Ověřeno: instalace APK a volání **Kotlin → Rust → Kotlin** (`logcat: JNI smoke: player-core 0.1.0 zdraví Kotlin`).
- Aktuální APK je nainstalovaná. Na telefonu jsou připravené testovací soubory:
  `/sdcard/Music/OSP-test` (4 syntetické skladby: MP3 44,1 kHz stereo, FLAC 48 kHz mono 24 bit,
  krátké MP3 22 kHz mono, FLAC 96 kHz stereo), `/sdcard/Music/OSP-empty` (bez hudby),
  `/sdcard/Download/OSP-skins` (`amber.zip` platný, `broken-js.zip`, `broken-external.zip`, `not-a-zip.zip`).

**Náhled na počítači (Chromium, viewport 375×812, stejné HTML/CSS, stav vložený ručně – bez zvuku):**
- Raster, Sleeve a Amber se vykreslí výrazně odlišně (tmavý LCD / světlá velká karta / ovládání nahoře);
  bez vodorovného přetečení. Neexistující stylesheet → zůstal původní skin. Nalezené chyby (přetékání Sleeve,
  useknutý titulek Rasteru) opraveny.

## Co NEBYLO ověřeno

**Skutečné přehrávání na telefonu zatím ověřeno není.** Telefon byl během běhu zamčený (PIN), takže
neproběhl výběr složky ani žádný krok testu dokončení. Netestováno tedy:
- zvuk z `AudioTrack`, správné frekvence 22,05/44,1/48/96 kHz, mono/stereo;
- přepnutí skinu během hraní bez výpadku zvuku;
- auto-přechod a dohrání posledního tónu (zejména krátká skladba 03);
- notifikace / zamčená obrazovka / systémové play-pause, chování po rotaci a návratu do aplikace;
- import ZIPu přes systémový výběr souboru a chybové hlášky na zařízení;
- prázdná složka;
- vykreslení ve skutečném Android WebView (náhled byl jen v desktopovém Chromiu).

## Ruční test na zařízení (provést a výsledky zapsat sem)

1. Odemknout telefon, spustit **Old School Player**, povolit notifikace.
2. ☰ Nabídka → Vybrat složku → `Music/OSP-test` → Použít. Očekávané: 4 skladby, nic nehraje samo.
3. Klepnout na „02 Ton E4“ → hraje tón, displej „FLAC · 48 kHz · mono“, čas běží.
4. Během hraní ☰ → Skin: Sleeve, pak ☰ → Importovat skin → `Download/OSP-skins/amber.zip`.
   Očekávané: zvuk bez přerušení, čas plynule pokračuje, pauza pozastaví tutéž skladbu.
   Objektivní kontrola výpadku: `adb shell dumpsys media.audio_flinger` před a po přepnutí – počet underrunů aktivní stopy se nesmí zvýšit.
5. Nechat dohrát skladbu 03 (6 s) → přechod na 04 bez useknutého konce.
6. Zamknout telefon, pozastavit z notifikace/zamčené obrazovky, odemknout, vrátit se → UI ukazuje pauzu u téže skladby, pozice sedí.
7. Otočit telefon / zavřít a znovu otevřít Activity během hraní → hraje dál, žádná druhá smyčka (v logcatu jen jedno `open …` na skladbu).
8. Import `broken-js.zip`, `broken-external.zip`, `not-a-zip.zip` → srozumitelná chybová hláška, původní vzhled zůstane.
9. Vybrat `Music/OSP-empty` → hláška „Ve složce nejsou žádné soubory MP3 ani FLAC.“
10. ☰ → Obnovit výchozí skin → Raster, hudba hraje dál.

## Jak spustit

```sh
cd android-app && ./gradlew assembleDebug && adb install -r app/build/outputs/apk/debug/app-debug.apk
```
Podrobnosti v [BUILD.md](BUILD.md).

## Známá omezení v0.1

- Bez seeku uvnitř skladby (systémové „předchozí“ po 3 s = začátek skladby).
- Jen mono a stereo; vícekanálové soubory se odmítnou srozumitelnou chybou. Změna parametrů uprostřed souboru se odmítne.
- MP3 bez Xing/Info hlavičky nemá známou délku (zobrazí `--:--`).
- Přechod mezi skladbami není gapless. Bez obalů alb (jen typografická karta).
- Při pauze v posledních ~0,25 s skladby (po `AudioTrack.stop()`) může zbytek dohrát.
- `applicationId` `cz.osp.player` je pracovní – potvrdit před vydáním. Licence projektu nezvolena.

## První úkol na příště

Provést **ruční test na zařízení** podle seznamu výše (telefon musí být odemčený), opravit nalezené chyby
a zapsat výsledky do této sekce. Teprve po úspěšném testu označit fázi 1 za dokončenou.
