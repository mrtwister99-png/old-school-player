#!/usr/bin/env python3
"""Vygeneruje reprodukovatelnou testovací knihovnu (syntetické tóny, žádné cizí nahrávky).

    python tools/make-test-library.py [výstup] [počet_alb] [skladeb_na_album]

Výchozí: build/test-library, 30 alb × 10 skladeb = 300 skladeb, 10 interpretů.
Obsahuje: tagy s diakritikou, vložené obaly (každé 3. album), cover.jpg ve složce
(každé 3. album s posunem), alba bez obalu, vnořené složky, skladby bez tagů a soubory
s poškozeným ID3 tagem. Vyžaduje ffmpeg v PATH.
"""
import os
import subprocess
import sys

out = sys.argv[1] if len(sys.argv) > 1 else "build/test-library"
albums = int(sys.argv[2]) if len(sys.argv) > 2 else 30
per_album = int(sys.argv[3]) if len(sys.argv) > 3 else 10

ARTISTS = ["Žluťoučký Kůň", "Raster Band", "Kvartet Sinus", "Pán Oscilátorů", "Šumák",
           "Delta Echo", "Měsíční Tón", "Okruh 8", "Řeka Hertzů", "Ozvěna"]
WORDS = ["Ráno", "Večer", "Noc", "Déšť", "Cesta", "Most", "Světlo", "Stín", "Vlak", "Moře",
         "Hory", "Město", "Okno", "Sen", "Vítr", "Kámen", "Plamen", "Řeka", "Les", "Hvězda"]


def ff(*args):
    subprocess.run(["ffmpeg", "-loglevel", "error", "-y", *args], check=True)


os.makedirs(out, exist_ok=True)
n = 0
for a in range(albums):
    artist = ARTISTS[a % len(ARTISTS)]
    album = f"{WORDS[a % len(WORDS)]} {a + 1:02d}"
    year = 1980 + (a * 7) % 45
    folder = os.path.join(out, artist, album) if a % 5 else os.path.join(out, "Kompilace", f"CD{a // 5 + 1}", album)
    os.makedirs(folder, exist_ok=True)
    hue = (a * 37) % 360
    cover_src = os.path.join(out, f".cover{a}.png")
    ff("-f", "lavfi", "-i", f"color=c=0x{(hue * 7919) % 0xFFFFFF:06x}:s=300x300:d=1,"
       f"drawbox=x=40:y=40:w=220:h=220:color=0x{(hue * 104729) % 0xFFFFFF:06x}:t=30", "-frames:v", "1", cover_src)
    embedded = a % 3 == 0
    if a % 3 == 1:
        ff("-i", cover_src, os.path.join(folder, "cover.jpg"))
    for t in range(per_album):
        n += 1
        title = f"{WORDS[(a + t * 3) % len(WORDS)]} {t + 1}"
        flac = (a + t) % 4 == 0
        ext = "flac" if flac else "mp3"
        path = os.path.join(folder, f"{t + 1:02d} {title}.{ext}")
        freq = 220 + (n * 37) % 660
        src = ["-f", "lavfi", "-i", f"sine=frequency={freq}:duration=2:sample_rate={'48000' if flac else '44100'}"]
        meta = ["-metadata", f"title={title}", "-metadata", f"artist={artist}", "-metadata", f"album={album}",
                "-metadata", f"album_artist={artist}", "-metadata", f"track={t + 1}/{per_album}", "-metadata", f"date={year}"]
        if t == per_album - 1 and a % 7 == 3:
            meta = []  # skladba bez tagů → název souboru
        if flac:
            ff(*src, "-ac", "1", "-c:a", "flac", *meta, path)
        elif embedded and meta:
            ff(*src, "-i", cover_src, "-map", "0", "-map", "1", "-ac", "2", "-c:a", "libmp3lame", "-b:a", "48k",
               "-c:v", "mjpeg", "-id3v2_version", "3", "-metadata:s:v", "comment=Cover (front)", *meta, path)
        else:
            ff(*src, "-ac", "2", "-c:a", "libmp3lame", "-b:a", "48k", "-id3v2_version", "3", *meta, path)
    os.remove(cover_src)

# Poškozené tagy: ID3v2 hlavička se smetím před platným MP3.
bad_dir = os.path.join(out, "Poškozené")
os.makedirs(bad_dir, exist_ok=True)
clean = os.path.join(bad_dir, ".clean.mp3")
ff("-f", "lavfi", "-i", "sine=frequency=500:duration=2:sample_rate=44100", "-c:a", "libmp3lame", "-b:a", "48k",
   "-id3v2_version", "0", "-write_id3v1", "0", clean)
body = open(clean, "rb").read()
os.remove(clean)
for i in range(3):
    frame = b"TIT2" + b"\x7f\xff\xff\xff" + b"\x00\x00" + bytes((x * (i + 3)) % 256 for x in range(1024))
    size = len(frame) + 64
    ss = bytes([(size >> 21) & 0x7F, (size >> 14) & 0x7F, (size >> 7) & 0x7F, size & 0x7F])
    open(os.path.join(bad_dir, f"poskozeny {i + 1}.mp3"), "wb").write(b"ID3\x04\x00\x00" + ss + frame + b"\x00" * 64 + body)
    n += 1
open(os.path.join(bad_dir, "neni zvuk.mp3"), "wb").write(b"toto neni mp3\n" * 100)
n += 1
print(f"Hotovo: {out} – {n} souborů")
