#!/usr/bin/env bash
set -euo pipefail

cd "$(dirname "$0")"

SDK="/opt/android-sdk"
BT="$SDK/build-tools/35.0.0"
PLATFORM="$SDK/platforms/android-34/android.jar"

BUILD_DIR="build"
rm -rf "$BUILD_DIR"
mkdir -p "$BUILD_DIR/compiled" "$BUILD_DIR/gen" "$BUILD_DIR/classes" "$BUILD_DIR/dex"

echo "==> 1. Compiling Android resources with aapt2..."
"$BT/aapt2" compile --dir res -o "$BUILD_DIR/compiled/res.zip"

echo "==> 2. Linking resources & AndroidManifest.xml..."
"$BT/aapt2" link \
  -o "$BUILD_DIR/unsigned.apk" \
  -I "$PLATFORM" \
  --manifest AndroidManifest.xml \
  --java "$BUILD_DIR/gen" \
  "$BUILD_DIR/compiled/res.zip"

echo "==> 3. Compiling Java sources (target Java 8 bytecode)..."
javac -source 8 -target 8 -encoding UTF-8 \
  -classpath "$PLATFORM" \
  -d "$BUILD_DIR/classes" \
  $(find src "$BUILD_DIR/gen" -name "*.java")

echo "==> 4. Converting classes to DEX with d8..."
"$BT/d8" --lib "$PLATFORM" --min-api 24 \
  --output "$BUILD_DIR/dex" \
  $(find "$BUILD_DIR/classes" -name "*.class")

echo "==> 5. Packaging classes.dex into APK with safe 2024 timestamp..."
cp "$BUILD_DIR/unsigned.apk" "$BUILD_DIR/withdex.apk"
(cd "$BUILD_DIR/dex" && python3 -c "
import zipfile
with open('classes.dex', 'rb') as f:
    dex_bytes = f.read()
zi = zipfile.ZipInfo('classes.dex', date_time=(2024, 1, 1, 0, 0, 0))
zi.compress_type = zipfile.ZIP_DEFLATED
with zipfile.ZipFile('../withdex.apk', 'a') as zf:
    zf.writestr(zi, dex_bytes)
")

echo "==> 6. Zipaligning APK..."
"$BT/zipalign" -f -p 4 "$BUILD_DIR/withdex.apk" "$BUILD_DIR/aligned.apk"

echo "==> 7. Ensuring persistent release keystore (valid 2024-2051, SHA256withRSA)..."
KEYSTORE="mympc-remote-release.jks"
if [ ! -f "$KEYSTORE" ]; then
  keytool -genkeypair -noprompt \
    -keystore "$KEYSTORE" \
    -storepass mympc2027 \
    -keypass mympc2027 \
    -alias mympc-remote \
    -keyalg RSA -keysize 2048 \
    -sigalg SHA256withRSA \
    -startdate "2024/01/01 00:00:00" \
    -validity 10000 \
    -dname "CN=MYM-PC Remote Support, OU=Phone Service, O=MYM-PC, L=Yangon, C=MM"
fi

mkdir -p ../dist ../releases
OUT_APK="../dist/MYM-PC-Remote-Support-v2.1.apk"
"$BT/apksigner" sign \
  --ks "$KEYSTORE" \
  --ks-pass pass:mympc2027 \
  --key-pass pass:mympc2027 \
  --ks-key-alias mympc-remote \
  --min-sdk-version 21 \
  --v1-signing-enabled true \
  --v2-signing-enabled true \
  --v3-signing-enabled true \
  --out "$OUT_APK" \
  "$BUILD_DIR/aligned.apk"

echo "==> 8. Verifying APK signature (v1+v2+v3), certificate dates, alignment, and manifest..."
"$BT/apksigner" verify --verbose --min-sdk-version 21 "$OUT_APK"
keytool -printcert -jarfile "$OUT_APK" | grep -E "Valid from|Signature algorithm"
"$BT/zipalign" -c -p 4 "$OUT_APK"
"$BT/aapt2" dump badging "$OUT_APK" | head -n 20

cp "$OUT_APK" "../releases/MYM-PC-Remote-Support-v2.1.apk"
ls -lh "$OUT_APK"
