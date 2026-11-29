# Testovací soubory

Všechny soubory jsou vygenerované synteticky (sinusový tón z `ffmpeg -f lavfi sine`),
neobsahují žádnou cizí nahrávku a lze je volně používat.

| Soubor | Obsah |
|---|---|
| `sine440_44k1_stereo.mp3` | 440 Hz, 2 s, 44,1 kHz, stereo, MP3 128 kb/s (LAME) |
| `sine660_48k_mono24.flac` | 660 Hz, 1,5 s, 48 kHz, mono, FLAC 24 bit |
| `garbage.mp3` | textový soubor s příponou .mp3 – musí být odmítnut chybou, ne pádem |
| `empty.flac` | prázdný soubor |

Znovu vygenerovat: `tools/make-test-audio.sh` (vyžaduje ffmpeg).
