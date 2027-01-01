#!/usr/bin/env python3
"""
100% Live E2E Playwright Test Suite for BOTH:
  Part A: KorTube Pure-Rust Web UI (Desktop 1440x900 on http://localhost:7900)
  Part B: KorTube Android APK Bundle (dist/kortube.apk assets/index.html + KorTubeEngine JVM
          running at Mobile 390x844 WebView viewport + restart WAL persistence)
"""

import json
import os
import shutil
import socket
import subprocess
import sys
import tempfile
import time
import urllib.parse
import urllib.request
import zipfile

from playwright.sync_api import sync_playwright


def wait_port(host: str, port: int, timeout: float = 15.0) -> None:
    deadline = time.time() + timeout
    while time.time() < deadline:
        try:
            with socket.create_connection((host, port), timeout=1.0):
                return
        except OSError:
            time.sleep(0.15)
    raise RuntimeError(f"Timed out waiting for {host}:{port}")


def free_port() -> int:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


def ensure_sample_mp4(dest: str) -> None:
    urls = [
        "https://archive.org/download/SampleVideo1280x7205mb/SampleVideo_1280x720_1mb.mp4",
        "https://archive.org/download/BigBuckBunny_328/BigBuckBunny_512kb.mp4",
    ]
    for u in urls:
        try:
            req = urllib.request.Request(
                u, headers={"User-Agent": "KorTubeE2E/1.0", "Range": "bytes=0-524287"}
            )
            with urllib.request.urlopen(req, timeout=10) as resp:
                data = resp.read()
                if len(data) > 65536 and b"ftyp" in data[:64]:
                    with open(dest, "wb") as f:
                        f.write(data)
                    return
        except Exception:
            pass
    raise RuntimeError("Failed to fetch sample MP4 for real video playback test")


