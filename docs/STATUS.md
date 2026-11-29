# Stav projektu

_Poslední aktualizace: 2026-11-29 (běh 7)._

- **Fáze 1 · v0.1 – dokončena** (test na zařízení proveden v běhu 1).
- **Fáze 2 · v0.2 – dokončena**: knihovna, obaly a playlisty; test na zařízení v běhu 2.
- **Fáze 3 · v0.3 – dokončena** (dělaná po fázi 4 na pokyn vlastníka): veřejný formát skinů v1, test na zařízení v běhu 4.
- **Fáze 4 · v0.4 – dokončena** (přechod mezi formáty ověřen v běhu 5).
- **Fáze 5 · v0.5 – dokončena**: scénář „cesta se zamčeným telefonem“ i widgety otestovány na zařízení, viz níže.
- **Fáze 6 · v0.6 – dokončena**: skiny reagující na hudbu, test a měření zátěže na zařízení, viz níže.
- **Fáze 7 · v0.7 – dokončena**: nástroj `osp-skin` pro autory, náhled na počítači i živě v telefonu (jen debug),
  pět příkladů, dokumentace; scénář autora ověřen na zařízení, viz níže (s výhradami v „Co NEBYLO ověřeno“).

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

### Fáze 7 (v0.7) – nástroje pro autory skinů
- **Čísla řádků v chybách validátoru** (`player-core/src/skin.rs`): odmítnutí nese `line` u CSS (pozice
  v souboru, komentáře řádky neposouvají) i u chybného JSON v `skin.json`. Aplikace ho ukazuje v hlášce
  („style.css, řádek 22: …“).
- **`osp-skin`** (`player-core/src/bin/osp-skin/`, nahrazuje `skin-check`): `new`, `validate`, `pack`,
  `preview`, `device`. Vzor, `ui/index.html`, `base.css` a `app.js` má zabudované (`include_str!`) –
  náhled používá přesně stejné UI jako aplikace. Jeden soubor bez dalších závislostí.
- **`preview`**: HTTP server jen na 127.0.0.1 (std, bez knihoven). Rámec „telefonu“ (iframe se stejným
  `index.html` a stejnou CSP, jen s přidaným `bridge.js` místo nativní strany), panel stavů (velikosti okna
  včetně `mini`, hraje/pauza/načítá/chyba/prázdná fronta, obal, text, dlouhý název, časovač, pohledy, měřič
  simulace/ručně – výslovně označeno „ne skutečný zvuk“, viz/calm/fullscreen, výpis `data-…`). Hlídání
  změn souborů; vždy se servíruje **poslední funkční verze**, chyba se ukáže se souborem, řádkem a důvodem.
- **`device`** (živý náhled v telefonu): nástroj skin ověří, zabalí a přes `adb exec-in run-as` zapíše do
  `files/devskin-in/` (umask 077, zápis přes `.part`, kontrola velikosti, přejmenování), pak broadcast.
  Přijímač `DevSkinReceiver` je jen v `src/debug` a chráněný oprávněním `DUMP` (smí jen `adb shell`).
  Aplikace skin znovu ověří Rustem, rozbalí do `files/devskin/<čas>/` a obslouží cestou `/devskin/` –
  ta je zaregistrovaná jen při `FLAG_DEBUGGABLE`. Náhled se neukládá jako aktivní skin (id `dev:…`).
  Při chybě hláška v aplikaci a zůstává poslední funkční vzhled.
- **Release build ověřen**: v `app-release-unsigned.apk` není přijímač v manifestu ani v kódu (dex),
  aplikace není debuggable, oprávnění beze změny (žádné INTERNET).
- **Pět příkladů** `skins/examples/` (lcd, velka-pauza, obal, fronta, vu-metr), každý ~30–60 řádků
  s komentářem, co ukazuje; v automatickém testu jako komunitní skiny.
- **Dokumentace**: `docs/CREATE_SKIN.md` přepsán (cesta bez nástrojů i s nimi, náhledy, příklady, past
  s `display: none` u popisků), README „Chci si udělat vlastní skin“, SKINS.md (`line`), BUILD.md.

