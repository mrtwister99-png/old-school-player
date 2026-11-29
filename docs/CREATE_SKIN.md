# Vytvoř si vlastní skin

Na vlastní skin nepotřebuješ Android Studio ani programování: stačí textový editor, CSS a ZIP.
Volitelně ti pomůže nástroj **`osp-skin`**: ukáže skin na počítači a sám ho obnoví po každém uložení,
přesně označí chybu (soubor a řádek) a zabalí hotový ZIP.

Celý postup na jednom místě:

| Krok | Bez nástrojů | S `osp-skin` |
|---|---|---|
| 1. vzor | ☰ → Uložit vzor skinu (ZIP), rozbalit | `osp-skin new muj-skin` |
| 2. úpravy | textový editor | textový editor + `osp-skin preview muj-skin` (náhled v prohlížeči) |
| 3. kontrola v telefonu | nainstalovat ZIP | `osp-skin device muj-skin` (živě, jen debug build) |
| 4. hotový ZIP | zabalit složku | `osp-skin pack muj-skin` |

## 1. Získej vzor

- **V telefonu:** ☰ Nabídka → **Uložit vzor skinu (ZIP)…**, ulož ho (např. do Stažených souborů),
  přenes do počítače a **rozbal do složky**.
- **Nástrojem:** `osp-skin new muj-skin` založí složku `muj-skin` se vzorem (id `muj-skin`).
  Jméno a id můžeš dát rovnou: `osp-skin new noc --id noc-na-chate --name "Noc na chatě"`.
- **V repozitáři:** složka `skins/starter`.

Vzor obsahuje dva soubory:

- `skin.json` – jméno a verze skinu,
- `style.css` – vzhled, s komentáři u každé části.

## 2. Pojmenuj ho

V `skin.json` změň `id` (malá písmena, číslice, pomlčka, např. `noc-na-chate`), `name` a `author`.
Při každé nové verzi zvyš `version`. `format` nech na `1`. Id `raster`, `sleeve`, `deck`, `default`
a `starter` patří vestavěným skinům.

## 3. Uprav vzhled a rozložení

