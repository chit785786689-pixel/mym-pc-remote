#!/usr/bin/env bash
set -euo pipefail

cd "$(dirname "$0")"

mkdir -p ui
cp ../public/index.html ui/index.html

echo "==> Building Windows 64-bit MYM-PC-Remote.exe v2.0 (Controller + Native PC Host)..."
CGO_ENABLED=0 GOOS=windows GOARCH=amd64 go build -ldflags="-s -w" -o ../dist/MYM-PC-Remote.exe .

echo "==> Packaging MYM-PC-Remote-v2.0-Windows.zip..."
STAGE="../dist/win-pkg"
rm -rf "$STAGE"
mkdir -p "$STAGE"
cp ../dist/MYM-PC-Remote.exe "$STAGE/MYM-PC-Remote.exe"
cp ../dist/MYM-PC-Remote-Support-v2.0.apk "$STAGE/MYM-PC-Remote-Support-v2.0.apk"
cp ../README_MY.txt "$STAGE/README_MY.txt"

mkdir -p ../releases
(cd "$STAGE" && python3 -c "
import os, zipfile
out = '../../releases/MYM-PC-Remote-v2.0-Windows.zip'
with zipfile.ZipFile(out, 'w', zipfile.ZIP_DEFLATED) as zf:
    for fn in sorted(os.listdir('.')):
        zf.write(fn, 'MYM-PC-Remote-v2.0/' + fn)
")
cp ../releases/MYM-PC-Remote-v2.0-Windows.zip ../dist/MYM-PC-Remote-v2.0-Windows.zip
rm -rf "$STAGE"
ls -lh ../releases/MYM-PC-Remote-v2.0-Windows.zip ../dist/MYM-PC-Remote.exe