### Fáze 6 (v0.6) – skiny reagující na hudbu
- **Měřič v Rustu** (`player-core/src/meter.rs`): `--level` (RMS → −60…0 dBFS → 0–1), `--bass` (< 250 Hz),
  `--mid` (250 Hz–4 kHz), `--treble` (> 4 kHz), VU balistika (náběh ~10 ms, pokles ~300 ms). Žádná náhoda
  ani časovač: měří se blok PCM, který jde do AudioTracku (po EQ/ReplayGain).
- **Synchronně se zvukem**: hodnoty se ukládají ke každému 20ms bloku s pozicí ve výstupu; do UI jde
  hodnota pro aktuální hlavu přehrávání. Mimo hraní plynule klesají k nule.
- **Přenos**: jen 4 čísla, ~30×/s (klidný režim 5×/s), jen když je Activity viditelná a vizualizace zapnutá;
  jinak se ani nepočítá (`meterWanted`). Nastavení v ☰ → Zvuk a přehrávání → Zobrazení:
  Vizualizace (výchozí zapnuto), Klidný režim (výchozí vypnuto; systémové omezení pohybu ho zapne vždy).
- **Nové stavy a slot** (aditivně, formát v1 beze změny): `.meter` (výchozí skrytý), `data-viz`,
  `data-motion`, `data-size="mini"`, `data-fullscreen`; ☰ → Celá obrazovka (skryje lištu i systémové lišty,
  ven tlačítkem Zpět – nativní nabídka tak zůstává dosažitelná).
- **Skiny**: Raster – sloupce pixelů na LCD (Ú, B, S, V); Deck – ručičkový VU metr se stupnicí a červenou
  zónou; Sleeve – záře obalu podle basů a prstenec pauzy podle úrovně (bez pohybu a blikání).
- `--beat` záměrně není (viz SKINS.md).

### Fáze 5 (v0.5) – Android pro skutečné používání
- **Systémové plochy** (Media3 `MediaSessionService` z v0.1, rozšířený): název, interpret, album, obal
  (velký náhled jako `artworkUri`), předchozí/přehrát/další a **seek** v notifikaci i na zamčené obrazovce.
- **Výstup a přerušení**: `AUDIO_BECOMING_NOISY` (odpojení kabelových i BT sluchátek) = pauza jako od
  uživatele (po připojení se nerozjede); dočasná ztráta audio focusu (hovor) = pauza a návrat jen tehdy,
  když předtím hrálo; trvalá ztráta = pauza. Ztišení řeší systém.
- **Časovač spánku** (☰ → Časovač spánku…): 15/30/45/60/90 min (posledních 3 s plynulé ztišení), konec
  skladby, konec alba (= další skladba je z jiného alba nebo není). Po vypršení **pauza** a připravená další
  skladba; během časovače „konec skladby/alba“ se crossfade nepoužije, aby se konec nerozmazal.
  Na displeji `.display-sleep` („☾ 14 min“).
- **Widgety** malý (3×1: přehrát/pauza, název) a velký (4×2: obal, název, interpret, předchozí/přehrát/další).
  Ovládají stejný engine. Ze skinu jen barvy `skin.json` → `widget` (validátor: jen 3 klíče, jen hex barvy),
  jinak výchozí. Spuštění z widgetu při neběžícím procesu: napojení na PlaybackService + odložené přehrání
  do obnovy fronty.
- **Nastavení „Knihovna a úložiště“**: povolené složky (odebrat, přidat, přeskenovat), přeskenovat při
  spuštění (výchozí vypnuto), velikost cache obalů, limit (25–250 MB; nad limitem se nejdřív mažou nejstarší
  velké náhledy) a vymazání (obaly se při dalším skenu vytvoří znovu, `covers_reset`).
- Průběžné ukládání pozice každých 5 s hraní (dříve 10 s) – ukončení procesu (instalace, systém) ztratí max. ~5 s.
- Gesta nejsou (zadání je uvádí jako volitelná).

