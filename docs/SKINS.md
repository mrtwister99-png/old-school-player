# Skiny – pracovní kontrakt v0.1

> Veřejný a stabilní formát v1 vznikne ve fázi 3. Tento popis odpovídá tomu, co aplikace umí teď.

Skin je složka (nebo ZIP) se souborem `skin.json` a `style.css`. Načte se až za základní
`ui/base.css` a může přepsat cokoli – barvy, písmo i celé rozložení (Grid, Flexbox, pořadí, skrytí částí).

## skin.json

```json
{ "format": 1, "id": "amber", "name": "Amber", "author": "Jméno", "version": "1.0.0" }
```

- `id`: 2–40 znaků `a-z`, `0-9`, `-`; nesmí být `raster`, `sleeve`, `default`. Import stejného `id` nahradí starou verzi (až po úspěšné kontrole).
- `name`: povinný, max. 60 znaků. `author`, `version`: volitelné.

## Části dokumentu (stejné HTML pro všechny skiny)

| Selektor | Obsah |
|---|---|
| `.player` | kořen; atributy `data-state` (`idle`, `loading`, `playing`, `paused`, `ended`, `error`), `data-empty` (`true`/`false`), `data-want` (úmysl hrát) |
| `.artwork` › `.artwork-card` › `.artwork-initial`, `.artwork-title` | typografická karta (obaly přijdou ve v0.2) |
| `.display` › `.display-status`, `.display-title` › `.display-title-text`, `.display-meta` › `.display-position`, `.display-format`, `.display-time` › `.time-elapsed`, `.time-separator`, `.time-total` | displej |
| `.timeline` › `.timeline-bar` › `.timeline-fill` | průběh |
| `.transport` › `.btn.btn-prev`, `.btn.btn-play-pause`, `.btn.btn-next`, `.btn.btn-folder` | ovládání; uvnitř `.icon` a `.label` (u play/pause `.icon-play`, `.icon-pause`, `.label-play`, `.label-pause`) |
| `.queue` › `.queue-header` (`.queue-heading`, `.queue-count`), `.queue-list` › `.queue-item[aria-current="true"]` › `.queue-button` › `.queue-number`, `.queue-title`; `.queue-empty` | fronta |
| `.message` | krátké hlášení |
| `.artwork-image` | obal alba (je-li); bez obalu skrytý, `.player[data-cover]` = `true`/`false` |
| `.display-artist` | interpret — album |
| `.views` › `.view-button[data-view="player"\|"library"][aria-pressed]` | přepínač pohledů (v0.2) |
| `.library` › `.library-tabs` (`.library-tab[data-tab][aria-selected]`), `.library-toolbar` (`.library-search`, `.library-sort`), `.library-header` (`.library-back`, `.library-heading`, `.library-actions`), `.library-list`, `.library-empty`, `.scan-status` (`.scan-text`, `.scan-buttons`) | knihovna (v0.2) |
| `.lib-row` (`.lib-track`, `.lib-album`, `.lib-artist`, `.lib-folder`, `.lib-root`, `.lib-playlist`, `.lib-new`; `[data-unavailable]`) › `.lib-main` › `.lib-thumb` / `.lib-thumb-card` / `.lib-number`, `.lib-text` (`.lib-title`, `.lib-sub`), `.lib-meta`; dále `.lib-more`, `.lib-move` (`.lib-up`, `.lib-down`), `.lib-remove` | řádky knihovny |
| `.sheet` › `.sheet-panel` › `.sheet-title`, `.sheet-body` (`.sheet-option`, `.sheet-form`, `.sheet-input`, `.sheet-ok`, `.sheet-danger`), `.sheet-close` | panel akcí |

Další atributy `.player` od v0.2: `data-view` (`player` / `library`), `data-tab`, `data-scanning`, `data-sheet`.
Fronta (`.queue`) a knihovna (`.library`) se ve vestavěných skinech dělí o tutéž oblast Gridu – vidět je vždy
jen jedna podle `data-view`.
| `html[data-skin]` | id aktivního skinu |

## Proměnné

- `--progress` (0–1) na `.player` – průběh ze skutečné pozice přehrávání.
- `--art-hue` (0–359) na `.player` – odstín odvozený z názvu skladby.

## Akce

Tlačítka nesou `data-action`: `prev`, `play-pause`, `next`, `pick-folder`, `play-index`. Skin je nemůže
přidávat ani měnit – jen je stylovat, přesouvat nebo skrýt.

## Co ZIP smí obsahovat (kontroluje `SkinZip.kt`)

- Typy: `.json .css .png .jpg .jpeg .webp .gif .woff .woff2 .ttf .otf .txt .md`. Žádné `.js`, `.html`, `.svg`.
- Max. 64 souborů, 2 MB na soubor, 8 MB rozbaleno celkem; max. 4 úrovně složek.
- Cesty bez `..`, `\`, `:` a absolutních cest. Soubory mohou být v kořeni ZIPu nebo v jediné složce.
- CSS: zakázáno `@import`, `expression()`, `javascript:`, `src()`, URL se schématem (`https:`, `file:`, …) a `//…`.
  `url()` smí mířit jen na soubor v balíčku nebo na `data:image/png|jpeg|gif|webp`.
- Navíc: stránka má CSP bez sítě a skriptů mimo aplikaci, WebView blokuje všechny požadavky mimo
  vlastní doménu a aplikace nemá oprávnění INTERNET.

## Vyzkoušení

`tests/fixtures/skins/amber` je ukázkový vlastní skin (jantarový, ovládání přesunuté nahoru).
Zabalit: `tools/pack-skin.sh tests/fixtures/skins/amber amber.zip`, v aplikaci ☰ Nabídka → Importovat skin.
Když se cokoli pokazí: ☰ Nabídka → Obnovit výchozí skin.
