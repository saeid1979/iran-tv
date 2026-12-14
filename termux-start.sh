#!/data/data/com.termux/files/usr/bin/bash
# JavidTv — Android (Termux) installer/launcher. Free. Run:  bash termux-start.sh
set -e
echo "=== JavidTv ==="
pkg update -y
pkg install -y python ffmpeg curl
mkdir -p ~/javidtv && cd ~/javidtv
BASE=https://raw.githubusercontent.com/saeid1979/iran-tv/main
for f in proxy.py index.html manifest.webmanifest sw.js icon-192.png icon-512.png icon.svg; do
  curl -fsSL -o "$f" "$BASE/$f"
done
termux-wake-lock 2>/dev/null || true
echo
echo "Open Chrome and go to:  http://localhost:8787/"
echo "(Keep Termux running. Next time just run:  cd ~/javidtv && python proxy.py)"
(sleep 2; termux-open-url http://localhost:8787/ 2>/dev/null || true) &
python proxy.py
