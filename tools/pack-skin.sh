#!/usr/bin/env sh
# Zabalí složku skinu do instalovatelného ZIPu: tools/pack-skin.sh <slozka> [vystup.zip]
# Soubory jsou v kořeni ZIPu (skin.json, style.css, ...).
set -e
src="$1"; out="${2:-$(basename "$1").zip}"
[ -f "$src/skin.json" ] && [ -f "$src/style.css" ] || { echo "Ve složce chybí skin.json nebo style.css" >&2; exit 1; }
out_abs="$(cd "$(dirname "$out")" && pwd)/$(basename "$out")"
rm -f "$out_abs"
if command -v zip >/dev/null 2>&1; then (cd "$src" && zip -qr "$out_abs" .)
else python -c "import sys,zipfile,os;z=zipfile.ZipFile(sys.argv[2],'w',zipfile.ZIP_DEFLATED);[z.write(os.path.join(r,f),os.path.relpath(os.path.join(r,f),sys.argv[1])) for r,_,fs in os.walk(sys.argv[1]) for f in fs]" "$src" "$out_abs"; fi
echo "Vytvořeno: $out_abs"
