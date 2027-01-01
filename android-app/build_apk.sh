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

echo "==> 5. Packaging classes.dex into APK..."
cp "$BUILD_DIR/unsigned.apk" "$BUILD_DIR/withdex.apk"
(cd "$BUILD_DIR/dex" && python3 -c "
import zipfile
with zipfile.ZipFile('../withdex.apk', 'a', zipfile.ZIP_DEFLATED) as zf:
    zf.write('classes.dex', 'classes.dex')
")

echo "==> 6. Zipaligning APK..."
"$BT/zipalign" -f -p 4 "$BUILD_DIR/withdex.apk" "$BUILD_DIR/aligned.apk"

echo "==> 7. Generating release keystore and signing APK (v1+v2+v3)..."
KEYSTORE="$BUILD_DIR/mympc-remote.jks"
keytool -genkeypair -noprompt \
  -keystore "$KEYSTORE" \
  -storepass mympc2027 \
  -keypass mympc2027 \
  -alias mympc-remote \
  -keyalg RSA -keysize 2048 -validity 10000 \
  -dname "CN=MYM-PC Remote Support, OU=Phone Service, O=MYM-PC, L=Yangon, C=MM"

mkdir -p ../dist ../releases
OUT_APK="../dist/MYM-PC-Remote-Support-v1.0.apk"
"$BT/apksigner" sign \
  --ks "$KEYSTORE" \
  --ks-pass pass:mympc2027 \
  --key-pass pass:mympc2027 \
  --ks-key-alias mympc-remote \
  --out "$OUT_APK" \
  "$BUILD_DIR/aligned.apk"

echo "==> 8. Verifying APK signature and manifest..."
"$BT/apksigner" verify --verbose "$OUT_APK"
"$BT/aapt2" dump badging "$OUT_APK" | head -n 15

cp "$OUT_APK" "../releases/MYM-PC-Remote-Support-v1.0.apk"
ls -lh "$OUT_APK"
