# Old School Player – roadmapa

Offline hudební přehrávač pro Android (později iOS). Přehrávací jádro v Rustu, nativní shell
v Kotlinu, uživatelské rozhraní v HTML/CSS ve WebView. Hlavní myšlenka: uživatel si obyčejným CSS
udělá z přehrávače vlastní přístroj – nejen barvy, ale i rozložení. Všichni sdílejí stejné příkazy,
frontu a motor.

Skutečný stav práce je v [STATUS.md](STATUS.md). V jednom běhu se pracuje jen na nejbližší
nedokončené fázi.

## Pevné architektonické hranice

- **Rust** vlastní dekódování a později audio zpracování. Nezná Activity, WebView, CSS ani skin.
- **Kotlin** vlastní přístup k souborům, službu, audio výstup, systémové ovládání a komunikaci s UI.
  WebView nevlastní životní cyklus hudby.
- **WebView** zobrazuje stav a posílá omezenou sadu příkazů. Žádné HTML `<audio>`. Po znovuvytvoření
  si UI vyžádá stav; nikdy znovu neotevírá skladbu.
- **Skin** je deklarativní balíček: CSS, obrázky, lokální fonty, manifest. Žádný uživatelský JS,
  externí URL, přístup k souborům telefonu ani volání nativních metod.
- **Jeden vlastník stavu přehrávání.** UI, notifikace i sluchátka ovládají tentýž přehrávač.
- **Offline je výchozí.** Složka, přehrávání, skiny a knihovna fungují bez účtu a internetu.
- **Záchrana:** nativní „Obnovit výchozí skin“ funguje i po chybě CSS nebo pádu webové části.

## Pravidla práce

- Knihovny a platformní API ověřovat v oficiální dokumentaci/zdrojích; verze pevně a s lockfily.
- Bez zařízení/SDK/podpisu neoznačovat ruční test za provedený. Mock, časovač ani animace nejsou audio.
- Žádné nevyžádané velké refaktory ani prázdná rozhraní pro hypotetické funkce.
- Na konci běhu aktualizovat STATUS.md. Nic nepublikovat do obchodů, žádné klíče v repu.

---

## Fáze 1 · v0.1 — Hrající Android prototyp a dva skiny

**Cíl:** vyberu složku, pustím vlastní skladbu a uprostřed přehrávání změním celý vzhled bez výpadku zvuku.

1. Sestavitelná kostra: Rust knihovna, Android app, JNI, lokální WebView, Gradle wrapper, čisté sestavení, cílové ABI. Ověřit Kotlin → Rust → Kotlin.
2. Výběr hudby přes systémový výběr adresáře, trvalé oprávnění. MP3 + FLAC přímo ve složce, řazeno podle názvu. Jen `content://` URI.
3. Dekódování MP3/FLAC v Rustu (Symphonia). Zdokumentované vlastnictví deskriptoru. PCM / konec / chyba. Nepodporovaný zdroj = srozumitelná chyba.
4. Zvuk a fronta: `AudioTrack` mimo hlavní vlákno, skutečná frekvence a kanály, play/pause/resume/prev/next, auto-přechod, průběh. Ruční přepnutí zahodí čekající audio, přirozený konec nesežere poslední tón.
5. Služba, audio focus, systémové play/pause. Media3 jen jako adaptér vlastního enginu. Žádná druhá smyčka po zamčení/rotaci/návratu.
6. Společný dokument UI: `.player`, `.artwork`, `.display`, `.timeline`, `.transport`, `.queue`; stabilní `data-action`, aktuální skladba, přístupné názvy. Bez obalu typografická karta.
7. Skiny **Raster** (zelený LCD, hranatá tlačítka, hustý seznam, bez obalu) a **Sleeve** (dominantní obal/karta, velká pauza, vzdušné, seznam níž). Rozdíl viditelný i černobíle.
8. Přepnutí za běhu: nový stylesheet, starý odpojit až po úspěchu; bez reloadu a restartu; při chybě zachovat vzhled; volbu uložit.
9. Import lokálního ZIPu (`skin.json` + `style.css`) s bezpečnými limity: počet souborů, rozbalená velikost, úniky cest, aktivní obsah, síť.

**Test dokončení:** MP3 a FLAC s odlišnými parametry; během skladby Raster → Sleeve → vlastní ZIP bez přerušení zvuku a s plynulou pozicí; pauza ovládá tutéž skladbu; zamknout telefon, pozastavit systémovým ovládáním, vrátit se; chybný ZIP a prázdná složka. Automatické a ruční výsledky zapsat zvlášť.

**Nedělat:** SQLite, rekurzivní knihovnu, EQ, editor, vizualizér, skenování celého telefonu, iOS.

## Fáze 2 · v0.2 — Knihovna, obaly a playlisty

Rekurzivní sken jen povolených složek (mimo UI, zrušitelný, opakovatelný; vždy nabídnout ruční přesken). Metadata v Rustu (`lofty`), index v `rusqlite` v interním úložišti. Migrace: skladby, alba, interpreti, playlisty, položky s vlastním pořadím; název ≠ identifikátor; opakovaný sken bez duplicit; nedostupná složka nemaže playlisty. Obal: vložený → `cover.jpg` → typografická karta; náhledy. Záložky Skladby/Alba/Interpreti/Složky, hledání, řazení, playlisty s přeuspořádáním; fronta oddělená od playlistu.