### Fáze 3 (v0.3) – veřejný formát skinů v1
- **Jeden validační kontrakt v Rustu** (`player-core/src/skin.rs`) pro aplikaci i nástroje: limity (8 MB ZIP,
  64 souborů, 2 MB/soubor po rozbalení, 8 MB celkem, 4 úrovně), cesty, typy, manifest, pravidla CSS.
  Každé odmítnutí má stabilní kód (`bad-manifest`, `missing-css`, `css-external`, `forbidden-type` …),
  zprávu a soubor. Kotlinový validátor odstraněn (jeho testy převedeny do Rustu).
- **`skin.json` v1**: `format` (verze formátu, teď 1; vyšší → výzva k aktualizaci), `id`, `name`,
  `version` (verze skinu), volitelně `author`, `description`; neznámé klíče se ignorují.
- **Nástroj `skin-check`** – stejný kód jako aplikace (od v0.7 nahrazen nástrojem `osp-skin`).
- **Instalace** přes Soubory (VIEW `application/zip`) i Sdílet (SEND), vždy s potvrzením; ze správce.
  Aktualizace stejného `id` nahradí starou verzi až po úspěšné kontrole (dočasná složka + výměna).
- **Správce skinů** (☰ → Skiny…): náhled (`preview.png|jpg|webp`, jinak karta), autor, verze, popis,
  Použít, Smazat (jen importované; smazání aktivního vrátí výchozí), Importovat, Uložit vzor.
- **Třetí vestavěný skin Deck** (magnetofon): ovládání ve svislém sloupci kláves vpravo, cívky jako
  pseudo-elementy točící se jen při hraní, vlastní textura přes `url()`, VFD displej, „kartička“ fronty.
- **Vestavěné skiny používají jen veřejné možnosti** – test `builtin_and_example_skins_pass_the_public_contract`
  je pouští stejným validátorem (jen s povoleným vyhrazeným id).
- **Vzor** `skins/starter` (projde pravidly pro komunitní skiny; v aplikaci ☰ → Uložit vzor skinu),
  dokumentace kontraktu [SKINS.md](SKINS.md) a návod [CREATE_SKIN.md](CREATE_SKIN.md).

### Fáze 4 (v0.4)
- **Seek** (`decoder.rs`): seek v časové základně stopy (`SeekMode::Accurate`), zbytek do cíle se dodekóduje
  a zahodí → FLAC na vzorek přesně, MP3 ±1 vzorek. Seek na konec = konec souboru. Časová osa v UI je posuvník
  (tažení, šipky ±5 s, `role="slider"`), seek funguje i z MediaSession a z řádku textu.
- **Fronta za běhu**: přehrát jako další, přidat na konec, přesun ▲▼, odebrání (i hrající skladby → další),
  shuffle (aktuální skladba zůstane první, zbytek zamíchaný), repeat vše / jedna.
- **Uložení**: fronta (id skladeb), index, pozice, shuffle, repeat a pořadí shuffle v `SharedPreferences`
  (při změně, pauze a každých 10 s hraní). Po startu se obnoví **pozastavená**, nic nezačne hrát samo.
- **Gapless**: `PlayerEngine` vede relaci – jeden `AudioTrack` pro navazující skladby stejného formátu;
  další dekodér se otevře na konci souboru a vzorky navazují. Dekodér Symphonia 0.6 sám ořezává zpoždění
  a vycpávku enkodéru (LAME tag u MP3). Slyšitelná skladba, pozice a notifikace se přepnou podle hlavy
  přehrávání (seznam segmentů), ne podle zápisu do bufferu.
- **Crossfade** 0–10 s (výchozí vypnutý), cos/sin se stejným výkonem (`dsp::mix_fade` v Rustu).
  Definované chování: jen přirozený konec, známá délka a stejný formát; ruční další/předchozí a seek =
  okamžitý střih (seek během přechodu přechod zruší); jiný formát = klasický přechod s krátkou mezerou.
  Skladba kratší než crossfade naváže další prolnutí hned (řetězí se).
- **ReplayGain** (vypnuto / podle skladby / podle alba, předzesílení), tagy čte `lofty`, ochrana podle
  špičky (`min(gain, 1/peak)`). **10pásmový EQ** (31 Hz–16 kHz, ±12 dB, RBJ peaking biquady), předzesílení,
  6 vlastních předvoleb + vlastní, **měkký limiter** proti přebuzení – vše v `player-core/src/dsp.rs`.
  Nastavení patří přehrávači (nativní menu „Zvuk a přehrávání…“), skin zvuk měnit nemůže.
