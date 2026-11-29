# Skiny – veřejný formát v1

Skin mění vzhled **i rozložení** Old School Playeru čistým CSS. Všechny skiny – vestavěné (Raster, Sleeve,
Deck) i komunitní – kreslí stejný HTML dokument a používají stejné povely, frontu i přehrávač. Vestavěné
skiny používají jen to, co je popsané tady; projdou stejným validátorem jako komunitní (`cargo test`).

Návod krok za krokem: [CREATE_SKIN.md](CREATE_SKIN.md). Vzor: `skins/starter` (v aplikaci ☰ → Uložit vzor skinu).

## Balíček

ZIP se souborem `skin.json` a `style.css` v kořeni (nebo v jediné složce – ta se při instalaci odstraní).

| Soubor | Povinný | Poznámka |
|---|---|---|
| `skin.json` | ano | manifest, viz níže |
| `style.css` | ano | UTF-8; načte se za základním `ui/base.css` |
| `preview.png` / `.jpg` / `.webp` | ne | náhled ve správci skinů (ideálně čtverec 256 px) |
| obrázky `.png .jpg .jpeg .webp .gif` | ne | odkazované přes `url(cesta)` |
| fonty `.woff2 .woff .ttf .otf` | ne | přes `@font-face { src: url(font.woff2) }` – licence fontu musí distribuci dovolovat |
| `.txt`, `.md` | ne | licence, poznámky |

### skin.json

```json
{
  "format": 1,
  "id": "muj-skin",
  "name": "Můj skin",
  "version": "1.0.0",
  "author": "Jméno",
  "description": "Krátký popis do správce skinů."
}
```

| Klíč | Pravidlo |
|---|---|
| `format` | **verze formátu**, povinná, teď `1`. Vyšší číslo aplikace odmítne s výzvou k aktualizaci (`unsupported-format`). |
| `id` | povinné, 2–40 znaků `a-z 0-9 -`, začíná písmenem/číslicí. Import skinu se stejným `id` nahradí starou verzi – **až po úspěšné kontrole**; při chybě zůstane stará verze. Vyhrazená: `raster`, `sleeve`, `deck`, `default`, `starter`. |
| `name` | povinný, 1–60 znaků |
| `version` | **verze skinu**, povinná, 1–20 znaků `a-z A-Z 0-9 . - +` (např. `1.2.0`) |
| `author` | volitelný, max. 80 znaků |
| `description` | volitelný, max. 300 znaků |
| `widget` | volitelný (od v0.5): `{"background": "#rrggbb", "foreground": "#rrggbb", "accent": "#rrggbb"}` – jediné, co nativní widget ze skinu přebírá (CSS do widgetu nejde). Jen tyto tři klíče, jen barvy `#rgb`/`#rrggbb`; bez nich výchozí vzhled. |

Neznámé klíče se ignorují (budoucí rozšíření formátu v1 je nerozbijí).

### Limity a bezpečnost

| Limit | Hodnota | Kód odmítnutí |
|---|---|---|
| velikost ZIPu | 8 MB | `too-large` |
| počet souborů | 64 | `too-many-files` |
| jeden soubor po rozbalení | 2 MB (počítá se skutečně rozbalené, ne údaj z hlavičky) | `file-too-large` |
| vše po rozbalení | 8 MB | `too-large` |
| zanoření složek | max. 4 úrovně | `too-deep` |
| cesty | žádné `..`, absolutní cesty, `\`, `:` | `bad-path` |
| typy souborů | jen z tabulky výše; **žádný JavaScript, HTML, SVG** | `forbidden-type` |

Pravidla pro `style.css`:

| Zakázáno | Kód |
|---|---|
| `@import` | `css-import` |
| URL se schématem (`https:`, `http:`, `file:`, `content://`, `blob:` …), `//server`, `data:` jiné než `data:image/png\|jpeg\|gif\|webp` – i mimo `url()`, např. v `image-set("…")` | `css-external` |
| `url()` mimo balíček (`/…`, `../…`) | `css-outside` |
| `url()` na soubor, který v balíčku není | `css-missing-file` |
| `expression()`, `javascript:`, `-moz-binding`, `behavior:`, `src()` | `css-active` |

