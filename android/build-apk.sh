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

NDK_DIR="${ANDROID_NDK_HOME:-${ANDROID_SDK}/ndk/28.2.13676358}"
NDK_BIN="${NDK_DIR}/toolchains/llvm/prebuilt/linux-x86_64/bin"

for tool in "$BT/aapt2" "$BT/d8" "$BT/zipalign" "$BT/apksigner" "$NDK_BIN/aarch64-linux-android24-clang" "$NDK_BIN/llvm-strip"; do
  if [ ! -x "$tool" ]; then
    echo "missing build tool: $tool" >&2
    exit 1
  fi
done

mkdir -p "$ROOT_DIR/assets" "$BUILD_DIR/gen" "$BUILD_DIR/classes" "$BUILD_DIR/dex" "$BUILD_DIR/jni" "$DIST_DIR"
if [ -f "$REPO_DIR/ui/index.html" ]; then
  cp "$REPO_DIR/ui/index.html" "$ROOT_DIR/assets/index.html"
fi

rm -rf "$BUILD_DIR/res.zip" "$BUILD_DIR/gen" "$BUILD_DIR/classes" "$BUILD_DIR/dex" "$BUILD_DIR/jni" "$BUILD_DIR/unaligned.apk" "$BUILD_DIR/aligned.apk"
mkdir -p "$BUILD_DIR/gen" "$BUILD_DIR/classes" "$BUILD_DIR/dex" "$BUILD_DIR/jni"

KORUS_CLI="${KORUS_CLI:-$(command -v korus || echo /opt/cargo/bin/korus)}"
if [ -x "$KORUS_CLI" ] && [ -f "$REPO_DIR/app/kortube_native.kor" ]; then
  echo "[0/7] Compiling Korus app/kortube_native.kor -> C99 AOT runtime..."
  (cd "$REPO_DIR" && "$KORUS_CLI" compile app/kortube_native.kor --emit-c "$BUILD_DIR/kor_native.c")
  rm -f "$REPO_DIR/kortube_native"
else
  echo "missing Korus compiler or app/kortube_native.kor" >&2
  exit 1
fi

echo "[1/7] Compiling native Rust + Korus C99 + JNI libraries (arm64-v8a, armeabi-v7a, x86_64)..."
build_jni_abi() {
  local abi="$1"
  local rust_target="$2"
  local clang_bin="$3"
  local out_dir="$BUILD_DIR/jni/$abi"
  mkdir -p "$out_dir"
  (cd "$REPO_DIR" && AR="$NDK_BIN/llvm-ar" cargo build --release --locked --lib --target "$rust_target")
  "$NDK_BIN/$clang_bin" \
    -shared -fPIC -O2 -Wl,--gc-sections -Dmain=korus_cli_main \
    "$BUILD_DIR/kor_native.c" \
    "$ROOT_DIR/cpp/kortube_jni.c" \
    "$REPO_DIR/target/$rust_target/release/libkortube.a" \
    -llog -ldl -lm \
    -o "$out_dir/libkortube.so"
  "$NDK_BIN/llvm-strip" --strip-unneeded "$out_dir/libkortube.so"
}

build_jni_abi "arm64-v8a" "aarch64-linux-android" "aarch64-linux-android24-clang"
build_jni_abi "armeabi-v7a" "armv7-linux-androideabi" "armv7a-linux-androideabi24-clang"
build_jni_abi "x86_64" "x86_64-linux-android" "x86_64-linux-android24-clang"

echo "[2/7] Compiling Android resources..."
"$BT/aapt2" compile --dir "$ROOT_DIR/res" -o "$BUILD_DIR/res.zip"

echo "[3/7] Linking manifest and assets..."
"$BT/aapt2" link \
  -I "$PLATFORM" \
  --manifest "$ROOT_DIR/AndroidManifest.xml" \
  -A "$ROOT_DIR/assets" \
  --java "$BUILD_DIR/gen" \
  -o "$BUILD_DIR/unaligned.apk" \
  "$BUILD_DIR/res.zip" \
  --auto-add-overlay

echo "[4/7] Compiling Java sources..."
mapfile -t JAVA_FILES < <(find "$BUILD_DIR/gen" "$ROOT_DIR/src" -name '*.java' | sort)
javac -source 11 -target 11 -encoding UTF-8 -classpath "$PLATFORM" -d "$BUILD_DIR/classes" "${JAVA_FILES[@]}"

echo "[5/7] Translating bytecode to DEX..."
mapfile -t CLASS_FILES < <(find "$BUILD_DIR/classes" -name '*.class' | sort)
"$BT/d8" --min-api 24 --lib "$PLATFORM" --output "$BUILD_DIR/dex" "${CLASS_FILES[@]}"

python3 - "$BUILD_DIR/unaligned.apk" "$BUILD_DIR/dex/classes.dex" "$BUILD_DIR/jni" <<'PY'
import os, sys, zipfile
apk_path, dex_path, jni_dir = sys.argv[1], sys.argv[2], sys.argv[3]
with zipfile.ZipFile(apk_path, "a") as zf:
    zf.write(dex_path, "classes.dex", compress_type=zipfile.ZIP_DEFLATED)
    for abi in sorted(os.listdir(jni_dir)):
        so_path = os.path.join(jni_dir, abi, "libkortube.so")
        if os.path.isfile(so_path):
            zf.write(so_path, f"lib/{abi}/libkortube.so", compress_type=zipfile.ZIP_STORED)
PY

echo "[6/7] Zipaligning APK (16KB page-aligned .so)..."
"$BT/zipalign" -P 16 -f 4 "$BUILD_DIR/unaligned.apk" "$BUILD_DIR/aligned.apk"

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

echo "[7/7] Signing and verifying APK..."
"$BT/apksigner" sign \
  --ks "$KEYSTORE" \
  --ks-key-alias kortube \
  --ks-pass pass:kortube \
  --key-pass pass:kortube \
  --out "$OUT_APK" \
  "$BUILD_DIR/aligned.apk"

"$BT/apksigner" verify --verbose --print-certs "$OUT_APK"
ls -lh "$OUT_APK"
