use std::fs::{self, File};
use std::io::{Read, Write};
use std::net::TcpStream;
use std::path::PathBuf;
use std::process::{Command, Stdio};
use std::sync::{Arc, Mutex};
use std::time::{Duration, SystemTime, UNIX_EPOCH};

fn tmp_dir(tag: &str) -> PathBuf {
    let n = SystemTime::now().duration_since(UNIX_EPOCH).unwrap().as_nanos();
    let d = std::env::temp_dir().join(format!("kortube_{tag}_{n}"));
    fs::create_dir_all(&d).unwrap();
    d
}

fn http_req(addr: &str, req: &str) -> String {
    let mut s = TcpStream::connect(addr).unwrap();
    s.set_read_timeout(Some(Duration::from_secs(5))).unwrap();
    s.write_all(req.as_bytes()).unwrap();
    let mut out = Vec::new();
    let _ = s.read_to_end(&mut out);
    String::from_utf8_lossy(&out).to_string()
}

#[test]
fn e2e_kortube_video_range_wal_subscriptions_comments_and_mcp() {
    let ws = tmp_dir("ws");
    let media = tmp_dir("media");
    let mp4_path = media.join("Rust_4K_Demo.mp4");
    // Write dummy ftyp+mdat header bytes for range streaming test
    let mut payload = b"\x00\x00\x00\x18ftypmp42\x00\x00\x00\x00mp42isom\x00\x00\x00\x08mdat".to_vec();
    payload.resize(2048, 0x5Au8);
    File::create(&mp4_path).unwrap().write_all(&payload).unwrap();

    let bin = env!("CARGO_BIN_EXE_kortube");
    let sc = Command::new(bin)
        .args(["scan", media.to_str().unwrap(), "--dir", ws.to_str().unwrap()])
        .output()
        .unwrap();
    assert!(sc.status.success(), "scan failed: {}", String::from_utf8_lossy(&sc.stderr));

    let sub = Command::new(bin)
        .args(["subscribe", "KorTech", "1", "--dir", ws.to_str().unwrap()])
        .output()
        .unwrap();
    assert!(sub.status.success());

    let cmt = Command::new(bin)
        .args(["comment", "loc-1", "Crisp 4K playback!", "--author", "Satish", "--dir", ws.to_str().unwrap()])
        .output()
        .unwrap();
    let cmt_out = String::from_utf8_lossy(&cmt.stdout);
    assert!(cmt.status.success() && cmt_out.contains("mldsa65:"), "comment failed: {cmt_out}");

    let ver = Command::new(bin)
        .args(["verify-ledger", "--dir", ws.to_str().unwrap()])
        .output()
        .unwrap();
    assert!(ver.status.success());
    assert!(String::from_utf8_lossy(&ver.stdout).contains("WAL VALID"));

    // Start live UI HTTP server and verify routes + 206 byte range + Referrer-Policy
    let mut child = Command::new(bin)
        .args(["ui", "--dir", ws.to_str().unwrap(), "--listen", "127.0.0.1:0"])
        .stdout(Stdio::piped())
        .spawn()
        .unwrap();

    let addr_slot = Arc::new(Mutex::new(String::new()));
    let out_reader = std::io::BufReader::new(child.stdout.take().unwrap());
    let slot_c = Arc::clone(&addr_slot);
    std::thread::spawn(move || {
        use std::io::BufRead;
        for line in out_reader.lines().map_while(Result::ok) {
            if let Some(a) = line.strip_prefix("KORTUBE_UI_LISTENING ") {
                *slot_c.lock().unwrap() = a.trim().to_string();
                break;
            }
        }
    });

    let mut addr = String::new();
    for _ in 0..80 {
        let g = addr_slot.lock().unwrap().clone();
        if !g.is_empty() {
            addr = g;
            break;
        }
        std::thread::sleep(Duration::from_millis(25));
    }
    assert!(!addr.is_empty(), "server failed to bind");

    let root = http_req(&addr, "GET / HTTP/1.1\r\nHost: localhost\r\n\r\n");
    assert!(root.contains("200 OK") && root.contains("KorTube"), "root bad");
    assert!(root.contains("Referrer-Policy: strict-origin-when-cross-origin"));

    let st = http_req(&addr, "GET /api/state HTTP/1.1\r\nHost: localhost\r\n\r\n");
    assert!(st.contains("Rust 4K Demo") && st.contains("KorTech") && st.contains("Crisp 4K playback!"));

    let rng = http_req(&addr, "GET /api/stream?id=loc-1 HTTP/1.1\r\nHost: localhost\r\nRange: bytes=0-63\r\n\r\n");
    assert!(rng.contains("206 Partial Content") && rng.contains("Content-Range: bytes 0-63/2048"), "range bad: {rng}");

    let post_like = "id=loc-1&val=1";
    let lk = http_req(
        &addr,
        &format!("POST /api/like HTTP/1.1\r\nHost: localhost\r\nContent-Length: {}\r\n\r\n{post_like}", post_like.len()),
    );
    assert!(lk.contains("200 OK"));

    let _ = http_req(&addr, "GET /shutdown HTTP/1.1\r\nHost: localhost\r\n\r\n");
    let _ = child.wait();

    // MCP JSON-RPC stdio verification
    let mut mcp = Command::new(bin)
        .args(["mcp", "--dir", ws.to_str().unwrap()])
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .spawn()
        .unwrap();
    {
        let mut sin = mcp.stdin.take().unwrap();
        writeln!(sin, "{{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\"}}").unwrap();
        writeln!(sin, "{{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/call\",\"params\":{{\"name\":\"kortube_verify_ledger\"}}}}").unwrap();
    }
    let mcp_out = mcp.wait_with_output().unwrap();
    let mcp_s = String::from_utf8_lossy(&mcp_out.stdout);
    assert!(mcp_s.contains("WAL VALID"), "mcp bad: {mcp_s}");

    let _ = fs::remove_dir_all(&ws);
    let _ = fs::remove_dir_all(&media);
}

