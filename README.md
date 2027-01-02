# KorTube (v0.5.0)

A fast, zero-crate pure-Rust + [Korus](https://github.com/onlinecloudsatish/korus) YouTube-alternative video & music platform featuring a **5,267-line** Obsidian + Crimson Liquid Glass UI (`ui/index.html`), **Native Android `TextureView` + `MediaPlayer` Video Layer (`NativePlayerView.java`)** with **Korus AOT C99 Runtime (`app/kortube_native.kor` compiled via `korus compile --emit-c` and linked directly into multi-ABI `libkortube.so`)**, **Direct InnerTube `/api/yt/stream` Extraction** (`ANDROID_VR` / `IOS` / authenticated `MWEB` direct `googlevideo.com` MP4 & HLS URLs with automatic `YT.Player` iframe fallback), **Hardware Two-Finger `ScaleGestureDetector` Pinch-to-Zoom/Fill** (`Zoomed to fill` / `Original`), native Crimson HUD (`SeekBar`, Play/Pause, `Fill`/`Fit`, `Lock`, `Full`, left Brightness edge drag, right Volume edge drag, horizontal Scrub Seek, double-tap `±10s`, `2.0x` hold speed boost, swipe-up Fullscreen, swipe-down Minimize), **Home Pull-to-Refresh & fresh randomized startup feed**, **Real Google / YouTube `SAPISIDHASH` Sign-In & Personal Sync**, **Phone Edge-to-Edge Notch Fullscreen & Keep-Awake (`FLAG_KEEP_SCREEN_ON`)**, **unlimited YouTube-style infinite scroll & InnerTube continuation pagination**, **Music & Live Jukebox Hub (`#view-music`)** with **Spinning Vinyl Turntable + 18-Bar Crimson Equalizer**, **Time-Synced LRC Lyrics (`lrclib.net`)**, **Android PiP & Background Audio**, **Offline Video & Audio Downloads**, **`Ctrl+K` Command Palette**, **per-user isolated WAL databases**, **6"–6.7" Phone to 75" Smart TV & Projector 10-foot UI**, local MP4 `206` streaming, FIPS 204 `ML-DSA-65` signed comments, stdio MCP server, and Windows `.exe`.

## Key Metrics (Verified)

| Artifact | Size / Result |
| :--- | :--- |
| Linux binary (`dist/kortube-linux-x86_64`) | **903 KB** (`924,824 B`, zero external crates) |
| Windows binary (`dist/kortube-windows-x86_64.exe`) | **871 KB** (`891,392 B`) |
| Android Phone + TV APK (`dist/kortube.apk`) | **5.64 MB** (`5,911,365 B`, `v0.5.0`, `versionCode 5`, `minSdk 24`, `targetSdk 35`, Native `TextureView` + `MediaPlayer` + `ScaleGestureDetector` Pinch + Korus AOT C99 `app/kortube_native.kor` + Keep-Screen-On + Notch Short-Edges + Google Login WebView + Leanback TV + PiP, 16KB-aligned `libkortube.so` for `arm64-v8a` / `armeabi-v7a` / `x86_64`, v2/v3 signed) |
| Korus native bundle (`dist/kortube-korus`) | **4.08 MB** (`4,278,949 B`, `korus compile app/kortube.kor --out dist/kortube-korus`) |
| Test & Verification Suite | Cargo **1** unit + **6** E2E suites (`cargo test --locked`), Playwright **17 Web checks** + **6 APK live checks** (`ALL_KORTUBE_WEB_AND_APK_100PCT_LIVE_PASS`), Java JVM self-test (`KOR_TUBE_JAVA_SELF_TEST_PASS`), `korus check`/`test`/`eval`/`compile --emit-c` (`100%`) |

---

## Simple Installation & Build

### Prerequisites
- Rust toolchain (`cargo`, `rustc`) + targets `aarch64-linux-android`, `armv7-linux-androideabi`, `x86_64-linux-android`
- Korus CLI (`korus`) for `.kor` verification/compilation
- Optional (Windows `.exe`): `x86_64-pc-windows-gnu` target (`mingw-w64`)
- Optional (Android APK): Android SDK 35 (`aapt2`, `d8`, `zipalign`, `apksigner`), Android NDK (`28.2.13676358`), + JDK 11+
- Optional (Browser E2E): Python 3 + `playwright` (`chromium`)

### 1. Build & Run Web UI (Linux / macOS)

```bash
git clone https://github.com/onlinecloudsatish/kortube.git
cd kortube
cargo build --release --locked
./target/release/kortube ui --dir .kortube --listen 127.0.0.1:7900
```

Open `http://localhost:7900/` in your browser.

### 2. CLI Commands

```bash
kortube scan <video_dir> [--dir .kortube]          # Scan local MP4/WebM/MKV/MOV files
kortube list [--dir .kortube]                      # List indexed local videos & PQC receipts
kortube subscribe <channel> [0|1] [--dir .kortube] # Subscribe/unsubscribe to a creator
kortube comment <video_id> <text> [--author A]     # Post FIPS 204 ML-DSA-65 signed comment
kortube verify-ledger [--dir .kortube]             # Verify SHA-256 WAL chain integrity
kortube ui [--dir .kortube] [--listen 127.0.0.1:7900]
kortube desktop [--dir .kortube]                   # Launch native desktop window
kortube mcp [--dir .kortube]                       # Run JSON-RPC 2.0 MCP server on stdio
```

### 3. Build Windows `.exe`

```bash
cargo build --release --locked --target x86_64-pc-windows-gnu
```

Outputs `target/x86_64-pc-windows-gnu/release/kortube.exe`.

### 4. Build Android APK (`dist/kortube.apk`)

```bash
./android/build-apk.sh
```

Compiles pure-Rust `libkortube.so` (`arm64-v8a`, `armeabi-v7a`, `x86_64`) via Android NDK (`android/cpp/kortube_jni.c` + `NativeBridge.java`) with an Android `HttpURLConnection` TLS bridge on `http://127.0.0.1:17900/` alongside Java fallback `KorTubeEngine.java` (`Referrer-Policy: strict-origin-when-cross-origin`, SHA-256 WAL, `/api/music/home`, `/api/lyrics`, `/api/download`, `/api/yt/feed`, `/api/archive/*`, HTTP `206` byte-range streaming) and `MainActivity.java` (Picture-in-Picture, background audio playback, `READ_MEDIA_VIDEO` / `MediaStore.Video.Media` scanner, `OnBackInvokedCallback`, `onRenderProcessGone` recovery).

### 5. Korus Verification & Compilation (`app/kortube.kor`)

```bash
korus check app/kortube.kor
korus test app/kortube.kor
korus eval app/kortube.kor
korus compile app/kortube.kor --out dist/kortube-korus
korus mcp-audit . --strict
```

---

## Testing

```bash
# Rust unit + integration tests
cargo test --locked

# Android/Java engine self-test
java -cp android/build/classes dev.korus.kortube.KorTubeEngine --self-test

# Full real-browser Playwright E2E (Home cards, chips, Search, Shorts, YT.Player, Theater, Mini-player, Open Cinema MP4, Local MP4 206 playback, WAL/UI reload persistence, Java engine)
python3 tests/e2e_playwright.py
```
