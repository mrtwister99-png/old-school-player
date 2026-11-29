# Vytvoř si vlastní skin

Na vlastní skin nepotřebuješ Android Studio ani programování – stačí textový editor, CSS a ZIP.

## 1. Získej vzor

- **V telefonu:** ☰ Nabídka → **Uložit vzor skinu (ZIP)…** a ulož ho třeba do Stažených souborů.
- **Na počítači:** složka `skins/starter` v tomto repozitáři.

Vzor obsahuje dva soubory:

- `skin.json` – jméno skinu,
- `style.css` – vzhled, s komentáři u každé části.

## 2. Pojmenuj ho

V `skin.json` změň `id` (malá písmena, číslice, pomlčka – např. `noc-na-chate`), `name`, `author`
a při každé nové verzi zvyš `version`. `format` nech na `1`.

## 3. Uprav vzhled a rozložení

Rozložení je mřížka s pojmenovanými oblastmi. Ve vzoru je ovládání nahoře:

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
}
```

Chceš ovládání dole? Přesuň řádek `"transport"` na konec (a uprav `grid-template-rows`, aby
`1fr` patřilo oblasti `main`). Ovládání vedle displeje? Dva sloupce:

```css
.player {
  grid-template-columns: minmax(0, 1fr) 80px;
  grid-template-areas:
    "display  transport"
    "timeline transport"
    "views    views"
    "main     main";
}
.transport { flex-direction: column; }
```

Obal skryješ `.artwork { display: none; }`, popisky tlačítek `.btn .label { display: none; }`.
Na stav přehrávání reaguješ selektorem, např. `.player[data-state="playing"] .btn-play-pause { … }`.
Všechny části, stavy a proměnné jsou v [SKINS.md](SKINS.md).

Obrázky a fonty dej do složky skinu a odkazuj relativně: `background: url(textura.png);`.
Volitelný náhled pro správce skinů: `preview.png` (čtverec, ~256 px).

## 4. Zabal a nainstaluj

Zabal **obsah** složky do ZIPu (`skin.json` a `style.css` v kořeni archivu, nebo celou složku – obojí
funguje) a otevři ho v telefonu:

- ze **Souborů** klepnutím na ZIP → Old School Player, nebo
- **Sdílet** → Old School Player, nebo
- v aplikaci ☰ Nabídka → **Skiny…** → Importovat skin (ZIP)….

Aplikace se zeptá, skin ověří a hned ho použije. Správa skinů (použít, smazat, náhled) je v ☰ → Skiny….

## 5. Když něco nejde

- Odmítnutý skin: hláška říká, který soubor a proč, a má **kód** (např. `css-external`) – vysvětlení
  kódů je v [SKINS.md](SKINS.md). Původní vzhled zůstane beze změny.
- Rozbitý vzhled: ☰ Nabídka → **Obnovit výchozí skin**. Nabídka je nativní, funguje vždy.

## Pro pokročilé: kontrola na počítači

Stejný validátor, jaký používá aplikace, je jako nástroj v repozitáři (potřebuješ Rust):

```sh
cd player-core
cargo run --bin skin-check -- validate ../muj-skin          # složka nebo .zip
cargo run --bin skin-check -- pack ../muj-skin muj-skin.zip  # ověří a zabalí
```