- **Texty `.lrc`**: sken najde `.lrc` se stejným jménem ve stejné složce (migrace 3), parser v Rustu
  (`lyrics.rs`: více časů na řádek, `[offset:]`, slovní značky, metadata). Pohled „Text“ se zvýrazněním
  podle skutečné pozice a skokem na řádek. Žádné hledání na internetu.
- Migrace DB 3: sloupce ReplayGain a `lrc_uri` (vynucené nové čtení tagů při příštím skenu).

## Co bylo ověřeno a čím

### Automatické testy (spuštěno, prošlo)
- `cd player-core && cargo test` – **13/13**:
  - dekodér (5): MP3 44,1 kHz stereo, FLAC 48 kHz mono 24 bit (přesný počet framů), ne-audio, prázdný soubor;
  - knihovna (8): tagy s diakritikou + vložený obal; **poškozený tag** (sken projde, název = soubor,
    `tag_error`); **opakovaný sken bez duplicit** a bez nového čtení; skrytí jen po úplném skenu,
    **playlist zachová všechny položky** a skladba se vrátí se stejným id; hledání bez diakritiky
    (`kun` → „Kůň“) i s `%`; alba/interpreti/složky; **pořadí playlistu po znovuotevření DB**
    (přesun, odebrání, duplicitní položka); migrace opakovaně.
- Od fáze 4 celkem **28/28** v Rustu: navíc seek (FLAC na vzorek přesně na 6 pozicích vs. souvislé dekódování,
  MP3 ±1 vzorek, seek za konec), **gapless na děleném signálu** (tón rozříznutý v nezarovnaném místě:
  součet délek přesně 132 300 vzorků, na spoji bez ticha; FLAC bez skoku, MP3 jen okrajový artefakt
  ztrátového kódování ~2,4× běžného kroku vs. ~46× při chybějícím kusu), DSP (plochý EQ bitově beze změny,
  +12 dB na 1 kHz = 3,98×, vzdálené pásmo ≈1×, −12 dB = 0,25×, limiter ≤ 1,0, crossfade, ReplayGain se
  špičkou), LRC parser (3), ReplayGain + `.lrc` v knihovně.
- Od fáze 7 celkem **46/46** v Rustu: navíc meter (inline), čísla řádků v odmítnutích (CSS i JSON, komentáře
  přes víc řádků), pět příkladů jako komunitní skiny, `osp-skin` (3: id ze jména složky, dekódování URL,
  most v `index.html` před `app.js` při zachování CSP).
- `cd android-app && ./gradlew testDebugUnitTest` – od v0.3 **bez testů** (NO-SOURCE): validace ZIPu skinů se
  přesunula do Rustu a testuje se v `player-core/tests/skin.rs`. Dřívější údaj 15/15 platil pro v0.2.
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

### Test fáze 7 – nástroje autora (počítač: Windows 11; zařízení SM-S938B, API 37, debug build, 08:07–08:19)