fn spawn_kortube_ui(bin: &str, ws: &PathBuf) -> (std::process::Child, String) {
    let mut child = Command::new(bin)
        .args(["ui", "--dir", ws.to_str().unwrap(), "--listen", "127.0.0.1:0"])
        .stdout(Stdio::piped())
        .spawn()
        .unwrap();
    let slot = Arc::new(Mutex::new(String::new()));
    let reader = std::io::BufReader::new(child.stdout.take().unwrap());
    let slot_c = Arc::clone(&slot);
    std::thread::spawn(move || {
        use std::io::BufRead;
        for line in reader.lines().map_while(Result::ok) {
            if let Some(a) = line.strip_prefix("KORTUBE_UI_LISTENING ") {
                *slot_c.lock().unwrap() = a.trim().to_string();
                break;
            }
        }
    });
    let mut addr = String::new();
    for _ in 0..80 {
        let g = slot.lock().unwrap().clone();
        if !g.is_empty() {
            addr = g;
            break;
        }
        std::thread::sleep(Duration::from_millis(25));
    }
    assert!(!addr.is_empty(), "server failed to bind");
    (child, addr)
}

fn extract_json_str(raw: &str, key: &str) -> String {
    let pat = format!("\"{key}\":\"");
    if let Some(p) = raw.find(&pat) {
        let rest = &raw[p + pat.len()..];
        if let Some(e) = rest.find('"') {
            return rest[..e].to_string();
        }
    }
    String::new()
}