Další kódy: `not-zip`, `duplicate`, `missing-manifest`, `missing-css`, `bad-manifest`, `bad-css`, `reserved-id`.
Kontrolu dělá `player-core/src/skin.rs` – v aplikaci i v nástroji `osp-skin` (viz CREATE_SKIN.md).
Odmítnutí nese `code`, `message`, `file` a u CSS a chybného JSON v `skin.json` i `line` (řádek od 1;
komentáře řádky neposouvají).

I kdyby něco prošlo, stránka má CSP bez sítě a cizích skriptů, WebView blokuje všechny požadavky mimo
aplikaci a aplikace nemá oprávnění INTERNET. Skin nemá přístup k nativnímu rozhraní (jen vlastní JS
aplikace) a **nemůže měnit zvuk** – EQ, ReplayGain a crossfade patří nastavení přehrávače.

## Dokument, který skin stylizuje

Stejné HTML pro všechny skiny (`ui/index.html`). Části (třídy) jsou stabilní kontrakt v1:

| Část | Obsah |
|---|---|
| `.player` | kořen; nese stavy a proměnné (níže) |
| `.artwork` › `.artwork-card` › `.artwork-image`, `.artwork-initial`, `.artwork-title` | obal alba, nebo typografická karta (iniciála + název) |
| `.display` › `.display-status`, `.display-title` › `.display-title-text`, `.display-artist`, `.display-meta` (`.display-position`, `.display-format`, `.display-sleep` – časovač spánku), `.display-time` (`.time-elapsed`, `.time-separator`, `.time-total`) | displej |
| `.timeline` › `.timeline-bar` (posuvník, `role="slider"`) › `.timeline-fill` | průběh a seek |
| `.transport` › `.btn.btn-prev`, `.btn.btn-play-pause`, `.btn.btn-next`, `.btn.btn-folder` | ovládání; uvnitř `.icon` a `.label`, u play/pause `.icon-play`, `.icon-pause`, `.label-play`, `.label-pause` |
| `.modes` › `.btn.btn-shuffle`, `.btn.btn-repeat` (› `.repeat-one`) | náhodně / opakování (`aria-pressed`) |
| `.views` › `.view-button[data-view="player\|library\|lyrics"][aria-pressed]` | přepínač pohledů |
| `.queue` › `.queue-header` (`.queue-heading`, `.queue-count`), `.queue-list` › `.queue-item[aria-current]` › `.queue-button` (`.queue-number`, `.queue-title`), `.queue-tool` (`.queue-up`, `.queue-down`, `.queue-remove`); `.queue-empty` | fronta |
| `.library` › `.library-tabs` › `.library-tab[data-tab][aria-selected]`; `.library-toolbar` (`.library-search`, `.library-sort`); `.library-header` (`.library-back`, `.library-heading`, `.library-actions`); `.library-list`; `.library-empty`; `.scan-status` (`.scan-text`, `.scan-buttons`) | knihovna |
| `.lib-row` (`.lib-track`, `.lib-album`, `.lib-artist`, `.lib-folder`, `.lib-root`, `.lib-playlist`, `.lib-new`; `[data-unavailable]`) › `.lib-main` › `.lib-thumb` / `.lib-thumb-card` / `.lib-number`, `.lib-text` (`.lib-title`, `.lib-sub`), `.lib-meta`; `.lib-more`, `.lib-move` (`.lib-up`, `.lib-down`), `.lib-remove` | řádky knihovny |
| `.lyrics` › `.lyrics-list` › `.lyrics-item[aria-current]` › `.lyrics-line`; `.lyrics-empty` | text skladby (.lrc) |
| `.sheet` › `.sheet-panel` › `.sheet-title`, `.sheet-body`, `.sheet-close`; uvnitř `.sheet-option`, `.sheet-form`, `.sheet-input`, `.sheet-ok`, `.sheet-danger`, `.sheet-text`, `.audio-row`, `.audio-eq`, `.audio-band`, `.skin-item` … | panely (akce, zvuk, skiny) |
| `.message` | krátké hlášení |
| `.meter` › `.meter-bar.meter-level`, `.meter-bass`, `.meter-mid`, `.meter-treble` | měřič úrovně (v0.6); **ve výchozím stavu skrytý** – skin ho zobrazí a nastyluje přes proměnné níže |
| `.btn-small` | malá tlačítka (knihovna, panely) |