| Krok | Výsledek |
|---|---|
| `osp-skin new "Můj Retro"`, `new … --id deck` | ✅ složka se vzorem, id `muj-retro` z názvu; vyhrazené id odmítnuto před zápisem |
| `pack` (výchozí jméno `id-verze.zip`) a `validate` výsledného ZIPu | ✅ |
| `preview` v prohlížeči: stejné UI, ukázková data, pauza a knihovna v rámci telefonu | ✅ |
| `preview`: do CSS `url(https://…)` | ✅ červený rámeček „style.css, řádek 22 … [css-external]“, náhled dál ukazuje předchozí verzi |
| `preview`: ve složce zapomenutý soubor `style.ok` | ✅ odmítnuto `forbidden-type` se jménem souboru |
| `preview`: oprava + přesun `transport` pod časovou osu + jiná barva | ✅ rámeček zmizel, náhled se sám obnovil |
| pět příkladů v náhledu | ✅ po opravách (velká pauza: řádky mřížky, popisky; obal: iniciála přes obal) |
| `device --once` na telefonu se zhasnutým displejem | ✅ skin ověřen a rozbalen (log `OSP-DevSkin`) |
| `device` živě: autorův skin (ovládání dole, modrý akcent) | ✅ zobrazen, toast „Náhled skinu: …“ |
| uložení CSS s `url(chybi.png)` | ✅ v telefonu hláška „Chyba ve skinu – style.css, řádek 22: odkazovaný soubor „chybi.png“ v balíčku chybí“, vzhled zůstal |
| oprava (žlutý akcent) | ✅ telefon se sám obnovil |
| `pack` → ZIP do Download → **vlastník** ho nainstaloval ☰ → Importovat skin | ✅ `files/skins/retro`, aktivní `retro`, ovládání dole, žlutý akcent |
| vlastník: klepnutí na ZIP v aplikaci Soubory (My Files) | ❌ nešlo otevřít – soubor nahraný přes `adb push` nebyl v MediaStore; po ručním skenu je zaindexovaný, znovu nezkoušeno |

Nalezené a opravené chyby: (1) `adb exec-in` s víc argumenty – vzdálený shell skript rozdělil, soubory
zůstaly jako `.part` a s právy `rw-rw-rw-`; teď jeden příkaz, `umask 077` (`rw-------`). (2) adb po konci
vstupu zavře spojení dřív, než doběhne `mv` – přejmenování je samostatný příkaz po kontrole velikosti.

### Test fáze 6 na zařízení (SM-S938B, API 37, 07:50–07:54)
Testovací skladba `build/meter-test` (FLAC 44,1 kHz stereo, 15 s): 0–3 s hlasitý tón 440 Hz (0,8), 3–6 s ticho,
6–9 s tichý tón (0,02), 9–12 s 60 Hz (0,6), 12–15 s 8 kHz (0,4). Hodnoty z logu `OSP-Meter` (1×/s):

| Úsek | level | bass | mid | treble |
|---|---|---|---|---|
| hlasitý tón 440 Hz | **1,00** | 0,82 | 1,00 | 0,77 |
| ticho | 0,07 → **0,00** | 0 | 0 | 0 |
| tichý tón | **0,52** | 0,32 | 0,54 | 0,26 |
| 60 Hz | 1,00 | **1,00** | 0,88 | 0,46 |
| 8 kHz | 0,79 | **0,00–0,04** | 0,57 | **0,77** |
| po konci | 0,14 → **0,00** | | | |

✅ v tichu klesne, při hlasité pasáži reaguje, po pauze se ustálí (screenshoty: Deck ručička v červené zóně
při hlasitém úseku a vlevo v tichu; Raster sloupce odpovídají hodnotám). ✅ Skin formátu v1 bez měřiče
(„Ovládání dole“) během hraní s vizualizací beze změny. ✅ Celá obrazovka a návrat tlačítkem Zpět.

**Zátěž** (stejná skladba ve smyčce, skin Raster, displej zapnutý, aplikace v popředí, debug build,
nabíjení, `top -d 4`, 5 vzorků po 4 s, % jednoho jádra):

| Režim | Vzorky | Průměr |
|---|---|---|
| vizualizace zapnutá (~30 Hz) | 29,0 / 20,0 / 41,5 / 26,5 / 19,7 | **~27 %** |
| klidný režim (5 Hz) | 11,5 / 12,7 / 15,7 / 12,2 / 13,2 | **~13 %** |
| vizualizace vypnutá | 10,2 / 11,0 / 9,5 / 10,0 / 11,0 | **~10 %** |

Rozdíl tvoří hlavně překreslování WebView (CSS proměnné 30×/s); výpočet měřiče v Rustu je proti tomu malý
(při vypnutí se neposlala ani jedna hodnota). Paměť procesu (RSS) při zapnuté vizualizaci ~287 MB.
Při zhasnutém displeji se měřič nepočítá (Activity v onPause) – samostatně neměřeno.

