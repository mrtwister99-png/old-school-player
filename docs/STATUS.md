# Stav projektu

_Poslední aktualizace: 2026-11-29 (běh 2)._

- **Fáze 1 · v0.1 – dokončena** (test na zařízení proveden v běhu 1).
- **Fáze 2 · v0.2 – dokončena**: knihovna, obaly a playlisty; test dokončení proveden na zařízení (viz níže).
- Fáze 3 zatím nezahájena.

## Co je implementováno

### Fáze 1 (v0.1)
Rust dekodér MP3/FLAC (Symphonia) přes JNI, `PlayerEngine` s `AudioTrack` na vlastním vlákně, Media3
`MediaSessionService` s adaptérem `SimpleBasePlayer`, audio focus, WebView UI (bez oprávnění INTERNET),
skiny Raster a Sleeve, přepnutí skinu za běhu s rollbackem, bezpečný import ZIP skinu, nativní záchrana.

### Fáze 2 (v0.2)
- **Index v Rustu** (`player-core/src/library.rs`): `rusqlite` 0.43 (zabudované SQLite) v `files/library.db`,
  tagy přes `lofty` 0.25. Migrace přes `PRAGMA user_version`, každá v transakci (přerušená se vrátí celá).
  Tabulky: `roots`, `artists`, `albums`, `tracks`, `playlists`, `playlist_items` (vlastní pořadí), `state`.
- **Identita skladby = URI dokumentu**, ne název. Opakovaný sken je UPSERT; nezměněné soubory (velikost + čas)
  se nečtou znovu. Chybějící soubory se skryjí (`available = 0`) **jen po úplném skenu**; zrušený/selhaný
  sken nic neskryje. Skladby se nikdy nemažou → playlisty zůstanou celé i při nedostupné složce.
- **Rekurzivní sken** (`android-app/.../library/MusicLibrary.kt`) jen povolených složek přes SAF, na vlákně
  `osp-scan`, zrušitelný, opakovatelný (tlačítko Přeskenovat). Více složek; odebrání složky skladby jen skryje.
  Složka z v0.1 se při prvním spuštění převede do knihovny.
- **Poškozené tagy**: tolerantní čtení, řídicí znaky pryč, nečitelný text (binární smetí) se zahodí →
  název souboru + `tag_error`. Sken nikdy nespadne kvůli jednomu souboru.
- **Obaly**: vložený obrázek → `cover.jpg` / `cover.png` / `folder.jpg` ve složce → typografická karta.
  Ukládají se jen náhledy 160 px (řádky) a 720 px (přehrávač, systémová notifikace); dekódování s
  `inSampleSize`, nikdy celý obří obrázek. Ve WebView pod `/covers/`.
- **UI**: přepínač Přehrávač / Knihovna; záložky Skladby, Alba, Interpreti, Složky, Playlisty; hledání bez
  ohledu na diakritiku a velikost písmen (název, interpret, album, soubor, složka); řazení skladeb (název,
  interpret, album, nově přidané, délka) a alb (název, interpret, rok); detail alba/interpreta/složky;
  playlisty: vytvořit, přejmenovat, smazat, přidat skladbu (⋯), posun nahoru/dolů, odebrání; „Přehrát vše“.
  Fronta je kopie (přehrání z playlistu nebo seznamu ji nahradí; úprava playlistu frontu nemění).
- **Systémové Zpět**: zavře panel → o úroveň výš v knihovně → přehrávač → teprve pak opustí aplikaci.
- Interpret, album a obal se předávají i do MediaSession (notifikace / zamčená obrazovka).
- Webové UI smí volat jen vyjmenované metody knihovny (`UI_LIB_METHODS` v `MainActivity`); sken a
  správa složek mezi nimi nejsou.
- Skiny Raster a Sleeve mají vlastní podobu knihovny (Raster: hustý zelený seznam bez náhledů; Sleeve:
  dlaždice alb s obaly, přehrávač jako lišta dole).

## Co bylo ověřeno a čím

### Automatické testy (spuštěno, prošlo)
- `cd player-core && cargo test` – **13/13**:
  - dekodér (5): MP3 44,1 kHz stereo, FLAC 48 kHz mono 24 bit (přesný počet framů), ne-audio, prázdný soubor;
  - knihovna (8): tagy s diakritikou + vložený obal; **poškozený tag** (sken projde, název = soubor,
    `tag_error`); **opakovaný sken bez duplicit** a bez nového čtení; skrytí jen po úplném skenu,
    **playlist zachová všechny položky** a skladba se vrátí se stejným id; hledání bez diakritiky
    (`kun` → „Kůň“) i s `%`; alba/interpreti/složky; **pořadí playlistu po znovuotevření DB**
    (přesun, odebrání, duplicitní položka); migrace opakovaně.
- `cd android-app && ./gradlew testDebugUnitTest` – **15/15** (validátor ZIP skinů).
- `./gradlew assembleDebug` – Rust (včetně SQLite) pro `arm64-v8a`, `armeabi-v7a`, `x86_64`.

### Fáze 1 na zařízení (běh 1, souhrn)
Měřeno z `dumpsys media.audio_flinger`: přepnutí Raster → Sleeve → Amber → Raster během hraní s 0 underruny;
přirozený konec dohraje celý soubor do posledního vzorku; ruční přepnutí zahodí čekající audio; hraje se
zhasnutým displejem; systémová pauza a návrat do aplikace na stejné pozici; rotace bez druhé smyčky;
chybné ZIPy odmítnuty; prázdná složka s hláškou. (Podrobnosti v historii tohoto souboru, commit 264530b.)

