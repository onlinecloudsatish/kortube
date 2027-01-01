mod library;
mod pqc;
mod security;
mod server;

use crate::library::{json_esc, verify_wal_ledger, TubeState};
use std::io::{self, BufRead, Write};
use std::path::Path;
use std::process::Command;
use std::sync::{Arc, Mutex};

fn flag_val(args: &[String], name: &str) -> Option<String> {
    let mut i = 0;
    while i < args.len() {
        if args[i] == name && i + 1 < args.len() {
            return Some(args[i + 1].clone());
        }
        i += 1;
    }
    None
}

fn ws_dir_from_args(args: &[String]) -> String {
    flag_val(args, "--dir").unwrap_or_else(|| ".kortube".into())
}

fn print_help() {
    println!(
        "KorTube v0.1.0 — YouTube Alternative & 4K/MP4/Embed Video Platform (Korus + pure-Rust std)\n\n\
USAGE:\n  \
  kortube scan <video_dir> [--dir .kortube]      Scan MP4/WebM/MKV/MOV videos\n  \
  kortube list [--dir .kortube]                  List scanned local videos & PQC receipts\n  \
  kortube subscribe <channel> [0|1] [--dir .kortube]\n  \
  kortube comment <video_id> <text> [--author A] [--dir .kortube]\n  \
  kortube verify-ledger [--dir .kortube]         Verify SHA-256 WAL integrity\n  \
  kortube ui [--dir .kortube] [--listen 127.0.0.1:7900]\n  \
  kortube desktop [--dir .kortube]               Launch native YouTube-style desktop window\n  \
  kortube mcp [--dir .kortube]                   JSON-RPC 2.0 MCP server on stdio\n"
    );
}

fn extract_json_str(raw: &str, key: &str) -> Option<String> {
    let pat = format!("\"{key}\"");
    let pos = raw.find(&pat)?;
    let rest = raw[pos + pat.len()..].trim_start().strip_prefix(':')?.trim_start();
    if let Some(after_q) = rest.strip_prefix('"') {
        let mut out = String::new();
        let mut esc = false;
        for c in after_q.chars() {
            if esc {
                out.push(c);
                esc = false;
            } else if c == '\\' {
                esc = true;
            } else if c == '"' {
                return Some(out);
            } else {
                out.push(c);
            }
        }
        None
    } else {
        let end = rest.find([',', '}', ' ']).unwrap_or(rest.len());
        Some(rest[..end].to_string())
    }
}

fn run_mcp(ws_dir: &Path) -> i32 {
    let stdin = io::stdin();
    let mut stdout = io::stdout();
    for line in stdin.lock().lines() {
        let Ok(raw) = line else { break };
        let t = raw.trim();
        if t.is_empty() {
            continue;
        }
        let id = extract_json_str(t, "id").unwrap_or_else(|| "1".into());
        let method = extract_json_str(t, "method").unwrap_or_default();

        let resp = if method == "initialize" {
            format!(
                "{{\"jsonrpc\":\"2.0\",\"id\":{id},\"result\":{{\"protocolVersion\":\"2024-11-05\",\"serverInfo\":{{\"name\":\"kortube\",\"version\":\"0.1.0\"}},\"capabilities\":{{\"tools\":{{}}}}}}}}"
            )
        } else if method == "tools/list" {
            format!(
                "{{\"jsonrpc\":\"2.0\",\"id\":{id},\"result\":{{\"tools\":[{{\"name\":\"kortube_library\",\"description\":\"List local videos and subscriptions\"}},{{\"name\":\"kortube_verify_ledger\",\"description\":\"Verify SHA-256 WAL integrity\"}}]}}}}"
            )
        } else if method == "tools/call" {
            let tool = extract_json_str(t, "name").unwrap_or_default();
            let text_out = match tool.as_str() {
                "kortube_verify_ledger" => match verify_wal_ledger(ws_dir) {
                    Ok((n, h)) => format!("WAL VALID ({n} ops, head={})", &h[..12]),
                    Err(e) => format!("WAL ERROR: {e}"),
                },
                _ => match TubeState::open(ws_dir) {
                    Ok(st) => {
                        let items: Vec<String> = st
                            .videos
                            .values()
                            .map(|v| format!("{} ({})", v.title, v.codec))
                            .collect();
                        format!(
                            "KorTube Library: {} videos, {} subscriptions -> [{}]",
                            st.videos.len(),
                            st.subscriptions.len(),
                            items.join("; ")
                        )
                    }
                    Err(e) => format!("ERR: {e}"),
                },
            };
            format!(
                "{{\"jsonrpc\":\"2.0\",\"id\":{id},\"result\":{{\"content\":[{{\"type\":\"text\",\"text\":\"{}\"}}]}}}}" ,
                json_esc(&text_out)
            )
        } else if method == "notifications/initialized" {
            continue;
        } else {
            format!(
                "{{\"jsonrpc\":\"2.0\",\"id\":{id},\"error\":{{\"code\":-32601,\"message\":\"Method not found\"}}}}"
            )
        };
        let _ = writeln!(stdout, "{resp}");
        let _ = stdout.flush();
    }
    0
}