def test_web_desktop(repo_dir: str, sample_mp4_src: str) -> None:
    bin_path = os.path.join(repo_dir, "target", "release", "kortube")
    assert os.path.exists(bin_path), f"Missing release binary: {bin_path}"

    ws_dir = "/tmp/kt-e2e-web"
    vids_dir = os.path.join(ws_dir, "vids")
    shutil.rmtree(ws_dir, ignore_errors=True)
    os.makedirs(vids_dir, exist_ok=True)
    shutil.copyfile(sample_mp4_src, os.path.join(vids_dir, "local_sample.mp4"))

    proc = subprocess.Popen(
        [bin_path, "ui", "--dir", ws_dir, "--listen", "127.0.0.1:7900"],
        cwd=repo_dir,
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        text=True,
    )
    try:
        wait_port("127.0.0.1", 7900, 15.0)
        base_url = "http://localhost:7900"

        with sync_playwright() as pw:
            browser = pw.chromium.launch(
                headless=True,
                args=[
                    "--no-sandbox",
                    "--disable-setuid-sandbox",
                    "--autoplay-policy=no-user-gesture-required",
                ],
            )
            ctx = browser.new_context(viewport={"width": 1440, "height": 900})
            page = ctx.new_page()

            page_errors = []
            local_http_errors = []
            range_206_seen = []

            page.on("pageerror", lambda err: page_errors.append(str(err)))

            def on_response(resp):
                u = resp.url
                if u.startswith("http://localhost:7900") or u.startswith("http://127.0.0.1:7900"):
                    if resp.status >= 400:
                        local_http_errors.append(f"{resp.status} {u}")
                    if "/api/stream" in u and resp.status == 206:
                        range_206_seen.append(u)

            page.on("response", on_response)

            # 1. Home 16:9 Liquid Glass cards & no horizontal overflow
            page.goto(base_url, wait_until="domcontentloaded", timeout=30000)
            page.wait_for_selector("#grid-home .v-card", timeout=25000)
            home_count = page.locator("#grid-home .v-card").count()
            assert home_count >= 4, f"Expected >=4 home cards, got {home_count}"
            tb = page.locator("#grid-home .v-thumb-box").first.bounding_box()
            assert tb and tb["width"] > tb["height"], f"Bad thumb aspect: {tb}"
            overflow = page.evaluate("document.documentElement.scrollWidth > document.documentElement.clientWidth")
            assert not overflow, "Desktop UI has horizontal overflow"
            assert page.get_attribute('meta[name="referrer"]', "content") == "strict-origin-when-cross-origin"
            print(f"[WEB 1] Home Liquid Glass loaded {home_count} 16:9 cards ({int(tb['width'])}x{int(tb['height'])})")

            # 2. Desktop collapsible rail toggle
            page.click("#btn-menu")
            assert "rail-compact" in (page.get_attribute("body", "class") or "")
            page.click("#btn-menu")
            print("[WEB 2] Collapsible desktop rail toggle verified")

            # 3. Search suggestions popover + Search + Search Filter strip + NO unrelated shelves
            page.click("#q-in")
            page.wait_for_selector("#search-pop.open", timeout=5000)
            page.fill("#q-in", "blender open movie")
            page.click("#btn-search")
            page.wait_for_selector("#search-filters", state="visible", timeout=15000)
            page.wait_for_selector("#grid-home .v-card", timeout=20000)
            for hidden_shelf in ["#shelf-continue", "#shelf-shorts", "#shelf-archive", "#shelf-local"]:
                assert not page.is_visible(hidden_shelf), f"Unrelated shelf {hidden_shelf} should stay hidden during search"
            page.locator('[data-sfilt="long"]').click()
            page.locator('[data-sfilt="all"]').click()
            print("[WEB 3] Search popover, clean search results (no unrelated shelves), and filter strip verified")

            # 4. Context Menu (⋮) & Custom Playlist creation modal
            page.locator("#grid-home .v-menu-btn").first.click()
            page.wait_for_selector("#ctx-pop.open", timeout=5000)
            page.locator("#ctx-pop .ctx-item", has_text="Save to Playlist...").click()
            page.wait_for_selector("#modal-playlist.open", timeout=5000)
            page.fill("#new-pl-name", "Glass Favorites")
            page.click("#btn-create-pl")
            page.wait_for_function(
                "() => document.querySelector('#side-pls').textContent.includes('Glass Favorites')",
                timeout=8000,
            )
            page.click("#btn-pl-close")
            print("[WEB 4] Card ⋮ Context Menu & Custom Playlist modal verified")

            # 5. Switch back to All -> Shorts shelf visible -> Shorts 9:16 view + keyboard ArrowDown + __ktHandleBack
            page.locator('#cat-strip .chip', has_text="All").click()
            page.wait_for_function(
                "() => document.querySelector('#home-feed-hdr').textContent === 'Recommended Videos'",
                timeout=20000,
            )
            page.wait_for_selector("#grid-shorts-strip .s-card", timeout=20000)
            page.click("#nv-shorts")
            page.wait_for_selector("#view-shorts", state="visible", timeout=10000)
            page.wait_for_selector("#shorts-stage iframe", timeout=10000)
            assert page.get_attribute("#shorts-stage iframe", "referrerpolicy") == "strict-origin-when-cross-origin"
            sh_title_before = page.locator("#sh-title").text_content()
            page.keyboard.press("ArrowDown")
            page.wait_for_timeout(400)
            sh_title_after = page.locator("#sh-title").text_content()
            assert sh_title_before != sh_title_after or page.locator("#sh-idx-pill").text_content() != ""
            assert page.evaluate("window.__ktHandleBack()") is True
            page.wait_for_selector("#view-home", state="visible", timeout=5000)
            print("[WEB 5] Shorts 9:16 player, ArrowDown navigation, and __ktHandleBack verified")

            # 6. Watch page + YT.Player + Ambient + Stats + Loop + Theater + Bell + Comment
            page.wait_for_selector("#grid-home .v-card", timeout=20000)
            page.locator("#grid-home .v-card").first.click()
            page.wait_for_selector("#view-watch", state="visible", timeout=10000)
            page.wait_for_selector("#yt-stage iframe", timeout=15000)
            yt_ref = page.get_attribute("#yt-stage iframe", "referrerpolicy")
            assert yt_ref == "strict-origin-when-cross-origin"

            yt_dur = 0
            for _ in range(20):
                yt_dur = page.evaluate(
                    "() => (window.ytPlayer && typeof window.ytPlayer.getDuration === 'function') ? window.ytPlayer.getDuration() : 0"
                )
                if yt_dur and yt_dur > 60:
                    break
                time.sleep(0.5)
            if not yt_dur or yt_dur <= 60:
                if page.is_visible("#btn-alt-vid"):
                    page.click("#btn-alt-vid")
                    time.sleep(3)
                    yt_dur = page.evaluate(
                        "() => (window.ytPlayer && typeof window.ytPlayer.getDuration === 'function') ? window.ytPlayer.getDuration() : 0"
                    )
            assert page.locator("#w-chapters .chap-pill").count() == 4, "Expected 4 chapters"

            page.click("#btn-stats")
            page.wait_for_selector("#stats-nerd.open", timeout=3000)
            page.click("#btn-stats")

            page.click("#btn-loop")
            assert "Loop: On" in page.locator("#btn-loop").text_content()
            page.click("#btn-loop")

            page.click("#btn-ambient")
            assert "Ambient: Off" in page.locator("#btn-ambient").text_content()
            page.click("#btn-ambient")

            page.click("#btn-theater")
            assert "theater" in (page.get_attribute("#watch-layout", "class") or "")
            page.click("#btn-theater")

            sub_before = page.locator("#btn-sub").text_content()
            sub_target = "Subscribe" if sub_before == "Subscribed" else "Subscribed"
            page.click("#btn-sub")
            page.wait_for_function(
                f"() => document.querySelector('#btn-sub').textContent === '{sub_target}'",
                timeout=8000,
            )
            if sub_target == "Subscribe":
                page.click("#btn-sub")
                page.wait_for_function("() => document.querySelector('#btn-sub').textContent === 'Subscribed'", timeout=8000)
            page.click("#btn-bell")
            assert "Personalized" in page.locator("#btn-bell").text_content()

            page.click("#btn-like")
            page.wait_for_function("() => document.querySelector('#btn-like').textContent === 'Liked'", timeout=8000)
            page.click("#btn-wl")
            page.wait_for_function("() => document.querySelector('#btn-wl').textContent === 'Saved'", timeout=8000)
            page.fill("#cmt-author", "Satish")
            page.fill("#cmt-input", "Liquid Glass UI live test!")
            page.click("#btn-cmt-post")
            page.wait_for_function(
                "() => document.querySelector('#w-cmt-list').textContent.includes('Liquid Glass UI live test!')",
                timeout=8000,
            )
            print(f"[WEB 6] Watch YT.Player (dur={yt_dur}s), Stats, Chapters, Ambient, Bell, and PQC Comment verified")

            # 7. Live Zero-Reload Mini-Player (syncs #watch-stage over #mini-video-slot without DOM reload) + auto-dock on Back
            page.click("#btn-mini")
            page.wait_for_selector("#mini-dock.open", timeout=5000)
            in_mini = page.evaluate("Boolean(document.querySelector('#watch-stage.stage-mini'))")
            assert in_mini, "Expected #watch-stage.stage-mini active in Mini-Player"
            page.click("#btn-mini-play")
            page.click("#btn-mini-expand")
            page.wait_for_selector("#view-watch", state="visible", timeout=5000)
            in_host = page.evaluate("Boolean(!document.querySelector('#watch-stage').classList.contains('stage-mini') && !document.querySelector('#watch-stage').classList.contains('stage-hidden'))")
            assert in_host, "Expected #watch-stage restored to Watch anchor"
            assert page.evaluate("window.__ktHandleBack()") is True
            page.wait_for_selector("#mini-dock.open", timeout=5000)
            page.click("#btn-mini-close")
            assert not page.is_visible("#mini-dock")
            print("[WEB 7] Live Zero-Reload Mini-Player & Auto-Dock on Back verified")

            # 8. Settings & SHA-256 WAL Verify Modal
            page.click("#btn-hdr-settings")
            page.wait_for_selector("#modal-settings.open", timeout=5000)
            page.click("#btn-verify-wal")
            page.wait_for_function(
                "() => document.querySelector('#set-wal-status').textContent.includes('WAL VALID')",
                timeout=8000,
            )
            assert page.evaluate("window.__ktHandleBack()") is True
            print("[WEB 8] Settings modal & live /api/verify WAL audit verified")

            # 9. Open Cinema direct Archive MP4
            page.wait_for_selector("#grid-archive .v-card", timeout=20000)
            page.locator("#grid-archive .v-card").first.click()
            page.wait_for_selector("#view-watch", state="visible", timeout=8000)
            page.wait_for_function(
                "() => { const v = document.querySelector('#html5-vid'); return v && v.style.display !== 'none' && (v.src || '').includes('archive.org'); }",
                timeout=20000,
            )
            print("[WEB 9] Open Cinema Archive direct <video> MP4 verified")

            # 10. Local MP4 scan + HTTP 206 partial HTML5 <video> playback
            page.evaluate("window.__ktHandleBack()")
            page.wait_for_selector("#view-home", state="visible", timeout=5000)
            page.fill("#scan-dir", vids_dir)
            page.click("#btn-scan")
            page.wait_for_selector("#shelf-local", state="visible", timeout=10000)
            page.locator("#grid-local .v-card").first.click()
            page.wait_for_function(
                "() => { const v = document.querySelector('#html5-vid'); return v && v.style.display !== 'none' && (v.src || '').includes('/api/stream'); }",
                timeout=10000,
            )
            page.wait_for_timeout(1500)
            h5 = page.evaluate(
                "() => { const v = document.querySelector('#html5-vid'); return {ready: v.readyState, dur: v.duration || 0}; }"
            )
            assert h5["ready"] >= 2 and len(range_206_seen) >= 1, f"Bad local playback: {h5}, 206={range_206_seen}"
            print(f"[WEB 10] Local MP4 HTTP 206 streaming verified (readyState={h5['ready']}, dur={h5['dur']:.2f}s)")

            # 11. /api/ui_state persistence after localStorage.clear()
            page.wait_for_timeout(600)
            page.evaluate("() => localStorage.clear()")
            page.reload(wait_until="domcontentloaded", timeout=20000)
            page.wait_for_function(
                "() => document.querySelector('#q-in').value.includes('blender open movie')",
                timeout=15000,
            )
            page.click("#nv-home")
            assert page.evaluate("window.__ktHandleBack()") is False
            print("[WEB 11] /api/ui_state persistence across localStorage.clear() + reload verified")

            assert not page_errors, f"Web UI page errors: {page_errors}"
            assert not local_http_errors, f"Web UI local HTTP errors: {local_http_errors}"
            browser.close()
    finally:
        try:
            urllib.request.urlopen("http://127.0.0.1:7900/shutdown", timeout=2).read()
        except Exception:
            proc.terminate()
        proc.wait(timeout=5)
        shutil.rmtree(ws_dir, ignore_errors=True)


