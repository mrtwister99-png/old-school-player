#!/usr/bin/env sh
# Vygeneruje syntetické testovací skladby (sinusové tóny, žádné cizí nahrávky).
#   tools/make-test-audio.sh            -> tests/fixtures (malé soubory pro automatické testy)
#   tools/make-test-audio.sh device DIR -> delší skladby s různými parametry pro ruční test na telefonu
set -e
cd "$(dirname "$0")/.."
q="-loglevel error -y -f lavfi"
if [ "$1" = "device" ]; then
  out="${2:-build/device-music}"; mkdir -p "$out"
  ffmpeg $q -i "sine=frequency=440:duration=45:sample_rate=44100" -ac 2 -c:a libmp3lame -b:a 192k "$out/01 Ton A4 (MP3 44,1 kHz stereo).mp3"
  ffmpeg $q -i "sine=frequency=330:duration=20:sample_rate=48000" -ac 1 -c:a flac -sample_fmt s32 -bits_per_raw_sample 24 "$out/02 Ton E4 (FLAC 48 kHz mono 24bit).flac"
  ffmpeg $q -i "sine=frequency=880:duration=6:sample_rate=22050" -ac 1 -c:a libmp3lame -b:a 64k "$out/03 Kratky ton A5 (MP3 22 kHz mono).mp3"
  ffmpeg $q -i "sine=frequency=550:duration=15:sample_rate=96000" -ac 2 -c:a flac "$out/04 Ton (FLAC 96 kHz stereo).flac"
  echo "Hotovo: $out"
else
  out=tests/fixtures
  ffmpeg $q -i "sine=frequency=440:duration=2:sample_rate=44100" -ac 2 -c:a libmp3lame -b:a 128k "$out/sine440_44k1_stereo.mp3"
  ffmpeg $q -i "sine=frequency=660:duration=1.5:sample_rate=48000" -ac 1 -c:a flac -sample_fmt s32 -bits_per_raw_sample 24 "$out/sine660_48k_mono24.flac"
  yes "toto neni zvukovy soubor" | head -c 4000 > "$out/garbage.mp3"
  : > "$out/empty.flac"
fi