#[test]
fn e2e_kortube_auth_db_isolation_and_telugu_recommendations() {
    let ws = tmp_dir("auth_ws");
    let bin = env!("CARGO_BIN_EXE_kortube");
    let (mut c1, addr1) = spawn_kortube_ui(bin, &ws);

    let reg_a = "username=satish&password=secret12&display_name=Satish+K";
    let r_a = http_req(
        &addr1,
        &format!(
            "POST /api/auth/register HTTP/1.1\r\nHost: localhost\r\nContent-Length: {}\r\n\r\n{reg_a}",
            reg_a.len()
        ),
    );
    assert!(r_a.contains("\"ok\":true"), "register A failed: {r_a}");
    let tok_a = extract_json_str(&r_a, "token");
    assert!(!tok_a.is_empty());

    let reg_b = "username=kiran&password=secret12&display_name=Kiran";
    let r_b = http_req(
        &addr1,
        &format!(
            "POST /api/auth/register HTTP/1.1\r\nHost: localhost\r\nContent-Length: {}\r\n\r\n{reg_b}",
            reg_b.len()
        ),
    );
    let tok_b = extract_json_str(&r_b, "token");
    assert!(!tok_b.is_empty());

    // Fresh profile before watching has personalized:false
    let rec_fresh = http_req(
        &addr1,
        &format!("GET /api/recommendations?mode=home HTTP/1.1\r\nHost: localhost\r\nX-KorTube-Token: {tok_a}\r\n\r\n"),
    );
    assert!(rec_fresh.contains("\"personalized\":false"), "expected unpersonalized fresh user: {rec_fresh}");

    // User A watches Telugu Stand Up Comedy + likes + Watch Later
    let w1 = "id=telCom99&title=Best+Telugu+Stand+Up+Comedy+Live+Show&channel=Hyderabad+Comedy+Club&dur=14:20&kind=yt&progress_sec=65";
    let rw = http_req(
        &addr1,
        &format!(
            "POST /api/watch HTTP/1.1\r\nHost: localhost\r\nX-KorTube-Token: {tok_a}\r\nContent-Length: {}\r\n\r\n{w1}",
            w1.len()
        ),
    );
    assert!(rw.contains("200 OK"));
    let pl = "name=Watch+Later&id=telCom99&action=add";
    let _ = http_req(
        &addr1,
        &format!(
            "POST /api/playlist HTTP/1.1\r\nHost: localhost\r\nX-KorTube-Token: {tok_a}\r\nContent-Length: {}\r\n\r\n{pl}",
            pl.len()
        ),
    );

    let me_a = http_req(
        &addr1,
        &format!("GET /api/auth/me HTTP/1.1\r\nHost: localhost\r\nX-KorTube-Token: {tok_a}\r\n\r\n"),
    );
    assert!(me_a.contains("\"lang\":\"telugu\"") && me_a.contains("\"genre\":\"stand up comedy\""), "bad taste A: {me_a}");

    let sug_a = http_req(
        &addr1,
        &format!("GET /api/suggestions?q=comedy HTTP/1.1\r\nHost: localhost\r\nX-KorTube-Token: {tok_a}\r\n\r\n"),
    );
    assert!(sug_a.to_ascii_lowercase().contains("telugu comedy"), "suggestions missing telugu context: {sug_a}");

    // User B stays completely isolated from User A
    let st_b = http_req(
        &addr1,
        &format!("GET /api/state HTTP/1.1\r\nHost: localhost\r\nX-KorTube-Token: {tok_b}\r\n\r\n"),
    );
    assert!(!st_b.contains("telCom99") && !st_b.contains("Hyderabad Comedy"), "DB leaked A->B: {st_b}");

    let _ = http_req(&addr1, "GET /shutdown HTTP/1.1\r\nHost: localhost\r\n\r\n");
    let _ = c1.wait();

    // Restart server and verify User A login + persistent WAL DB across reboot
    let (mut c2, addr2) = spawn_kortube_ui(bin, &ws);
    let login_a = "username=satish&password=secret12";
    let r_log = http_req(
        &addr2,
        &format!(
            "POST /api/auth/login HTTP/1.1\r\nHost: localhost\r\nContent-Length: {}\r\n\r\n{login_a}",
            login_a.len()
        ),
    );
    assert!(r_log.contains("\"ok\":true"), "relogin failed: {r_log}");
    let tok_a2 = extract_json_str(&r_log, "token");
    let st_a2 = http_req(
        &addr2,
        &format!("GET /api/state HTTP/1.1\r\nHost: localhost\r\nX-KorTube-Token: {tok_a2}\r\n\r\n"),
    );
    assert!(st_a2.contains("telCom99") && st_a2.contains("\"top_lang\":\"telugu\""), "lost A DB on restart: {st_a2}");

    let _ = http_req(&addr2, "GET /shutdown HTTP/1.1\r\nHost: localhost\r\n\r\n");
    let _ = c2.wait();
    let _ = fs::remove_dir_all(&ws);
}