### Stavy (atributy na `.player`)

| Atribut | Hodnoty |
|---|---|
| `data-state` | `idle`, `loading`, `playing`, `paused`, `ended`, `error` |
| `data-want` | `true` když uživatel chce hrát (i během načítání) |
| `data-empty` | `true` když je fronta prázdná |
| `data-view` | `player`, `library`, `lyrics` |
| `data-tab` | `tracks`, `albums`, `artists`, `folders`, `playlists` |
| `data-cover` | `true` když je k dispozici obrázek obalu |
| `data-shuffle` | `true` / `false` |
| `data-repeat` | `off`, `all`, `one` |
| `data-lyrics` | `true` když má skladba text |
| `data-scanning` | `true` během skenu knihovny |
| `data-seeking` | `true` během tažení po časové ose |
| `data-sheet` | `open` když je otevřený panel |
| `data-sleep` | `off`, `minutes`, `end_of_track`, `end_of_album` (časovač spánku) |
| `data-viz` | `on` / `off` – uživatel vypnul vizualizaci (proměnné měřiče pak zůstanou 0) |
| `data-motion` | `full` / `calm` – klidný režim (v aplikaci nebo systémové omezení pohybu): méně pohybu, žádné blikání |
| `data-size` | `normal` / `mini` – malé okno (výška ≤ 480 px: rozdělená obrazovka, na šířku) |
| `data-fullscreen` | `true` během celé obrazovky (☰ → Celá obrazovka; ven tlačítkem Zpět) |

Na `<html>`: `data-skin` = id aktivního skinu.

### Proměnné (na `.player`)

| Proměnná | Význam |
|---|---|
| `--progress` | 0–1, průběh skladby ze skutečné pozice přehrávání |
| `--art-hue` | 0–359, odstín odvozený z názvu (pro karty bez obalu) |
| `--level` | 0–1, celková úroveň zvuku (RMS, −60…0 dBFS lineárně), VU balistika: náběh ~10 ms, pokles ~300 ms |
| `--bass` | 0–1, pásmo pod 250 Hz |
| `--mid` | 0–1, pásmo 250 Hz–4 kHz |
| `--treble` | 0–1, pásmo nad 4 kHz |

Hodnoty měřiče se počítají v Rustu ze skutečného zvuku (po EQ) a do stránky jdou jen tato čtyři čísla –
~30×/s, v klidném režimu 5×/s, a **jen když je obrazovka vidět** (zhasnutý displej nebo aplikace na pozadí
= nic se nepočítá ani neposílá). Odpovídají tomu, co je právě slyšet (ne tomu, co se zapisuje do bufferu).
Při tichu a po pauze klesnou plynule k nule. Pásma jsou hrubá (filtry 12 dB/okt.) – tón v jednom pásmu
se částečně projeví i v sousedním.

`--beat` záměrně není: zadání ho připouští jen s definovaným chováním ověřeným na různých nahrávkách.
Doporučení pro skiny: měřič neanimujte blikáním; v `data-motion="calm"` použijte delší `transition`
nebo jen intenzitu barvy/stínu.

### Akce

Tlačítka nesou `data-action` (`prev`, `play-pause`, `next`, `pick-folder`, `shuffle`, `repeat`, `view`, `tab`,
`play-index` …). Skin je **nemůže přidávat ani měnit** – smí je stylovat, přesouvat (Grid, Flexbox, `order`)
nebo skrýt. Skrytím důležité akce si autor může skin rozbít; pro takový případ je vždy k dispozici nativní
☰ Nabídka → Obnovit výchozí skin.

## Kompatibilita

Formát v1 se bude rozšiřovat jen přidáváním (nové části, stavy, proměnné). Stávající třídy a atributy se
nepřejmenují. Změna, která by staré skiny rozbila, zvýší `format` na 2.
