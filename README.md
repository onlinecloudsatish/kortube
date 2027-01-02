# KorTube (v0.3.0)

A fast, zero-crate pure-Rust + [Korus](https://github.com/onlinecloudsatish/korus) YouTube-alternative video & music platform featuring a **4,531-line** Obsidian + Crimson Liquid Glass UI (`ui/index.html`), **unlimited YouTube-style infinite scroll & InnerTube continuation pagination** (`/youtubei/v1/search` & `/youtubei/v1/next` parsing `videoRenderer`, `compactVideoRenderer`, `lockupViewModel`, and `shortsLockupViewModel` across Home, Search, Music, Shorts, and Up Next) with **multi-era fresh feed seed rotation on Refresh**, **native multi-ABI compiled Rust + JNI `.so` execution inside Android APK** (`arm64-v8a`, `armeabi-v7a`, `x86_64` using Android `HttpURLConnection` TLS bridge + Java fallback `KorTubeEngine`), **Music & Live Jukebox Hub (`#view-music`)** with **Spinning Vinyl Turntable + 18-Bar Crimson Equalizer Visualizer**, **Time-Synced LRC Lyrics (`lrclib.net`)**, **Real Native Android Picture-in-Picture (PiP)** & background audio playback, **Offline Video & Audio Downloads** (`Downloads Video` / `Downloads Audio`), **`Ctrl+K` Command Palette**, **multi-user sign-in with per-user isolated WAL databases** (`users.wal` + `users/<uid>/kortube.wal`), **language & genre personalized recommendations & live YouTube autocomplete suggestions**, **universal responsive support** from **6"–6.7" Android phones** to **24"–75" Smart TVs & Projectors** (`TV Mode` 10-foot layout, `LEANBACK_LAUNCHER`, D-Pad remote focus), browser Back/Forward + scroll restoration, 16:9 cards, Shorts 9:16 player, Watch page (`YT.Player`, Ambient Aura glow, zero-reload Mini-Player, Theater mode, Quality/Captions, `0.25x`–`2.0x` speed, Chapters, Stats for Nerds), Search filters, Custom Playlists, Open Cinema Archive MP4 & local MP4 `206` byte-range streaming, FIPS 204 `ML-DSA-65` signed comments, stdio MCP server, and Windows `.exe`.

## Key Metrics (Verified)

| Artifact | Size / Result |
| :--- | :--- |
| Linux binary (`target/release/kortube`) | **844 KB** (`863,904 B`, zero external crates) |
| Windows binary (`target/x86_64-pc-windows-gnu/release/kortube.exe`) | **813 KB** (`832,000 B`) |
| Android Phone + TV APK (`dist/kortube.apk`) | **5.43 MB** (`5,690,181 B`, `v0.3.0`, `versionCode 3`, `minSdk 24`, `targetSdk 35`, Leanback TV + PiP + Phone, 16KB-aligned native Rust `libkortube.so` for `arm64-v8a` / `armeabi-v7a` / `x86_64`, v2/v3 signed) |
| Korus native bundle (`dist/kortube-korus`) | **4.08 MB** (`4,278,180 B`, `korus compile app/kortube.kor`) |
| Test & Audit Suite | Cargo **1** unit + **4** E2E suites (`cargo test --locked`), Playwright **16 Web checks** (incl. **Unlimited Scroll 19 -> 39 -> 56+ unique cards & Fresh Refresh Rotation**, Music Hub, Vinyl Visualizer, Lyrics, `Ctrl+K` Palette, Offline Video/Audio Downloads `206`, 7 screen classes `360x780`–`3840x2160` + Projector D-Pad + Back/Forward + Telugu DB isolation) + **6 APK live checks**, Java JVM self-test (`KOR_TUBE_JAVA_SELF_TEST_PASS`), `korus check`/`test`/`eval` (`100%`), `korus mcp-audit --strict` (`0` findings) |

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