### Test fáze 2 na zařízení (Samsung SM-S938B, Android API 37, debug build, 2026-11-29 04:53–05:16)
Testovací knihovna: `python tools/make-test-library.py` → 304 souborů (30 alb × 10, 10 interpretů,
vnořené složky, 10 alb s vloženým obalem, 10 s `cover.jpg`, 10 bez obalu, 3 skladby bez tagů,
3 soubory s poškozeným ID3, 1 textový soubor s příponou .mp3), 7,3 MB, nahráno do `Music/OSP-library`.
Ovládáno přes `adb` (klepání do UI), čísla z logcatu (`OSP-Library`, `OSP-Perf`) a ze stažené DB.

| Krok | Výsledek |
|---|---|
| Převod složky z v0.1 | ✅ OSP-empty automaticky přidána do knihovny a proskenována |
| 1. sken (prázdná DB) | ✅ 304 souborů, přečteno 304, 0 chyb, **4,5 s**; 30 alb dostalo rozhodnutí o obalu |
| 2. sken (migrace 2 vynutila nové čtení tagů) | ✅ přečteno 304, **2,5 s** |
| 3. sken (beze změn) | ✅ **přečteno 0**, 0,5 s |
| Duplicity po 3 skenech | ✅ 304 skladeb, **0 duplicitních URI**, 30 alb, 10 interpretů |
| Obaly | ✅ 20 alb s obalem (10 vložených + 10 `cover.jpg`), 10 bez → typografická karta; 40 náhledů |
| Poškozené tagy / ne-audio soubor | ✅ sken nespadl; název = soubor, `tag_error` zapsán (4 soubory) |
| Studený start → **první použitelný seznam** (304 skladeb, hotová DB) | **213 / 219 / 272 ms** od startu procesu (3 měření); dotaz do DB 2,2–2,3 ms |
| Hledání (dotaz → vykresleno) | **13–31 ms** (5 dotazů, 29–304 výsledků); dotaz do DB 0,7–7,9 ms |
| Playlist: vytvořit, přidat 3 skladby, posunout, **force-stop + start** | ✅ pořadí zachováno (Cesta, Město, Hory) |
| Přehrát album z knihovny | ✅ fronta 10 skladeb, auto-přechody, interpret/album/obal v UI |
| Přepnutí skinu během přehrávání z knihovny | ✅ Raster → Sleeve, hraje dál |
| Systémové Zpět | ✅ zavřelo panel; z detailu alba zpět na alba; aplikace zůstala otevřená |

Časy otevření a hledání jsou nad hotovým indexem; doba prvního skenu je uvedena zvlášť.

Nalezeno a opraveno během testu:
1. Poškozený ID3 tag se zobrazil jako binární smetí → kontrola uvěřitelnosti textu + migrace 2 (nové čtení).
2. Klávesnice zakrývala panel s polem pro název playlistu (edge-to-edge) → odsazení počítá s IME.
3. Systémové Zpět zavíralo aplikaci i uvnitř knihovny → Zpět nejdřív obslouží UI.
4. Sleeve: posun fronty na aktuální skladbu odroloval celou stránku (obal mimo obrazovku) → posouvá se jen seznam.
Kromě toho na počítači (náhled se zkušebními daty) opraveny 4 chyby rozložení Sleeve.

## Co NEBYLO ověřeno

- **Zrušení skenu na zařízení** – sken 300 skladeb trvá 0,5–4,5 s, tlačítko jsem nestihl použít;
  chování „zrušený sken nic neskryje“ ověřuje jen automatický test.
- Odebrání složky z knihovny na zařízení (jen implementováno, bez testu).
- Knihovna s tisíci skladbami (výkon s 10 000 položkami je úkol fáze 9).
- Obal v systémové notifikaci (předává se `artworkUri`, vizuálně nekontrolováno).
- Skutečná uživatelská knihovna (jen syntetická testovací).

## Jak spustit

```sh
cd android-app && ./gradlew assembleDebug && adb install -r app/build/outputs/apk/debug/app-debug.apk
python tools/make-test-library.py          # volitelně: testovací knihovna do build/test-library
```
Podrobnosti v [BUILD.md](BUILD.md). Měření: `adb logcat -s OSP-Perf OSP-Library`.

## Známá omezení

- Z v0.1: bez seeku uvnitř skladby; jen mono/stereo; přechody nejsou gapless; MediaSession hlásí pozici
  z okamžiku poslední změny stavu.
- Seznamy se vykreslují celé (po dávkách 250 řádků), bez virtualizace – pro 10 000 položek ověřit ve fázi 9.
- Soubor s příponou .mp3, který není zvuk, se do knihovny dostane (s chybou tagu); při přehrávání se
  srozumitelně přeskočí.
- Obal je na úrovni alba; skladba bez alba má typografickou kartu.
- Pořadí playlistu jen tlačítky ▲▼ (bez tažení).
- Přesunutý soubor = nová skladba (nové URI); stará se skryje a v playlistu zůstane jako nedostupná.
- Uživatelský skin z v0.1 (Amber) nezná nové části (přepínač, knihovna) – rozmístí je výchozí Grid;
  veřejný kontrakt skinů se ustálí ve fázi 3.
- `applicationId` `cz.osp.player` je pracovní. Licence projektu nezvolena.

## První úkol na příště

Fáze 3 · v0.3: ustálit `skin.json` (formát v1: `id`, název, autor, verze skinu, verze formátu) a
sepsat veřejný kontrakt v `docs/SKINS.md` z aktuálních částí UI (včetně knihovny z v0.2), pak sdílený
validátor a instalaci přes Files/Sdílet. Na telefonu je teď v knihovně `OSP-library` a `OSP-empty`.