**Hotovo, když:** druhý sken neduplikuje, poškozený tag neshodí sken, chybějící obal nerozbije UI, playlist po restartu drží pořadí; změřit otevření a hledání (odděleně od prvního skenu).

## Fáze 3 · v0.3 — Veřejný formát skinů v1

`skin.json` s `id`, názvem, autorem, verzí skinu a verzí formátu; dokumentované soubory, části, akce, stavy a proměnné. Instalace přes Files a Sdílet, seznam, náhled, aktivace, odstranění, bezpečná obnova; aktualizace nezničí funkční verzi. Jeden validační kontrakt pro app i nástroje; dokumentované limity; importované soubory bez přístupu k privilegovanému JS. Třetí originální skin testující hranice, starter ZIP, stránka „Vytvoř si vlastní skin“. Oficiální skiny používají jen veřejné možnosti.

**Hotovo, když:** člověk jen úpravou CSS změní rozložení, přesune ovládání a nainstaluje výsledek; neplatný manifest, chybějící CSS, velký archiv a externí obsah jsou odmítnuty s vysvětlením.

## Fáze 4 · v0.4 — Přehrávání na celé album

Spolehlivý seek, změny fronty za běhu, „Přehrát jako další“, shuffle, repeat one/all; uložená fronta a pozice bez autoplay. Gapless ověřený na děleném signálu. Volitelný crossfade 0–10 s (výchozí vypnuto; definované chování pro další/seek/změnu formátu). ReplayGain a 10pásmový EQ s presety, ochrana proti přebuzení; skin nemění zvuk. Lokální `.lrc` se zvýrazněním a skokem.

**Hotovo, když:** album bez nechtěné mezery; po seeku souhlasí zvuk, čas, text i systémová pozice; úpravy fronty nerozbijí hrající skladbu; testy krátkých skladeb, různých sample rate a rychlého next/pause.

## Fáze 5 · v0.5 — Android pro skutečné používání

Metadata, obal, next/prev a seek v systémových plochách. Kabelová i BT sluchátka, odpojení výstupu, ztráta focusu, návrat po přerušení; uživatelská pauza ≠ dočasné přerušení. Sleep timer (konec skladby/alba). Malý a velký widget (ze skinu jen definované barvy/obrázek). Nastavení složek, skenu a cache obalů.

**Hotovo, když:** proveden scénář „cesta se zamčeným telefonem“ a v každém kroku stav UI odpovídá zvuku.

## Fáze 6 · v0.6 — Skiny reagující na hudbu

Nejdřív skutečná `--level` z PCM (VU metr), potom `--bass`, `--mid`, `--treble`; `--beat` jen s definovaným chováním. Do UI agregované hodnoty s omezenou frekvencí; při neviditelné obrazovce stop; respektovat omezení pohybu. Sloty a stavy `playing`, `paused`, `mini`, `fullscreen`. Všechny v1 skiny fungují beze změny.

**Hotovo, když:** metr reaguje na ticho/hlasitost/pauzu; starý skin funguje; změřena zátěž s vizualizací a bez ní.

## Fáze 7 · v0.7 — Nástroje pro autory skinů

Příkazy: založit ze šablony, validovat, zabalit, vývojový náhled (nejdřív na počítači, pak live na připojeném Androidu; ne v release buildu). Při chybě zachovat poslední funkční náhled a ukázat soubor/důvod/řádek. Dokumentace a pět příkladů (LCD, velká pauza, obal, alternativní fronta, VU metr).

**Hotovo, když:** nový autor podle README rozbalí starter, přesune transport, ověří na telefonu a vytvoří ZIP sám.

## Fáze 8 · v0.8 — iOS se stejnými skiny

Swift shell, lokální web UI, platformní audio, výběr souborů; sdílet Rust jádro, DSP, kontrakt skinů a UI. Pozadí, Control Center, přerušení, změna výstupu. Import skinů, safe areas, fonty. Instrukce k sestavení a interní distribuci.

**Hotovo, když:** tentýž ZIP funguje na Androidu i iPhonu; chybějící iOS vybavení neblokuje Android vydání.

## Fáze 9 · v0.9 — Výkon, záloha a přístupnost

Testovací knihovna 10 000 položek; měřit zvlášť první indexování, studený start, první použitelný seznam (cíl 1 s), hledání, obaly; paměť, dlouhé přehrávání, spotřeba (se zařízením a podmínkami). Export/import playlistů, nastavení a skinů; párování skladeb na novém telefonu. Odebrané oprávnění, odpojené úložiště, poškozené audio, obří obal, chybný skin, plný disk, přerušená migrace. Čtečka obrazovky, velké písmo, omezený pohyb.

**Hotovo, když:** report výkonu s reálnými čísly, ověřená obnova zálohy, seznam omezení; kritické chyby blokují vydání.

## Fáze 10 · v1.0 — Veřejné vydání

Release build, návody, changelog, soukromí, licence (potvrdí vlastník), původ assetů. Podklady pro F-Droid / Google Play (podpis a zveřejnění dělá vlastník). Malá kurátorovaná galerie bez účtů, se stejným validátorem; neblokuje lokální import. Žádná skrytá analytika.

**Hotovo, když:** nový tester z release buildu vybere hudbu, přehraje album, importuje skin a obnoví výchozí vzhled.

## Po v1.0 — jen na výslovný výběr vlastníka

Vlastní hudební server (jeden backend), synchronizace přes exportní formát, desktop nad Rust jádrem, kurátorované komunitní balíčky. JavaScript ve skinech ve výchozím plánu nedělat.