### Test fáze 5 na zařízení – „cesta se zamčeným telefonem“ (SM-S938B, API 37, 07:25–07:35)
| Krok | Výsledek | Jak ověřeno |
|---|---|---|
| Spustit hudbu, zamknout | ✅ hraje se zhasnutým displejem | 1 aktivní stopa AudioFlingeru |
| Notifikace | ✅ MediaStyle, název, interpret, **obal 125×125**, 3 akce, služba v popředí; akce relace vč. SEEK_TO | `dumpsys notification`, `dumpsys media_session` |
| Zamčená obrazovka | ✅ ovladač s obalem, názvem a interpretem | screenshot |
| Přeskočit skladbu na zamčené obrazovce | ✅ Sen 4 → Plamen 5 | relace + log |
| Pauza na zamčené obrazovce | ✅ PAUSED, pozice stojí, **0 aktivních stop** (stav = zvuk) | relace + AudioFlinger |
| **Odpojit sluchátka** (vlastník) | ✅ pauza; po připojení **nehraje** | log „výstup odpojen (becoming noisy) → pauza“ |
| **Přerušení hovorem** (vlastník) | ✅ pauza, po hovoru pokračuje | log focus −2 → +1 |
| Přechod mezi formáty (zbytek fáze 4) | ✅ 44,1 kHz/2 ch ↔ 48 kHz/1 ch: „nový AudioTrack“, pokračuje | log, stopy AudioFlingeru |
| Časovač „na konci alba“ | ✅ pauza přesně na hranici alb, připravena 1. skladba dalšího alba (21/29) | log + UI |
| Průběžné uložení pozice + force-stop | ✅ uloženo 9 140 ms po 13 s, obnoveno tam | preference + log |
| Panel Knihovna a úložiště | ✅ složky, počty, cache 0,1 MB / 40 souborů, limit | screenshot |
| Obnovení fronty po instalaci (vlastníkův mix) | ✅ obnoveno na 2:55 | log |
| **Widgety** malý + velký na ploše (přidal vlastník) | ✅ oba umístěné (`dumpsys appwidget`), 6× přehrát/pauza z widgetu; pozice mixu 3:08 → 3:14 a pauza – tatáž relace, bez nového otevření souboru | log `OSP-Widget`, relace |
| Widget další/předchozí | ✅ funguje (ověřil vlastník) | ruční test vlastníka |
| Barvy widgetu po přepnutí skinu | ✅ mění se podle `skin.json` → `widget` (ověřil vlastník) | ruční test vlastníka |

### Test fáze 3 na zařízení (SM-S938B, API 37, 2026-11-29 07:02–07:06)
Instalace spouštěná záměrem VIEW na ZIP v `Download/OSP-skins` (stejná cesta jako klepnutí v Souborech),
klepání do UI s kontrolou, že je v popředí přehrávač.

| Krok | Výsledek |
|---|---|
| Autor upraví jen CSS vzoru (ovládání dole, bez obalu, jiné barvy), zabalí `skin-check pack` a otevře ZIP | ✅ dotaz „Nainstalovat skin?“, po potvrzení nainstalován a použit, **ovládání dole** |
| Aktualizace stejného skinu (1.0.1 → 1.0.2) | ✅ nahrazen, v úložišti žádné dočasné ani staré složky |
| Neplatný manifest (bez `format`) | ✅ odmítnut: „skin.json: chybí „format“…“, kód `bad-manifest` |
| Chybějící `style.css` | ✅ odmítnut, kód `missing-css` |
| Externí obsah `url(https://…)` | ✅ odmítnut, kód `css-external` s vysvětlením |
| JavaScript v balíčku | ✅ odmítnut: „hack.js: typ .js není povolen…“, kód `forbidden-type` |
| Příliš velký obsah (3 MB nul = 3,4 kB ZIP, „zip bomba“) | ✅ odmítnut podle skutečně rozbalené velikosti, kód `file-too-large` |
| Po každém odmítnutí | ✅ „Původní vzhled zůstal beze změny“, aktivní skin nezměněn |
| Správce skinů | ✅ 3 vestavěné + importované, autor/verze/popis, ✓ u aktivního, Smazat jen u importovaných |
| Použít Deck ze správce | ✅ přepnuto bez reloadu, uloženo jako aktivní; rozložení se sloupcem kláves |
| Smazat importovaný skin | ✅ po nativním potvrzení odstraněn |
| Uložit vzor skinu z telefonu | ✅ ZIP v Download; na počítači `skin-check validate` → platný |