#[test]
fn e2e_kortube_v030_music_lyrics_and_download_guard() {
    let ws = tmp_dir("v030_ws");
    let bin = env!("CARGO_BIN_EXE_kortube");
    let (mut child, addr) = spawn_kortube_ui(bin, &ws);

    let nat = http_req(&addr, "GET /api/native/status HTTP/1.1\r\nHost: localhost\r\n\r\n");
    assert!(nat.contains("\"native\":true"), "bad native status: {nat}");

    let lyr = http_req(&addr, "GET /api/lyrics?title= HTTP/1.1\r\nHost: localhost\r\n\r\n");
    assert!(lyr.contains("\"lines\":[]"), "empty lyrics query failed: {lyr}");

    let mus = http_req(&addr, "GET /api/music/home HTTP/1.1\r\nHost: localhost\r\n\r\n");
    assert!(
        mus.contains("\"quick_picks\"") && mus.contains("\"audio_tracks\"") && mus.contains("\"albums_live\""),
        "music home schema invalid: {mus}"
    );

    let bad_dl = "url=http://127.0.0.1:9999/bad.mp4&title=Bad&media_type=video";
    let dl_resp = http_req(
        &addr,
        &format!(
            "POST /api/download HTTP/1.1\r\nHost: localhost\r\nContent-Length: {}\r\n\r\n{bad_dl}",
            bad_dl.len()
        ),
    );
    assert!(
        dl_resp.contains("400 Bad Request") && dl_resp.contains("unsafe media URL"),
        "expected SSRF guard to block loopback URL: {dl_resp}"
    );

    let _ = http_req(&addr, "GET /shutdown HTTP/1.1\r\nHost: localhost\r\n\r\n");
    let _ = child.wait();
    let _ = fs::remove_dir_all(&ws);
}

#[test]
fn e2e_kortube_innertube_infinite_feed_and_refresh() {
    let ws = tmp_dir("inf_ws");
    let bin = env!("CARGO_BIN_EXE_kortube");
    let (mut child, addr) = spawn_kortube_ui(bin, &ws);

    let r0 = http_req(&addr, "GET /api/yt/feed?q=__fresh_home__&refresh=0 HTTP/1.1\r\nHost: localhost\r\n\r\n");
    assert!(r0.contains("\"items\":[{\"id\":"), "expected initial InnerTube items: {r0}");
    let tok0 = extract_json_str(&r0, "next_token");
    assert!(!tok0.is_empty(), "expected non-empty next_token in /api/yt/feed");

    let tok0_enc: String = tok0
        .bytes()
        .map(|b| {
            if b.is_ascii_alphanumeric() || b == b'-' || b == b'_' || b == b'.' || b == b'~' {
                (b as char).to_string()
            } else {
                format!("%{b:02X}")
            }
        })
        .collect();

    let r_next_page = http_req(
        &addr,
        &format!("GET /api/yt/feed?continuation={tok0_enc} HTTP/1.1\r\nHost: localhost\r\n\r\n"),
    );
    assert!(r_next_page.contains("\"items\":[{\"id\":"), "expected continuation page items: {r_next_page}");

    let r_ref1 = http_req(&addr, "GET /api/yt/feed?q=__fresh_home__&refresh=1 HTTP/1.1\r\nHost: localhost\r\n\r\n");
    let q0 = extract_json_str(&r0, "query");
    let q1 = extract_json_str(&r_ref1, "query");
    assert!(!q1.is_empty() && q0 != q1, "expected refresh=1 to rotate seed: q0={q0}, q1={q1}");

    let r_upnext = http_req(&addr, "GET /api/yt/next?v=wmJhiKjMrEw HTTP/1.1\r\nHost: localhost\r\n\r\n");
    assert!(r_upnext.contains("\"items\":[{\"id\":"), "expected /api/yt/next items: {r_upnext}");

    let _ = http_req(&addr, "GET /shutdown HTTP/1.1\r\nHost: localhost\r\n\r\n");
    let _ = child.wait();
    let _ = fs::remove_dir_all(&ws);
}

