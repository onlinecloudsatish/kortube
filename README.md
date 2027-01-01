# KorTube

A fast, zero-crate pure-Rust + [Korus](https://github.com/onlinecloudsatish/korus) YouTube-alternative video platform featuring a **2,941-line** responsive Liquid Glass UI (`ui/index.html`), 16:9 video cards, Shorts 9:16 player, Watch page (`YT.Player`, Ambient Aura glow, Live DOM Mini-Player, Theater mode, PiP, `0.25x`–`2.0x` speed, Chapters, Stats for Nerds, Loop/Shuffle/Queue, Bell notifications), Search suggestions & filters, Custom Playlists modal, Open Cinema direct Archive MP4 streaming, local MP4/WebM/MKV/MOV byte-range (`206`) playback, FIPS 204 `ML-DSA-65` signed comments & provenance receipts, crash-safe SHA-256 `fsync` WAL ledger (`kortube.wal`), stdio MCP server, Windows `.exe`, and a **61 KB** Android APK.

## Key Metrics (Verified)

| Artifact | Size / Result |
| :--- | :--- |
| Linux binary (`target/release/kortube`) | **637 KB** (`652,312 B`, zero external crates) |
| Windows binary (`target/x86_64-pc-windows-gnu/release/kortube.exe`) | **607 KB** (`622,080 B`) |
| Android APK (`dist/kortube.apk`) | **61 KB** (`62,059 B`, `minSdk 24`, `targetSdk 35`, v2/v3 signed) |
| Korus native bundle (`dist/kortube-korus`) | **4.1 MB** (`korus compile app/kortube.kor`) |
| Test & Audit Suite | Cargo unit + E2E, Playwright 16-check live Web Desktop (`1440x900`) + APK Mobile (`390x844`) E2E, Java JVM self-test, `korus check`/`test`/`eval` (`100%`), `korus mcp-audit --strict` (`0` findings) |

---

## Simple Installation & Build

### Prerequisites
- Rust toolchain (`cargo`, `rustc`)
- Korus CLI (`korus`) for `.kor` verification/compilation
- Optional (Windows `.exe`): `x86_64-pc-windows-gnu` target (`mingw-w64`)
- Optional (Android APK): Android SDK 35 (`aapt2`, `d8`, `zipalign`, `apksigner`) + JDK 11+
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

Includes `KorTubeEngine.java` (loopback HTTP server on `http://localhost:17900/` with `Referrer-Policy: strict-origin-when-cross-origin`, SHA-256 WAL, `/api/yt/feed`, `/api/archive/*`, HTTP `206` byte-range streaming for both file paths and Android Scoped Storage `content://` URIs) and `MainActivity.java` (`READ_MEDIA_VIDEO` / `MediaStore.Video.Media` scanner, fullscreen landscape video, `OnBackInvokedCallback`, `onRenderProcessGone` recovery).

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