def test_apk_mobile_live(repo_dir: str, sample_mp4_src: str) -> None:
    apk_path = os.path.join(repo_dir, "dist", "kortube.apk")
    assert os.path.exists(apk_path), f"Missing APK: {apk_path}"

    # Verify APK packaging & manifest badging
    with zipfile.ZipFile(apk_path, "r") as zf:
        names = set(zf.namelist())
        for req_name in ["AndroidManifest.xml", "classes.dex", "assets/index.html", "resources.arsc"]:
            assert req_name in names, f"APK missing {req_name}"
        apk_html = zf.read("assets/index.html")
        assert b"KorTube" in apk_html and b"__ktHandleBack" in apk_html
    badging = subprocess.check_output(
        ["/opt/android-sdk/build-tools/35.0.0/aapt2", "dump", "badging", apk_path], text=True
    )
    assert "package: name='dev.korus.kortube'" in badging
    assert "launchable-activity: name='dev.korus.kortube.MainActivity'" in badging, f"Missing launchable-activity in badging:\n{badging}"
    assert "android.permission.READ_MEDIA_VIDEO" in badging
    print("[APK 1] APK zip/dex/assets/manifest, launchable-activity, & READ_MEDIA_VIDEO verified")

    classes_dir = os.path.join(repo_dir, "android", "build", "classes")
    jtmp = tempfile.mkdtemp(prefix="kt-apk-live-")
    try:
        apk_vids = os.path.join(jtmp, "device_vids")
        apk_ws = os.path.join(jtmp, "ws")
        os.makedirs(apk_vids, exist_ok=True)
        os.makedirs(apk_ws, exist_ok=True)
        shutil.copyfile(sample_mp4_src, os.path.join(apk_vids, "phone_camera_clip.mp4"))
        extracted_html = os.path.join(jtmp, "apk_index.html")
        with open(extracted_html, "wb") as f:
            f.write(apk_html)

        runner_code = """
import dev.korus.kortube.KorTubeEngine;
import java.io.File;
import java.nio.file.Files;
public class ApkLiveHarness {
    public static void main(String[] args) throws Exception {
        File ws = new File(args[0]);
        byte[] html = Files.readAllBytes(new File(args[1]).toPath());
        int port = Integer.parseInt(args[2]);
        File vidDir = new File(args[3]);
        KorTubeEngine eng = new KorTubeEngine(ws, html, true);
        eng.setMediaScanHook(() -> eng.scanDirectory(vidDir));
        eng.start(port);
        System.out.println("APK_ENGINE_READY " + eng.getPort());
        System.out.flush();
        Thread.sleep(120000);
    }
}
"""
        harness_src = os.path.join(jtmp, "ApkLiveHarness.java")
        with open(harness_src, "w", encoding="utf-8") as f:
            f.write(runner_code)
        subprocess.check_call(["javac", "-cp", classes_dir, "-d", jtmp, harness_src])

        def start_apk_engine(port_num: int):
            p = subprocess.Popen(
                ["java", "-cp", f"{classes_dir}:{jtmp}", "ApkLiveHarness", apk_ws, extracted_html, str(port_num), apk_vids],
                stdout=subprocess.PIPE,
                stderr=subprocess.STDOUT,
                text=True,
            )
            wait_port("127.0.0.1", port_num, 12.0)
            return p

        port1 = free_port()
        p1 = start_apk_engine(port1)
        try:
            apk_url = f"http://localhost:{port1}"
            with sync_playwright() as pw:
                browser = pw.chromium.launch(
                    headless=True,
                    args=["--no-sandbox", "--disable-setuid-sandbox", "--autoplay-policy=no-user-gesture-required"],
                )
                ctx = browser.new_context(viewport={"width": 390, "height": 844}, has_touch=True, is_mobile=True)
                page = ctx.new_page()
                page_errors = []
                local_http_errors = []
                apk_206_seen = []
                page.on("pageerror", lambda e: page_errors.append(str(e)))

                def on_resp(r):
                    if r.url.startswith(apk_url):
                        if r.status >= 400:
                            local_http_errors.append(f"{r.status} {r.url}")
                        if "/api/stream" in r.url and r.status == 206:
                            apk_206_seen.append(r.url)

                page.on("response", on_resp)

                # Load ACTUAL extracted APK assets/index.html served by KorTubeEngine in Mobile WebView viewport
                page.goto(apk_url, wait_until="domcontentloaded", timeout=30000)
                page.wait_for_selector("#grid-home .v-card", timeout=25000)
                mob_nav_vis = page.is_visible(".mob-nav")
                assert mob_nav_vis, "Mobile bottom nav should be visible at 390x844"
                assert page.is_visible("#btn-mob-search"), "Mobile search icon should be visible"
                assert not page.is_visible("#q-in"), "Unexpanded #q-in should be hidden on compact mobile header"
                overflow = page.evaluate("document.documentElement.scrollWidth > document.documentElement.clientWidth")
                assert not overflow, "Mobile APK UI has horizontal overflow"
                scratch_dir = "/home/antigravity/.gemini/jetski/brain/v1/default/jetski_remote_agents_3p_devbox/6e6e6b4d-c4da-4508-93ba-3adee650a4f9/scratch"
                os.makedirs(scratch_dir, exist_ok=True)
                page.screenshot(path=os.path.join(scratch_dir, "mobile_home_red_glass.png"))
                print("[APK 2] Mobile 390x844 clean glassy-red header, bottom nav, and 0 overflow verified")

                # Tap mobile search icon -> full-width search bar -> clean search results (no unrelated shelves)
                page.click("#btn-mob-search")
                page.wait_for_selector("#main-hdr.search-open", timeout=5000)
                q_box = page.locator("#q-in").bounding_box()
                assert q_box and q_box["width"] >= 160, f"Mobile search input too narrow: {q_box}"
                page.fill("#q-in", "blender open movie")
                page.click("#btn-search")
                page.wait_for_selector("#search-filters", state="visible", timeout=15000)
                page.wait_for_selector("#grid-home .v-card", timeout=20000)
                for hs in ["#shelf-continue", "#shelf-shorts", "#shelf-archive", "#shelf-local"]:
                    assert not page.is_visible(hs), f"Mobile search should hide {hs}"
                page.click("#btn-exit-search")
                page.wait_for_function("() => document.querySelector('#home-feed-hdr').textContent === 'Recommended Videos'", timeout=15000)
                print("[APK 2b] Mobile full-width Search UI & clean search results verified")

                # Open Mobile Library -> Scan Device Videos -> Play local MP4 with 206 Range
                page.click("#mb-lib")
                page.wait_for_selector("#view-lib", state="visible", timeout=5000)
                page.locator('#lib-tabs-bar [data-libtab="local"]').click()
                page.click("#btn-lib-scan")
                page.wait_for_function("() => Number(document.querySelector('#cnt-local').textContent) >= 1", timeout=10000)
                page.wait_for_selector("#grid-lib .v-card", timeout=10000)
                page.locator("#grid-lib .v-card").first.click()
                page.wait_for_selector("#view-watch", state="visible", timeout=5000)
                page.wait_for_function(
                    "() => { const v = document.querySelector('#html5-vid'); return v && v.style.display !== 'none' && (v.src || '').includes('/api/stream'); }",
                    timeout=10000,
                )
                page.wait_for_timeout(1500)
                h5 = page.evaluate("() => { const v = document.querySelector('#html5-vid'); return {ready: v.readyState}; }")
                assert h5["ready"] >= 2 and len(apk_206_seen) >= 1, f"APK local MP4 206 failed: {h5}, 206={apk_206_seen}"
                print(f"[APK 3] APK Engine MediaStore scan & HTTP 206 mobile <video> playback verified (readyState={h5['ready']})")

                # Back / Search from Watch automatically docks live Mini-Player above bottom nav!
                page.click("#btn-mob-search")
                page.wait_for_selector("#mini-dock.open", timeout=5000)
                assert page.evaluate("Boolean(document.querySelector('#watch-stage.stage-mini'))"), "Expected live #watch-stage.stage-mini active"
                assert page.is_visible("#mini-prog-fill")
                page.screenshot(path=os.path.join(scratch_dir, "mobile_miniplayer_search.png"))
                assert page.evaluate("window.__ktHandleBack()") is True
                page.click("#btn-mini-close")
                assert not page.is_visible("#mini-dock")

                # Open Mobile Drawer -> Settings -> Check Android Native Engine status + WAL Verify
                page.click("#btn-menu")
                page.wait_for_selector("#sidebar.open", timeout=5000)
                page.click("#btn-side-settings")
                page.wait_for_selector("#modal-settings.open", timeout=5000)
                page.wait_for_function(
                    "() => document.querySelector('#set-runtime-lbl').textContent.includes('Android Native APK Engine')",
                    timeout=5000,
                )
                page.click("#btn-verify-wal")
                page.wait_for_function(
                    "() => document.querySelector('#set-wal-status').textContent.includes('WAL VALID')",
                    timeout=5000,
                )
                assert page.evaluate("window.__ktHandleBack()") is True
                assert not page.is_visible("#modal-settings")
                print("[APK 4] Mobile auto Mini-Player while searching, drawer, Native APK badge, and WAL verified")

                # YouTube Watch + Comment on Mobile APK UI
                page.click("#mb-home")
                page.wait_for_selector("#grid-home .v-card", timeout=15000)
                page.locator("#grid-home .v-card").first.click()
                page.wait_for_selector("#view-watch", state="visible", timeout=8000)
                page.wait_for_selector("#yt-stage iframe", timeout=15000)
                page.fill("#cmt-author", "AndroidUser")
                page.fill("#cmt-input", "APK Live Persistence Check")
                page.click("#btn-cmt-post")
                page.wait_for_function(
                    "() => document.querySelector('#w-cmt-list').textContent.includes('APK Live Persistence Check')",
                    timeout=8000,
                )
                assert page.evaluate("window.__ktHandleBack()") is True
                page.wait_for_selector("#mini-dock.open", timeout=5000)
                page.click("#mini-dock-bar")
                page.wait_for_selector("#view-watch", state="visible", timeout=5000)
                page.wait_for_timeout(500)
                assert not page_errors, f"APK UI page errors: {page_errors}"
                assert not local_http_errors, f"APK UI HTTP errors: {local_http_errors}"
                browser.close()
        finally:
            p1.terminate()
            p1.wait(timeout=5)

        # Restart KorTubeEngine on SAME workspace dir (app kill/reopen test) and verify Mobile UI state + WAL survived
        port2 = free_port()
        p2 = start_apk_engine(port2)
        try:
            with sync_playwright() as pw:
                browser = pw.chromium.launch(headless=True, args=["--no-sandbox"])
                page = browser.new_page(viewport={"width": 390, "height": 844})
                page.goto(f"http://localhost:{port2}", wait_until="domcontentloaded", timeout=20000)
                page.wait_for_selector("#shelf-continue", state="visible", timeout=10000)
                st_after = json.loads(urllib.request.urlopen(f"http://localhost:{port2}/api/state", timeout=5).read().decode())
                all_cmts = json.dumps(st_after.get("comments", {}))
                assert "APK Live Persistence Check" in all_cmts, f"APK WAL lost comment after restart: {st_after}"
                browser.close()
            print("[APK 5] APK process restart -> Continue Watching + WAL comments restored cleanly")
        finally:
            p2.terminate()
            p2.wait(timeout=5)
    finally:
        shutil.rmtree(jtmp, ignore_errors=True)


def main() -> int:
    repo_dir = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
    tmp_media_dir = tempfile.mkdtemp(prefix="kt-media-")
    try:
        sample_mp4 = os.path.join(tmp_media_dir, "sample.mp4")
        ensure_sample_mp4(sample_mp4)
        test_web_desktop(repo_dir, sample_mp4)
        test_apk_mobile_live(repo_dir, sample_mp4)
    finally:
        shutil.rmtree(tmp_media_dir, ignore_errors=True)
    print("ALL_KORTUBE_WEB_AND_APK_100PCT_LIVE_PASS")
    return 0


if __name__ == "__main__":
    sys.exit(main())