#[test]
fn e2e_kortube_v040_google_sapisidhash_and_fresh_auto() {
    let cookie = "SID=a; __Secure-3PAPISID=other; SAPISID=abc/def; HSID=b";
    let sap = kortube::server::extract_sapisid(cookie).expect("expected SAPISID extraction");
    assert_eq!(sap, "abc/def", "SAPISID must take priority over __Secure-3PAPISID");
    let proof = kortube::server::build_sapisidhash_header_at(&sap, 1_700_000_000, "https://music.youtube.com");
    assert_eq!(
        proof,
        "SAPISIDHASH 1700000000_523b01f033dd8ed738175261f406736fe239c73d"
    );
    assert!(kortube::server::extract_sapisid("SID=a; HSID=b").is_none());

    let ws = tmp_dir("v040_ws");
    let bin = env!("CARGO_BIN_EXE_kortube");
    let (mut child, addr) = spawn_kortube_ui(bin, &ws);

    let st0 = http_req(&addr, "GET /api/yt/google_status HTTP/1.1\r\nHost: localhost\r\n\r\n");
    assert!(st0.contains("\"connected\":false"), "expected initially disconnected: {st0}");

    let bad_body = "{\"cookie\":\"SID=only; HSID=abc\"}";
    let bad_resp = http_req(
        &addr,
        &format!(
            "POST /api/yt/google_auth HTTP/1.1\r\nHost: localhost\r\nContent-Type: application/json\r\nContent-Length: {}\r\n\r\n{bad_body}",
            bad_body.len()
        ),
    );
    assert!(bad_resp.contains("400 Bad Request"), "expected 400 without SAPISID: {bad_resp}");

    let good_body = "{\"cookie\":\"SID=test_sid; SAPISID=test_sap123; HSID=h1\",\"name\":\"Tester Google\"}";
    let good_resp = http_req(
        &addr,
        &format!(
            "POST /api/yt/google_auth HTTP/1.1\r\nHost: localhost\r\nContent-Type: application/json\r\nContent-Length: {}\r\n\r\n{good_body}",
            good_body.len()
        ),
    );
    assert!(
        good_resp.contains("200 OK") && good_resp.contains("\"connected\":true"),
        "expected Google auth save to succeed: {good_resp}"
    );

    let st1 = http_req(&addr, "GET /api/yt/google_status HTTP/1.1\r\nHost: localhost\r\n\r\n");
    assert!(
        st1.contains("\"connected\":true") && st1.contains("\"has_sapisid\":true"),
        "expected connected status after save: {st1}"
    );

    let del_resp = http_req(&addr, "DELETE /api/yt/google_auth HTTP/1.1\r\nHost: localhost\r\n\r\n");
    assert!(del_resp.contains("\"connected\":false"), "expected clean disconnect: {del_resp}");

    let st2 = http_req(&addr, "GET /api/yt/google_status HTTP/1.1\r\nHost: localhost\r\n\r\n");
    assert!(st2.contains("\"connected\":false"), "expected disconnected status after delete: {st2}");

    let auto_feed = http_req(&addr, "GET /api/yt/feed?q=__fresh_home__&refresh=auto HTTP/1.1\r\nHost: localhost\r\n\r\n");
    assert!(auto_feed.contains("\"items\":[{\"id\":"), "expected live items on refresh=auto: {auto_feed}");

    let _ = http_req(&addr, "GET /shutdown HTTP/1.1\r\nHost: localhost\r\n\r\n");
    let _ = child.wait();
    let _ = fs::remove_dir_all(&ws);
}

