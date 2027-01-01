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