fn launch_desktop(ws_dir: &Path) -> i32 {
    let slot = Arc::new(Mutex::new(None::<String>));
    let slot_c = Arc::clone(&slot);
    let ws = ws_dir.to_path_buf();
    std::thread::spawn(move || {
        let _ = server::serve_http_ui(&ws, "127.0.0.1:0", Some(slot_c));
    });
    let mut addr = None;
    for _ in 0..80 {
        if let Some(a) = slot.lock().unwrap().clone() {
            addr = Some(a);
            break;
        }
        std::thread::sleep(std::time::Duration::from_millis(25));
    }
    let Some(a) = addr else {
        eprintln!("failed to start KorTube UI server");
        return 1;
    };
    let port = a.split(':').next_back().unwrap_or("7900");
    let url = format!("http://localhost:{port}/");
    println!("KorTube Desktop -> {url}");
    let launched = Command::new("google-chrome").arg(format!("--app={url}")).spawn().is_ok()
        || Command::new("chromium").arg(format!("--app={url}")).spawn().is_ok()
        || Command::new("xdg-open").arg(&url).spawn().is_ok();
    if !launched {
        println!("Open {url} in your browser.");
    }
    loop {
        std::thread::sleep(std::time::Duration::from_secs(60));
    }
}

fn main() {
    let args: Vec<String> = std::env::args().collect();
    if args.len() < 2 || args[1] == "--help" || args[1] == "-h" {
        print_help();
        return;
    }
    let ws = ws_dir_from_args(&args);
    let ws_dir = Path::new(&ws);
    let code = match args[1].as_str() {
        "scan" => {
            let Some(dir) = args.get(2) else {
                eprintln!("usage: kortube scan <video_dir>");
                std::process::exit(2);
            };
            match TubeState::open(ws_dir).and_then(|mut s| s.scan_directory(Path::new(dir))) {
                Ok(n) => {
                    println!("Scanned {n} video(s) into {}", ws_dir.display());
                    0
                }
                Err(e) => {
                    eprintln!("ERR: {e}");
                    1
                }
            }
        }
        "list" => match TubeState::open(ws_dir) {
            Ok(st) => {
                for v in st.videos.values() {
                    println!("#{} {} [{}] ({})", v.id, v.title, v.codec, v.pqc_receipt);
                }
                println!("Total: {} video(s), {} subscription(s)", st.videos.len(), st.subscriptions.len());
                0
            }
            Err(e) => {
                eprintln!("ERR: {e}");
                1
            }
        },
        "subscribe" => {
            let Some(ch) = args.get(2) else {
                eprintln!("usage: kortube subscribe <channel> [0|1]");
                std::process::exit(2);
            };
            let on = args.get(3).map(|s| s.as_str()).unwrap_or("1");
            match TubeState::open(ws_dir).and_then(|mut s| s.append_op("SUB", &[ch.clone(), on.into()])) {
                Ok(()) => {
                    println!("SUB {ch} -> {on}");
                    0
                }
                Err(e) => {
                    eprintln!("ERR: {e}");
                    1
                }
            }
        }
        "comment" => {
            let (Some(vid), Some(txt)) = (args.get(2), args.get(3)) else {
                eprintln!("usage: kortube comment <video_id> <text> [--author A]");
                std::process::exit(2);
            };
            let author = flag_val(&args, "--author").unwrap_or_else(|| "Viewer".into());
            match TubeState::open(ws_dir).and_then(|mut s| s.add_comment(vid, &author, txt)) {
                Ok(rcpt) => {
                    println!("COMMENT {vid} signed -> {rcpt}");
                    0
                }
                Err(e) => {
                    eprintln!("ERR: {e}");
                    1
                }
            }
        }
        "verify-ledger" => match verify_wal_ledger(ws_dir) {
            Ok((n, h)) => {
                println!("WAL VALID ({n} ops, head={})", &h[..12]);
                0
            }
            Err(e) => {
                eprintln!("WAL ERROR: {e}");
                1
            }
        },
        "ui" => {
            let addr = flag_val(&args, "--listen").unwrap_or_else(|| "127.0.0.1:7900".into());
            if let Err(e) = server::serve_http_ui(ws_dir, &addr, None) {
                eprintln!("ERR: {e}");
                1
            } else {
                0
            }
        }
        "desktop" => launch_desktop(ws_dir),
        "mcp" => run_mcp(ws_dir),
        _ => {
            print_help();
            2
        }
    };
    if code != 0 {
        std::process::exit(code);
    }
}