#[test]
fn e2e_kortube_v050_direct_stream_parser() {
    let ok_json = r#"{"playabilityStatus":{"status":"OK"},"videoDetails":{"videoId":"test123","lengthSeconds":"213"},"streamingData":{"hlsManifestUrl":"https://manifest.googlevideo.com/api/manifest/hls_variant/test.m3u8","formats":[{"itag":18,"mimeType":"video/mp4; codecs=\"avc1.42001E, mp4a.40.2\"","url":"https://rr1---sn.googlevideo.com/videoplayback?itag=18","qualityLabel":"360p","approxDurationMs":"213000"},{"itag":22,"mimeType":"video/mp4; codecs=\"avc1.64001F, mp4a.40.2\"","url":"https://rr1---sn.googlevideo.com/videoplayback?itag=22","qualityLabel":"720p","approxDurationMs":"213000"}]}}"#;
    let parsed = kortube::server::parse_yt_player_streams(ok_json, "QuestUA/1.0", "ANDROID_VR")
        .expect("expected valid muxed MP4 parse");
    assert!(parsed.url.contains("itag=22"), "expected highest muxed MP4 720p itag=22, got {}", parsed.url);
    assert_eq!(parsed.quality, "720p");
    assert_eq!(parsed.duration_ms, "213000");
    assert_eq!(parsed.source, "ANDROID_VR");

    let ws = tmp_dir("v050_ws");
    let bin = env!("CARGO_BIN_EXE_kortube");
    let (mut child, addr) = spawn_kortube_ui(bin, &ws);

    let missing_v = http_req(&addr, "GET /api/yt/stream HTTP/1.1\r\nHost: localhost\r\n\r\n");
    assert!(missing_v.contains("400 Bad Request"), "expected 400 when v= missing: {missing_v}");

    let stream_res = http_req(&addr, "GET /api/yt/stream?v=dQw4w9WgXcQ HTTP/1.1\r\nHost: localhost\r\n\r\n");
    assert!(
        stream_res.contains("200 OK") && (stream_res.contains("\"ok\":false") || stream_res.contains("\"ok\":true")),
        "expected clean JSON envelope from /api/yt/stream: {stream_res}"
    );

    let multi_auth = kortube::server::build_sapisidhash_header_multi(
        "SAPISID=sap0; __Secure-1PAPISID=sap1p; __Secure-3PAPISID=sap3p; SID=s1",
    )
    .expect("expected multi SAPISIDHASH header");
    assert!(
        multi_auth.contains("SAPISIDHASH ")
            && multi_auth.contains("SAPISID1PHASH ")
            && multi_auth.contains("SAPISID3PHASH "),
        "expected all 3 SAPISID hashes in header: {multi_auth}"
    );

    let sub_reg = "username=subuser&password=secret12&display_name=SubUser";
    let sr = http_req(
        &addr,
        &format!(
            "POST /api/auth/register HTTP/1.1\r\nHost: localhost\r\nContent-Length: {}\r\n\r\n{sub_reg}",
            sub_reg.len()
        ),
    );
    let tok_sub = extract_json_str(&sr, "token");
    assert!(!tok_sub.is_empty());
    let sub_post = "channel=Veritasium&on=1";
    let _ = http_req(
        &addr,
        &format!(
            "POST /api/subscribe HTTP/1.1\r\nHost: localhost\r\nX-KorTube-Token: {tok_sub}\r\nContent-Length: {}\r\n\r\n{sub_post}",
            sub_post.len()
        ),
    );
    let me_sub = http_req(
        &addr,
        &format!("GET /api/auth/me HTTP/1.1\r\nHost: localhost\r\nX-KorTube-Token: {tok_sub}\r\n\r\n"),
    );
    assert!(
        me_sub.contains("\"has_history\":true"),
        "subscribed user should unlock personalized Home without stale gate: {me_sub}"
    );
    let rec_sub = http_req(
        &addr,
        &format!("GET /api/recommendations?mode=home&refresh=1 HTTP/1.1\r\nHost: localhost\r\nX-KorTube-Token: {tok_sub}\r\n\r\n"),
    );
    assert!(
        rec_sub.contains("\"personalized\":true") && rec_sub.contains("\"items\":[{\"id\":"),
        "subscribed user should get subscription-seeded Home videos: {rec_sub}"
    );

    let hub_feed = http_req(&addr, "GET /api/yt/feed?q=__fresh_home__&refresh=4 HTTP/1.1\r\nHost: localhost\r\n\r\n");
    assert!(
        hub_feed.contains("\"items\":[{\"id\":"),
        "expected fresh live hub YouTube items: {hub_feed}"
    );

    let _ = http_req(&addr, "GET /shutdown HTTP/1.1\r\nHost: localhost\r\n\r\n");
    let _ = child.wait();
    let _ = fs::remove_dir_all(&ws);
}