Nalezeno vlastníkem po fázi 5 a opraveno: v Decku v pohledu Knihovna/Text zmizely cívky (základní CSS
v těchto pohledech skrývá obal) a zůstalo prázdné místo → Deck kazetu zobrazuje ve všech pohledech.

Nalezeno a opraveno během testu: **chyby ve vzoru** – barevné proměnné na `.player` nebyly vidět z `body`
(černý text na černém displeji) a vynucené `display` u popisků zobrazilo „Přehrát“ i „Pauza“ najednou.
Proměnné jsou teď na `:root` a popisky přepíná základní CSS.

### Test fáze 4 na zařízení (SM-S938B, API 37, 2026-11-29 05:39–05:45)
Testovací alba: `build/gapless-album` – přelaďovaný tón 20 s rozříznutý na 4 části v nezarovnaných místech
(211 111 / 432 123 / 655 555 vzorků), MP3 192 kb/s i FLAC; k části 1 `.lrc` a ReplayGain −9 dB / špička 0,40.
Měřeno z `dumpsys media.audio_flinger` (id stopy, odehrané snímky, underruny), `dumpsys media_session`,
logcatu `OSP-Engine` a uložených preferencí.

| Krok | Výsledek |
|---|---|
| **Gapless FLAC album** | ✅ všechny 4 části v **jedné stopě AudioTracku (1210)**, snímky plynule ~94 000 / 2 s, **0 underrunů**, přechody přesně na 211 111 / 432 123 / 655 555 |
| Gapless MP3 album | ✅ jedna stopa, délka MP3 části přesně 211 111 (LAME tag), hranice po seeku přesně 211 111 − 105 707 = 105 404 |
| Seek klepnutím na osu | ✅ otevřeno od framu 105 707 (≈ 2,40 s = polovina), MediaSession hlásí stejnou pozici |
| Seek z řádku textu (při pauze) | ✅ od framu 185 220 = 4,200 s, zůstalo pozastaveno, řádek zvýrazněn |
| Text `.lrc` | ✅ tlačítko „Text“ jen u skladby s textem; zvýraznění podle pozice (0:02 → řádek od 1,5 s) |
| Shuffle + repeat vše | ✅ fronta se zacyklila gapless (3 → 2 → 1 → 3), hranice odpovídají délkám skladeb |
| Uložení a **force-stop + start** | ✅ obnoveno 4/4 skladeb, index 2, pozice 1760 ms, shuffle i pořadí; **žádná aktivní zvuková stopa** (nehraje samo) |
| Pokračování po obnovení | ✅ od framu 77 616 = přesně 1,760 s |
| Přesun a odebrání ve frontě během hraní | ✅ stejná stopa AudioTracku (1217), skladba se znovu neotevřela, čítač 3/3 |
| Crossfade 3 s | ✅ prolínání v jedné stopě, 0 underrunů; krátké skladby se řetězí |
| ReplayGain podle skladby | ✅ zesílení 0,3548 = 10^(−9/20) podle tagu |
| EQ (předvolba Basy) + crossfade + RG zároveň | ✅ hraje, 0 underrunů |
| 30 rychlých povelů další/pauza/přehrát (media button) | ✅ bez pádu, stejný proces, 1 přehrávací vlákno, 1 aktivní stopa, správný konečný stav |

Nalezeno a opraveno během testu: panel „Zvuk a přehrávání“ po prvním uložení odesílal zastaralé hodnoty
(ReplayGain a EQ se neuložily) → panel teď vždy posílá vlastní upravovaný objekt.
Vlastník aplikaci mezitím používal s vlastní 46minutovou nahrávkou (MP3, pauza a uložení na 35:47 fungovaly).