Spusť si náhled (volitelné, viz [Náhled na počítači](#náhled-na-počítači)) a měň `style.css`.

Rozložení je mřížka s pojmenovanými oblastmi. Ve vzoru je ovládání (`transport`) nahoře:

```css
.player {
  grid-template-areas:
    "transport"
    "artwork"
    "display"
    "timeline"
    "modes"
    "views"
    "main";
  grid-template-rows: auto auto auto auto auto auto 1fr;
}
```

**Ovládání dole pod časovou osou:** přesuň řádek `"transport"` za `"timeline"`. `1fr` v
`grid-template-rows` musí zůstat u poslední oblasti `main` (fronta, knihovna, text), jinak se
seznam nevejde. Počet hodnot v `grid-template-rows` = počet řádků.

```css
  grid-template-areas:
    "artwork"
    "display"
    "timeline"
    "transport"
    "modes"
    "views"
    "main";
```

**Ovládání ve sloupci vedle displeje:** dva sloupce.

```css
.player {
  grid-template-columns: minmax(0, 1fr) 80px;
  grid-template-areas:
    "display  transport"
    "timeline transport"
    "views    views"
    "main     main";
  grid-template-rows: auto auto auto 1fr;
}
.transport { flex-direction: column; }
```

Další časté úpravy:

- Skrýt obal: `.artwork { display: none; }`.
- Na stav přehrávání reaguješ selektorem: `.player[data-state="playing"] .btn-play-pause { … }`.
- **Popisky tlačítek** neskrývej přes `display: none` (aplikace je přepíná podle stavu a tvoje pravidlo
  by prohrálo). Použij skrytí jen pro oči, čtečka obrazovky je přečte dál:
  `.btn .label { position: absolute; width: 1px; height: 1px; overflow: hidden; clip-path: inset(50%); }`
- Obrázky a fonty dej do složky skinu a odkazuj relativně: `background: url(textura.png);`.
- Volitelný náhled pro správce skinů: `preview.png` (čtverec, ~256 px).

Všechny části (třídy), stavy (`data-…`) a proměnné (`--progress`, `--level` …) jsou v [SKINS.md](SKINS.md).

### Pět hotových příkladů

Ve složce [`skins/examples`](../skins/examples) jsou malé funkční skiny. Každý ukazuje jednu věc a dá
se rovnou nainstalovat nebo otevřít v náhledu (`osp-skin preview skins/examples/lcd`):

| Složka | Co ukazuje |
|---|---|
| `lcd` | jen displej jako jantarový LCD; stav `data-state`, blikání vypnuté v klidném režimu |
| `velka-pauza` | obří tlačítko přehrát/pauza; mřížka uvnitř `.transport`, barva podle stavu |
| `obal` | obal přes celou šířku a text na něm; `data-cover`, `--art-hue`, dvě části v jedné oblasti |
| `fronta` | fronta jako papírový obal kazety, ovládání ve sloupci; `aria-current`, `.queue-tool` |
| `vu-metr` | sloupce podle zvuku; `.meter`, `--level/--bass/--mid/--treble`, `data-motion` |

## 4. Zabal a nainstaluj

**S nástrojem:** `osp-skin pack muj-skin` skin zkontroluje a vytvoří `muj-skin-1.0.0.zip`
(jméno podle id a verze; jiné jméno: `osp-skin pack muj-skin hotovo.zip`).

**Bez nástroje:** zabal **obsah** složky do ZIPu. `skin.json` a `style.css` musí být v kořeni archivu
nebo v jediné složce, obojí funguje. Ve Windows: označ soubory → pravé tlačítko → Komprimovat do ZIP.

ZIP přenes do telefonu a otevři ho:

- ze **Souborů** klepnutím na ZIP → Old School Player, nebo
- **Sdílet** → Old School Player, nebo
- v aplikaci ☰ Nabídka → **Skiny…** → Importovat skin (ZIP)….

Aplikace se zeptá, skin ověří a hned ho použije. Správa skinů (použít, smazat, náhled) je v ☰ → Skiny….

## 5. Když něco nejde

- **Odmítnutý skin:** hláška říká soubor, **řádek** a důvod a má kód (např. `css-external`).
  Vysvětlení kódů je v [SKINS.md](SKINS.md). Původní vzhled zůstane beze změny.
- **Rozbitý vzhled:** ☰ Nabídka → **Obnovit výchozí skin**. Nabídka je nativní a funguje vždy.

## Nástroj osp-skin

Jeden program bez instalace dalších věcí. Kontrolu dělá **stejný kód jako aplikace**, takže co projde
tady, projde i v telefonu. Všechno běží jen na tvém počítači, nic se neodesílá na internet.

**Získání:** kdo má Rust, sestaví ho z repozitáře:

```sh
cd player-core
cargo build --release --bin osp-skin
# výsledek: player-core/target/release/osp-skin(.exe) – jeden soubor, jde předat dál
```

Případně ho spustí rovnou: `cargo run --release --bin osp-skin -- validate ../muj-skin`.

| Příkaz | Co dělá |
|---|---|
| `osp-skin new <složka> [--id …] [--name "…"]` | nová složka se vzorem |
| `osp-skin validate <složka\|soubor.zip>` | kontrola, stejná jako při instalaci v telefonu |
| `osp-skin pack <složka> [výstup.zip]` | kontrola a instalovatelný ZIP |
| `osp-skin preview <složka> [--port 8790]` | náhled na počítači, obnovuje se sám |
| `osp-skin device <složka> [--serial …] [--once]` | živý náhled na připojeném telefonu (debug build) |

Chyba vypadá třeba takhle:

```
✗ style.css, řádek 22: odkazovaný soubor „chybi.png“ v balíčku chybí [css-missing-file]
```

### Náhled na počítači

```sh
osp-skin preview muj-skin
```

Otevři v prohlížeči `http://127.0.0.1:8790/`. Uvidíš aplikaci ve „telefonu“: **stejné HTML, CSS a JS
jako v aplikaci**, jen místo hudby jsou ukázková data. Po každém uložení souboru se skin sám obnoví.

Vlevo je panel, kterým nastavíš stavy, na které skin reaguje:

- velikost okna (telefon, malý telefon, na šířku a rozdělená obrazovka = `data-size="mini"`, tablet),
- hraje / pauza / načítá / chyba / prázdná fronta, s obalem i bez, s textem i bez, dlouhý název, časovač,
- pohled Přehrávač / Knihovna / Text,
- měřič: simulace (vypočtená křivka, **ne skutečný zvuk**) nebo ruční posuvníky pro `--level` …,
  vizualizace vypnutá, klidný režim, celá obrazovka,
- dole výpis aktuálních atributů `data-…`.

Ovládací prvky v samotném „telefonu“ fungují také (pauza, další, fronta, knihovna).

**Při chybě** se nahoře objeví červený rámeček se souborem, řádkem a důvodem a náhled dál ukazuje
**poslední funkční verzi**. Po opravě rámeček zmizí a skin se obnoví.

Náhled je dobrý na rozložení a barvy. Písma, velikost displeje a dotyk ale vždy ověř i v telefonu.

### Živý náhled v telefonu

Funguje jen s **debug buildem** aplikace (sestaveným z repozitáře, viz [BUILD.md](BUILD.md)) a s telefonem
připojeným kabelem a zapnutým **laděním přes USB** (`adb devices` ho musí ukázat). Release build tento
vývojový kanál vůbec neobsahuje.

```sh
osp-skin device muj-skin
```

Nechej běžet a měň soubory. Po každém uložení se skin zkontroluje, pošle do telefonu a hned zobrazí.
V telefonu musí být otevřená aplikace. Při chybě se v telefonu ukáže hláška (soubor, řádek, důvod)
a zůstane poslední funkční vzhled. Ukončení: Ctrl+C.

Náhled se v aplikaci **neukládá**: po restartu aplikace nebo po výběru jiného skinu platí zase tvoje
normální volba. Skin trvale nainstaluješ jako ZIP (krok 4).

Technicky: nástroj zapíše skin přes `adb run-as` do soukromé složky aplikace a pošle jí broadcast.
Přijímač existuje jen v debug buildu a poslat mu zprávu smí jen `adb shell` (oprávnění DUMP), ne jiné
aplikace v telefonu. Aplikace skin před zobrazením znovu zkontroluje.
