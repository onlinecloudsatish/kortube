#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_DIR="$(dirname "$ROOT_DIR")"
ANDROID_SDK="${ANDROID_HOME:-/opt/android-sdk}"
BT="${ANDROID_SDK}/build-tools/35.0.0"
PLATFORM="${ANDROID_SDK}/platforms/android-35/android.jar"
BUILD_DIR="${ROOT_DIR}/build"
DIST_DIR="${REPO_DIR}/dist"
OUT_APK="${DIST_DIR}/kortube.apk"
KEYSTORE="${BUILD_DIR}/debug.keystore"

for tool in "$BT/aapt2" "$BT/d8" "$BT/zipalign" "$BT/apksigner"; do
  if [ ! -x "$tool" ]; then
    echo "missing build tool: $tool" >&2
    exit 1
  fi
done

mkdir -p "$ROOT_DIR/assets" "$BUILD_DIR/gen" "$BUILD_DIR/classes" "$BUILD_DIR/dex" "$DIST_DIR"
if [ -f "$REPO_DIR/ui/index.html" ]; then
  cp "$REPO_DIR/ui/index.html" "$ROOT_DIR/assets/index.html"
fi

rm -rf "$BUILD_DIR/res.zip" "$BUILD_DIR/gen" "$BUILD_DIR/classes" "$BUILD_DIR/dex" "$BUILD_DIR/unaligned.apk" "$BUILD_DIR/aligned.apk"
mkdir -p "$BUILD_DIR/gen" "$BUILD_DIR/classes" "$BUILD_DIR/dex"

echo "[1/6] Compiling Android resources..."
"$BT/aapt2" compile --dir "$ROOT_DIR/res" -o "$BUILD_DIR/res.zip"

echo "[2/6] Linking manifest and assets..."
"$BT/aapt2" link \
  -I "$PLATFORM" \
  --manifest "$ROOT_DIR/AndroidManifest.xml" \
  -A "$ROOT_DIR/assets" \
  --java "$BUILD_DIR/gen" \
  -o "$BUILD_DIR/unaligned.apk" \
  "$BUILD_DIR/res.zip" \
  --auto-add-overlay

echo "[3/6] Compiling Java sources..."
mapfile -t JAVA_FILES < <(find "$BUILD_DIR/gen" "$ROOT_DIR/src" -name '*.java' | sort)
javac -source 11 -target 11 -encoding UTF-8 -classpath "$PLATFORM" -d "$BUILD_DIR/classes" "${JAVA_FILES[@]}"

echo "[4/6] Translating bytecode to DEX..."
mapfile -t CLASS_FILES < <(find "$BUILD_DIR/classes" -name '*.class' | sort)
"$BT/d8" --min-api 24 --lib "$PLATFORM" --output "$BUILD_DIR/dex" "${CLASS_FILES[@]}"

python3 - "$BUILD_DIR/unaligned.apk" "$BUILD_DIR/dex/classes.dex" <<'PY'
import sys, zipfile
with zipfile.ZipFile(sys.argv[1], "a", compression=zipfile.ZIP_DEFLATED) as zf:
    zf.write(sys.argv[2], "classes.dex")
PY

echo "[5/6] Zipaligning APK..."
"$BT/zipalign" -f 4 "$BUILD_DIR/unaligned.apk" "$BUILD_DIR/aligned.apk"

if [ ! -f "$KEYSTORE" ]; then
  keytool -genkeypair -noprompt \
    -keystore "$KEYSTORE" \
    -alias kortube \
    -keyalg RSA \
    -keysize 2048 \
    -validity 10000 \
    -storepass kortube \
    -keypass kortube \
    -dname "CN=KorTube, OU=Korus, O=Korus, L=Local, S=NA, C=US"
fi

echo "[6/6] Signing and verifying APK..."
"$BT/apksigner" sign \
  --ks "$KEYSTORE" \
  --ks-key-alias kortube \
  --ks-pass pass:kortube \
  --key-pass pass:kortube \
  --out "$OUT_APK" \
  "$BUILD_DIR/aligned.apk"

"$BT/apksigner" verify --verbose --print-certs "$OUT_APK"
ls -lh "$OUT_APK"