Nalezeno a opraveno během testu:
1. Poškozený ID3 tag se zobrazil jako binární smetí → kontrola uvěřitelnosti textu + migrace 2 (nové čtení).
2. Klávesnice zakrývala panel s polem pro název playlistu (edge-to-edge) → odsazení počítá s IME.
3. Systémové Zpět zavíralo aplikaci i uvnitř knihovny → Zpět nejdřív obslouží UI.
4. Sleeve: posun fronty na aktuální skladbu odroloval celou stránku (obal mimo obrazovku) → posouvá se jen seznam.
Kromě toho na počítači (náhled se zkušebními daty) opraveny 4 chyby rozložení Sleeve.

## Co NEBYLO ověřeno

Fáze 7:
- „Nový autor bez pomoci vývojáře“: úpravy CSS a příkazy dělal Claude podle návodu, vlastník jen instaloval;
  skutečný nový autor (a instalace `osp-skin` u někoho bez Rustu) nevyzkoušeny. Hotový `osp-skin.exe` se
  nikam nepublikuje – předat ho může jen vlastník.
- Otevření ZIPu klepnutím v Souborech (viz test výše) – po přidání do MediaStore znovu nezkoušeno.
- `osp-skin device` na macOS/Linuxu a s více připojenými zařízeními (`--serial`) – jen Windows, jeden telefon.
- Náhled v prohlížeči jen v Chromiu (panel aplikace); Firefox/Safari ne.


Fáze 6:
- Měřič na skutečné hudbě (jen syntetické úseky) – proto `--beat` nebyl zaveden.
- Stav `data-size="mini"` v rozdělené obrazovce (nastavuje se z výšky okna; vizuálně nekontrolováno).
- Spotřeba baterie s/bez vizualizace (jen CPU v popředí).


Fáze 5:
- Minutový časovač a „konec skladby“ na zařízení (ověřen „konec alba“, stejná cesta kódu).
- Limit a vymazání cache obalů na zařízení (implementováno, nespuštěno).
- Bluetooth vs. kabel zvlášť (vlastník testoval odpojení sluchátek obecně).


Fáze 3:
- Klepnutí na ZIP přímo v aplikaci Soubory a sdílení z jiné aplikace (ověřeno stejným záměrem VIEW z adb;
  filtr pro SEND je v manifestu, ale ručně nevyzkoušen).
- Točení cívek v Decku při hraní (vlastník měl pozastavenou vlastní nahrávku, nechtěl jsem ji spouštět).
- Vestavěné skiny zatím nemají `preview.png` (správce ukazuje karty); náhledy ze screenshotů by obsahovaly
  názvy skladeb vlastníka – udělat s testovací knihovnou.


Fáze 4:
- **Přechod mezi skladbami s jiným formátem** (např. 44,1 → 48 kHz) na zařízení – test jsem vynechal,
  abych nepřepsal frontu, kterou vlastník právě poslouchal. Kód: dohrání + nový AudioTrack.
- Repeat ONE na zařízení (jen repeat ALL); crossfade mezi různými formáty (záměrně se nedělá).
- Seek přímo z ovládání na zamčené obrazovce prstem (MediaSession má povelený seek, ověřena pozice).
- Poslechové posouzení EQ – ověřeno numericky v testech a bez underrunů na zařízení, ne sluchem.
- Pokud se během posledních ~0,25 s skladby (nebo během crossfadu) změní fronta, už zapsaná další
  skladba dohraje podle původní fronty (vědomé omezení).

Fáze 2:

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

1. Zopakovat klepnutí na ZIP v aplikaci Soubory (soubor stažený/zkopírovaný běžně, ne přes adb).
2. Náhledy `preview.png` pro Raster, Sleeve a Deck z testovací knihovny.
3. **Fáze 8 · v0.8 – iOS se stejnými skiny** – jen pokud ji vlastník chce (vyžaduje Mac a Xcode).

Poznámka: v telefonu je aktivní testovací skin „Test autora“ (`retro`) a starší „Ovládání dole“ – obojí lze
smazat v ☰ → Skiny…, výchozí vrátí ☰ → Obnovit výchozí skin. Crossfade 3 s a ReplayGain z testů fáze 4
zůstávají zapnuté. Fronta je jen testovací skladba „Měřič – úseky“.
