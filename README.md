# Old School Player

Offline hudební přehrávač pro Android, ve kterém si vzhled – včetně rozložení – uděláš obyčejným CSS.
Jeden chce malý zelený LCD a hustý seznam, druhý velký obal a obří pauzu. Oba mají stejnou aplikaci,
stejné příkazy, stejnou frontu a stejný motor.

- **Jádro v Rustu** (`player-core/`) – dekódování MP3 a FLAC (Symphonia), tagy (lofty) a index knihovny (SQLite).
- **Android v Kotlinu** (`android-app/`) – výběr složky, služba, `AudioTrack`, Media3 session.
- **UI v HTML/CSS** (`ui/`) ve WebView, **skiny** (`skins/`) jako deklarativní balíčky bez JavaScriptu.
- Bez účtu, bez internetu (aplikace nemá oprávnění INTERNET).

Stav: **v0.4 – knihovna, gapless, crossfade, EQ, ReplayGain, texty (prototyp ve vývoji; fáze 3 odložena).** Viz [docs/STATUS.md](docs/STATUS.md) a [docs/ROADMAP.md](docs/ROADMAP.md).

## Dokumentace

- [Sestavení a testy](docs/BUILD.md)
- [Skiny – kontrakt v0.1](docs/SKINS.md)
- [Roadmapa](docs/ROADMAP.md) · [Aktuální stav](docs/STATUS.md)

## Vestavěné skiny

- **Raster** – tmavý přístroj se zeleným LCD, hranatá tlačítka, kompaktní seznam.
- **Sleeve** – světlý, dominantní čtvercová karta skladby, obří tlačítko pauzy, vzdušný seznam.

Vizuální identita, ikona i skiny jsou vlastní; nepoužívá se žádná cizí grafika ani zvuky.
Licence projektu zatím nebyla zvolena – rozhodne vlastník.
