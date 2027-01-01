use crate::library::{json_esc, verify_wal_ledger, TubeState};
use std::collections::BTreeMap;
use std::fs::{self, File};
use std::io::{BufRead, BufReader, Read, Seek, SeekFrom, Write};
use std::net::{TcpListener, TcpStream};
use std::path::Path;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::time::Duration;

fn pct_dec(s: &str) -> String {
    let bytes = s.as_bytes();
    let mut out = Vec::with_capacity(bytes.len());
    let mut i = 0;
    while i < bytes.len() {
        match bytes[i] {
            b'+' => {
                out.push(b' ');
                i += 1;
            }
            b'%' if i + 2 < bytes.len() => {
                if let (Some(h), Some(l)) = (
                    (bytes[i + 1] as char).to_digit(16),
                    (bytes[i + 2] as char).to_digit(16),
                ) {
                    out.push(((h << 4) | l) as u8);
                    i += 3;
                    continue;
                }
                out.push(bytes[i]);
                i += 1;
            }
            b => {
                out.push(b);
                i += 1;
            }
        }
    }
    String::from_utf8_lossy(&out).to_string()
}

fn pct_enc(s: &str) -> String {
    let mut out = String::with_capacity(s.len() + 8);
    for b in s.bytes() {
        if b.is_ascii_alphanumeric() || b == b'-' || b == b'_' || b == b'.' {
            out.push(b as char);
        } else if b == b' ' {
            out.push('+');
        } else {
            out.push_str(&format!("%{b:02X}"));
        }
    }
    out
}

fn parse_form_kv(body: &str) -> BTreeMap<String, String> {
    let mut m = BTreeMap::new();
    for pair in body.split('&') {
        if pair.is_empty() {
            continue;
        }
        let (k, v) = pair.split_once('=').unwrap_or((pair, ""));
        m.insert(pct_dec(k), pct_dec(v));
    }
    m
}

fn write_resp(stream: &mut TcpStream, status: &str, ctype: &str, body: &str) {
    let bytes = body.as_bytes();
    let head = format!(
        "HTTP/1.1 {status}\r\nContent-Type: {ctype}\r\nReferrer-Policy: strict-origin-when-cross-origin\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
        bytes.len()
    );
    let _ = stream.write_all(head.as_bytes());
    let _ = stream.write_all(bytes);
    let _ = stream.flush();
}

fn json_unescape(raw: &str) -> String {
    let mut out = String::with_capacity(raw.len());
    let bytes = raw.as_bytes();
    let mut i = 0;
    while i < bytes.len() {
        if bytes[i] == b'\\' && i + 1 < bytes.len() {
            match bytes[i + 1] {
                b'"' => {
                    out.push('"');
                    i += 2;
                    continue;
                }
                b'\\' => {
                    out.push('\\');
                    i += 2;
                    continue;
                }
                b'/' => {
                    out.push('/');
                    i += 2;
                    continue;
                }
                b'n' => {
                    out.push(' ');
                    i += 2;
                    continue;
                }
                b'u' if i + 5 < bytes.len() => {
                    if let Ok(code) = u32::from_str_radix(&raw[i + 2..i + 6], 16) {
                        if let Some(ch) = char::from_u32(code) {
                            out.push(ch);
                            i += 6;
                            continue;
                        }
                    }
                }
                _ => {}
            }
        }
        let ch = raw[i..].chars().next().unwrap_or(' ');
        out.push(ch);
        i += ch.len_utf8();
    }
    out
}

fn extract_json_field_after(win: &str, anchor: &str, key: &str) -> String {
    let Some(ap) = win.find(anchor) else { return String::new() };
    let sub = &win[ap..win.len().min(ap + 600)];
    let pat = format!("\"{key}\":\"");
    let Some(kp) = sub.find(&pat) else { return String::new() };
    let val_start = &sub[kp + pat.len()..];
    let mut esc = false;
    let mut end_idx = val_start.len();
    for (idx, ch) in val_start.char_indices() {
        if esc {
            esc = false;
        } else if ch == '\\' {
            esc = true;
        } else if ch == '"' {
            end_idx = idx;
            break;
        }
    }
    json_unescape(&val_start[..end_idx])
}

#[derive(Clone)]
struct YtCard {
    id: String,
    title: String,
    channel: String,
    views: String,
    published: String,
    dur: String,
    is_short: bool,
}

fn parse_yt_cards(html: &str) -> Vec<YtCard> {
    let mut cards = Vec::new();
    let vr_pat = "\"videoRenderer\":{\"videoId\":\"";
    let mut rest = html;
    while let Some(pos) = rest.find(vr_pat) {
        let after = &rest[pos + vr_pat.len()..];
        if after.len() >= 11 {
            let id = &after[..11];
            if id.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'_')
                && !cards.iter().any(|c: &YtCard| c.id == id)
            {
                let win = &after[..after.len().min(4200)];
                let title = extract_json_field_after(win, "\"title\":", "text");
                let mut channel = extract_json_field_after(win, "\"ownerText\":", "text");
                if channel.is_empty() {
                    channel = extract_json_field_after(win, "\"longBylineText\":", "text");
                }
                let views = extract_json_field_after(win, "\"shortViewCountText\":", "simpleText");
                let published = extract_json_field_after(win, "\"publishedTimeText\":", "simpleText");
                let dur = extract_json_field_after(win, "\"lengthText\":", "simpleText");
                let low_t = title.to_ascii_lowercase();
                let is_short = (!dur.is_empty() && dur.starts_with("0:"))
                    || low_t.contains("#shorts")
                    || low_t.contains("#short");
                if !title.is_empty() {
                    cards.push(YtCard {
                        id: id.to_string(),
                        title,
                        channel: if channel.is_empty() { "Creator".into() } else { channel },
                        views: if views.is_empty() { "Trending".into() } else { views },
                        published: if published.is_empty() { "Recent".into() } else { published },
                        dur: if dur.is_empty() { "LIVE".into() } else { dur },
                        is_short,
                    });
                    if cards.len() >= 18 {
                        break;
                    }
                }
            }
        }
        rest = after;
    }
    cards
}

pub fn serve_http_ui(
    ws_dir: &Path,
    listen_addr: &str,
    on_listen: Option<Arc<Mutex<Option<String>>>>,
) -> Result<(), String> {
    let st = TubeState::open(ws_dir)?;
    let shared = Arc::new(Mutex::new(st));
    let listener = TcpListener::bind(listen_addr)
        .map_err(|e| format!("kortube ui bind `{listen_addr}` failed: {e}"))?;
    let _ = listener.set_nonblocking(true);
    let mut local_port = 7900u16;
    if let Ok(local) = listener.local_addr() {
        local_port = local.port();
        let s = local.to_string();
        if let Some(slot) = on_listen {
            *slot.lock().unwrap() = Some(s.clone());
        }
        println!("KORTUBE_UI_LISTENING {s}");
        let _ = std::io::stdout().flush();
    }

    let shutdown = Arc::new(AtomicBool::new(false));
    while !shutdown.load(Ordering::SeqCst) {
        match listener.accept() {
            Ok((mut stream, _)) => {
                let sd = Arc::clone(&shutdown);
                let lib = Arc::clone(&shared);
                let ws_path = ws_dir.to_path_buf();
                std::thread::spawn(move || {
                    let _ = stream.set_nonblocking(false);
                    let _ = stream.set_read_timeout(Some(Duration::from_secs(10)));
                    let mut reader = BufReader::new(match stream.try_clone() {
                        Ok(s) => s,
                        Err(_) => return,
                    });
                    let mut req_line = String::new();
                    if reader.read_line(&mut req_line).is_err() {
                        return;
                    }
                    let mut parts = req_line.split_whitespace();
                    let method = parts.next().unwrap_or("GET");
                    let target = parts.next().unwrap_or("/");
                    let (path_only, query_str) = target.split_once('?').unwrap_or((target, ""));
                    let mut clen = 0usize;
                    let mut range_hdr: Option<String> = None;
                    loop {
                        let mut hdr = String::new();
                        if reader.read_line(&mut hdr).is_err() || hdr.trim().is_empty() {
                            break;
                        }
                        if let Some((k, v)) = hdr.split_once(':') {
                            if k.trim().eq_ignore_ascii_case("content-length") {
                                clen = v.trim().parse().unwrap_or(0).min(4 * 1024 * 1024);
                            } else if k.trim().eq_ignore_ascii_case("range") {
                                range_hdr = Some(v.trim().to_string());
                            }
                        }
                    }
                    let mut buf = vec![0u8; clen];
                    if clen > 0 {
                        let _ = reader.read_exact(&mut buf);
                    }
                    let body = String::from_utf8_lossy(&buf).to_string();

                    if method == "GET" && path_only == "/" {
                        write_resp(
                            &mut stream,
                            "200 OK",
                            "text/html; charset=utf-8",
                            include_str!("../ui/index.html"),
                        );
                    } else if method == "GET" && path_only == "/favicon.ico" {
                        write_resp(&mut stream, "204 No Content", "image/x-icon", "");
                    } else if method == "GET" && path_only == "/api/state" {
                        let st = lib.lock().unwrap();
                        let vids: Vec<String> = st
                            .videos
                            .values()
                            .map(|v| {
                                format!(
                                    "{{\"id\":\"loc-{}\",\"raw_id\":{},\"title\":\"{}\",\"channel\":\"{}\",\"folder\":\"{}\",\"codec\":\"{}\",\"size_bytes\":{},\"duration_ms\":{},\"pqc_receipt\":\"{}\"}}",
                                    v.id,
                                    v.id,
                                    json_esc(&v.title),
                                    json_esc(&v.channel),
                                    json_esc(&v.folder),
                                    json_esc(&v.codec),
                                    v.size_bytes,
                                    v.duration_ms,
                                    json_esc(&v.pqc_receipt)
                                )
                            })
                            .collect();
                        let subs: Vec<String> = st
                            .subscriptions
                            .iter()
                            .map(|s| format!("\"{}\"", json_esc(s)))
                            .collect();
                        let likes: Vec<String> = st
                            .likes
                            .iter()
                            .map(|(k, v)| format!("\"{}\":{v}", json_esc(k)))
                            .collect();
                        let pls: Vec<String> = st
                            .playlists
                            .values()
                            .map(|p| {
                                let ids: Vec<String> = p
                                    .video_ids
                                    .iter()
                                    .map(|i| format!("\"{}\"", json_esc(i)))
                                    .collect();
                                format!(
                                    "{{\"name\":\"{}\",\"video_ids\":[{}]}}",
                                    json_esc(&p.name),
                                    ids.join(",")
                                )
                            })
                            .collect();
                        let cmts: Vec<String> = st
                            .comments
                            .iter()
                            .map(|(vid, list)| {
                                let items: Vec<String> = list
                                    .iter()
                                    .map(|c| {
                                        format!(
                                            "{{\"id\":{},\"author\":\"{}\",\"text\":\"{}\",\"created_at\":\"{}\",\"pqc_receipt\":\"{}\"}}",
                                            c.id,
                                            json_esc(&c.author),
                                            json_esc(&c.text),
                                            json_esc(&c.created_at),
                                            json_esc(&c.pqc_receipt)
                                        )
                                    })
                                    .collect();
                                format!("\"{}\":[{}]", json_esc(vid), items.join(","))
                            })
                            .collect();
                        let hist: Vec<String> = st
                            .history
                            .iter()
                            .map(|h| {
                                format!(
                                    "{{\"id\":\"{}\",\"title\":\"{}\",\"channel\":\"{}\",\"thumb\":\"{}\",\"dur\":\"{}\",\"kind\":\"{}\",\"progress_sec\":{}}}",
                                    json_esc(&h.video_id),
                                    json_esc(&h.title),
                                    json_esc(&h.channel),
                                    json_esc(&h.thumb),
                                    json_esc(&h.dur),
                                    json_esc(&h.kind),
                                    h.progress_sec
                                )
                            })
                            .collect();
                        let out = format!(
                            "{{\"seq\":{},\"head\":\"{}\",\"videos\":[{}],\"subscriptions\":[{}],\"likes\":{{{}}},\"playlists\":[{}],\"comments\":{{{}}},\"history\":[{}]}}",
                            st.seq,
                            &st.head_hash[..12],
                            vids.join(","),
                            subs.join(","),
                            likes.join(","),
                            pls.join(","),
                            cmts.join(","),
                            hist.join(",")
                        );
                        write_resp(&mut stream, "200 OK", "application/json", &out);
                    } else if method == "GET" && path_only == "/api/stream" {
                        let qm = parse_form_kv(query_str);
                        let raw_id = qm.get("id").map(|s| s.as_str()).unwrap_or("0");
                        let id: u64 = raw_id.strip_prefix("loc-").unwrap_or(raw_id).parse().unwrap_or(0);
                        let vpath = { lib.lock().unwrap().videos.get(&id).map(|v| v.path.clone()) };
                        let Some(tp) = vpath else {
                            write_resp(&mut stream, "404 Not Found", "text/plain", "video not found");
                            return;
                        };
                        let Ok(meta) = fs::metadata(&tp) else {
                            write_resp(&mut stream, "404 Not Found", "text/plain", "video file missing");
                            return;
                        };
                        let total = meta.len();
                        let low = tp.to_ascii_lowercase();
                        let ctype = if low.ends_with(".webm") {
                            "video/webm"
                        } else if low.ends_with(".mkv") {
                            "video/x-matroska"
                        } else if low.ends_with(".mov") {
                            "video/quicktime"
                        } else if low.ends_with(".ogv") {
                            "video/ogg"
                        } else {
                            "video/mp4"
                        };
                        let mut start = 0u64;
                        let mut end = total.saturating_sub(1);
                        let mut is_partial = false;
                        if let Some(ref rh) = range_hdr {
                            if let Some(spec) = rh.strip_prefix("bytes=") {
                                is_partial = true;
                                let (s_part, e_part) = spec.split_once('-').unwrap_or((spec, ""));
                                start = s_part.parse().unwrap_or(0).min(total.saturating_sub(1));
                                if !e_part.is_empty() {
                                    end = e_part.parse().unwrap_or(total.saturating_sub(1)).min(total.saturating_sub(1));
                                }
                            }
                        }
                        let len = if total == 0 { 0 } else { end - start + 1 };
                        let mut f = match File::open(&tp) {
                            Ok(f) => f,
                            Err(_) => return,
                        };
                        let _ = f.seek(SeekFrom::Start(start));
                        let mut chunk = vec![0u8; len.min(2 * 1024 * 1024) as usize];
                        let n = f.read(&mut chunk).unwrap_or(0);
                        chunk.truncate(n);
                        let status = if is_partial { "206 Partial Content" } else { "200 OK" };
                        let cr = if is_partial {
                            format!(
                                "Content-Range: bytes {start}-{}/{total}\r\n",
                                start + (n as u64).saturating_sub(1)
                            )
                        } else {
                            String::new()
                        };
                        let head = format!(
                            "HTTP/1.1 {status}\r\nContent-Type: {ctype}\r\nAccept-Ranges: bytes\r\nContent-Length: {n}\r\n{cr}Connection: close\r\n\r\n"
                        );
                        let _ = stream.write_all(head.as_bytes());
                        let _ = stream.write_all(&chunk);
                        let _ = stream.flush();
                    } else if method == "POST" && path_only == "/api/scan" {
                        let f = parse_form_kv(&body);
                        let dir = f.get("dir").map(|s| s.trim()).unwrap_or(".");
                        let mut st = lib.lock().unwrap();
                        match st.scan_directory(Path::new(dir)) {
                            Ok(n) => write_resp(&mut stream, "200 OK", "text/plain", &format!("Scanned {n} video(s)")),
                            Err(e) => write_resp(&mut stream, "400 Bad Request", "text/plain", &e),
                        }
                    } else if method == "POST" && path_only == "/api/subscribe" {
                        let f = parse_form_kv(&body);
                        let ch = f.get("channel").map(|s| s.as_str()).unwrap_or("");
                        let on = f.get("on").map(|s| s.as_str()).unwrap_or("1");
                        let mut st = lib.lock().unwrap();
                        let _ = st.append_op("SUB", &[ch.into(), on.into()]);
                        write_resp(&mut stream, "200 OK", "text/plain", "OK");
                    } else if method == "POST" && path_only == "/api/like" {
                        let f = parse_form_kv(&body);
                        let vid = f.get("id").map(|s| s.as_str()).unwrap_or("");
                        let val = f.get("val").map(|s| s.as_str()).unwrap_or("1");
                        let mut st = lib.lock().unwrap();
                        let _ = st.append_op("LIKE", &[vid.into(), val.into()]);
                        write_resp(&mut stream, "200 OK", "text/plain", "OK");
                    } else if method == "POST" && path_only == "/api/playlist" {
                        let f = parse_form_kv(&body);
                        let name = f.get("name").map(|s| s.as_str()).unwrap_or("Watch Later");
                        let vid = f.get("id").map(|s| s.as_str()).unwrap_or("");
                        let action = f.get("action").map(|s| s.as_str()).unwrap_or("add");
                        let mut st = lib.lock().unwrap();
                        let op = if action == "del" { "PL_DEL" } else { "PL_ADD" };
                        let _ = st.append_op(op, &[name.into(), vid.into()]);
                        write_resp(&mut stream, "200 OK", "text/plain", "OK");
                    } else if method == "POST" && path_only == "/api/comment" {
                        let f = parse_form_kv(&body);
                        let vid = f.get("id").map(|s| s.as_str()).unwrap_or("");
                        let author = f.get("author").map(|s| s.as_str()).unwrap_or("Viewer");
                        let text = f.get("text").map(|s| s.trim()).unwrap_or("");
                        if vid.is_empty() || text.is_empty() {
                            write_resp(&mut stream, "400 Bad Request", "text/plain", "comment required");
                            return;
                        }
                        let mut st = lib.lock().unwrap();
                        match st.add_comment(vid, author, text) {
                            Ok(rcpt) => write_resp(&mut stream, "200 OK", "text/plain", &rcpt),
                            Err(e) => write_resp(&mut stream, "500 Internal Server Error", "text/plain", &e),
                        }
                    } else if method == "POST" && path_only == "/api/watch" {
                        let f = parse_form_kv(&body);
                        let vid = f.get("id").map(|s| s.as_str()).unwrap_or("");
                        let title = f.get("title").map(|s| s.as_str()).unwrap_or("Video");
                        let ch = f.get("channel").map(|s| s.as_str()).unwrap_or("Creator");
                        let thumb = f.get("thumb").map(|s| s.as_str()).unwrap_or("");
                        let dur = f.get("dur").map(|s| s.as_str()).unwrap_or("0:00");
                        let kind = f.get("kind").map(|s| s.as_str()).unwrap_or("yt");
                        let prog = f.get("progress_sec").map(|s| s.as_str()).unwrap_or("0");
                        let mut st = lib.lock().unwrap();
                        let _ = st.append_op(
                            "WATCH",
                            &[
                                vid.into(),
                                title.into(),
                                ch.into(),
                                thumb.into(),
                                dur.into(),
                                kind.into(),
                                prog.into(),
                            ],
                        );
                        write_resp(&mut stream, "200 OK", "text/plain", "OK");
                    } else if method == "GET" && path_only == "/api/yt/feed" {
                        let qm = parse_form_kv(query_str);
                        let term = qm.get("q").map(|s| s.as_str()).unwrap_or("trending tech documentary 2026");
                        let shorts_only = qm.get("shorts").map(|s| s.as_str()) == Some("1");
                        let api_url = ["https", "://www.youtube.com/results?search_query=", &pct_enc(term)].join("");
                        let out = std::process::Command::new("curl")
                            .args(["-sS", "-m", "8", "-A", "Mozilla/5.0", &api_url])
                            .output();
                        let mut raw_cards = Vec::new();
                        if let Ok(o) = out {
                            if o.status.success() {
                                let html = String::from_utf8_lossy(&o.stdout);
                                raw_cards = parse_yt_cards(&html);
                            }
                        }
                        if shorts_only {
                            let s_cards: Vec<YtCard> = raw_cards.iter().filter(|c| c.is_short).cloned().collect();
                            if !s_cards.is_empty() {
                                raw_cards = s_cards;
                            }
                        }
                        raw_cards.truncate(14);
                        let ref_url = format!("http://localhost:{local_port}/");
                        let handles: Vec<_> = raw_cards
                            .iter()
                            .cloned()
                            .map(|card| {
                                let r_u = ref_url.clone();
                                std::thread::spawn(move || {
                                    let eurl = ["https", "://www.youtube.com/embed/", &card.id].join("");
                                    let ok = std::process::Command::new("curl")
                                        .args(["-sS", "-m", "6", "-A", "Mozilla/5.0", "-e", &r_u, &eurl])
                                        .output()
                                        .ok()
                                        .map(|eo| {
                                            if !eo.status.success() {
                                                return false;
                                            }
                                            let eh = String::from_utf8_lossy(&eo.stdout);
                                            !eh.contains("UNPLAYABLE")
                                                && (eh.contains("playableInEmbed\\\":true")
                                                    || eh.contains("playableInEmbed\":true"))
                                        })
                                        .unwrap_or(false);
                                    (card, ok)
                                })
                            })
                            .collect();
                        let mut verified = Vec::new();
                        for h in handles {
                            if let Ok((c, ok)) = h.join() {
                                if ok {
                                    verified.push(c);
                                }
                            }
                        }
                        if verified.is_empty() {
                            verified = raw_cards.into_iter().take(10).collect();
                        }
                        let items: Vec<String> = verified
                            .into_iter()
                            .map(|c| {
                                let thumb = format!("https://i.ytimg.com/vi/{}/hqdefault.jpg", c.id);
                                format!(
                                    "{{\"id\":\"{}\",\"title\":\"{}\",\"channel\":\"{}\",\"views\":\"{}\",\"published\":\"{}\",\"dur\":\"{}\",\"isShort\":{},\"thumb\":\"{}\",\"kind\":\"yt\"}}",
                                    json_esc(&c.id),
                                    json_esc(&c.title),
                                    json_esc(&c.channel),
                                    json_esc(&c.views),
                                    json_esc(&c.published),
                                    json_esc(&c.dur),
                                    c.is_short,
                                    json_esc(&thumb)
                                )
                            })
                            .collect();
                        write_resp(
                            &mut stream,
                            "200 OK",
                            "application/json",
                            &format!("{{\"items\":[{}]}}", items.join(",")),
                        );
                    } else if method == "GET" && path_only == "/api/archive/videos" {
                        let qm = parse_form_kv(query_str);
                        let term = qm.get("q").map(|s| s.as_str()).unwrap_or("blender animation");
                        let aq = format!("mediatype:movies AND format:h.264 AND (title:({term}) OR subject:({term}))");
                        let api_url = [
                            "https",
                            "://archive.org/advancedsearch.php?q=",
                            &pct_enc(&aq),
                            "&fl%5B%5D=identifier,title",
                            ",creator&rows=12&output=json",
                        ]
                        .join("");
                        let out = std::process::Command::new("curl")
                            .args(["-sS", "-m", "10", "-A", "KorTube/0.1", &api_url])
                            .output();
                        match out {
                            Ok(o) if o.status.success() => {
                                let json = String::from_utf8_lossy(&o.stdout);
                                write_resp(
                                    &mut stream,
                                    "200 OK",
                                    "application/json",
                                    if json.trim().starts_with('{') {
                                        &json
                                    } else {
                                        "{\"response\":{\"docs\":[]}}"
                                    },
                                );
                            }
                            _ => write_resp(&mut stream, "200 OK", "application/json", "{\"response\":{\"docs\":[]}}"),
                        }
                    } else if method == "GET" && path_only == "/api/archive/video_url" {
                        let qm = parse_form_kv(query_str);
                        let id: String = qm
                            .get("id")
                            .map(|s| s.chars().filter(|c| c.is_ascii_alphanumeric() || *c == '-' || *c == '_').collect())
                            .unwrap_or_default();
                        if id.is_empty() {
                            write_resp(&mut stream, "400 Bad Request", "application/json", "{\"url\":\"\"}");
                            return;
                        }
                        let api_url = ["https", "://archive.org/metadata/", &id].join("");
                        let out = std::process::Command::new("curl")
                            .args(["-sS", "-m", "10", "-A", "KorTube/0.1", &api_url])
                            .output();
                        let mut mp4_name = String::new();
                        if let Ok(o) = out {
                            if o.status.success() {
                                let txt = String::from_utf8_lossy(&o.stdout);
                                let mut rest = txt.as_ref();
                                while let Some(p) = rest.find("\"name\":\"") {
                                    let sub = &rest[p + 8..];
                                    if let Some(eq) = sub.find('"') {
                                        let nm = &sub[..eq];
                                        if nm.to_ascii_lowercase().ends_with(".mp4") {
                                            mp4_name = nm.to_string();
                                            break;
                                        }
                                        rest = &sub[eq..];
                                    } else {
                                        break;
                                    }
                                }
                            }
                        }
                        let stream_url = if mp4_name.is_empty() {
                            String::new()
                        } else {
                            format!("https://archive.org/download/{id}/{}", pct_enc(&mp4_name).replace('+', "%20"))
                        };
                        write_resp(
                            &mut stream,
                            "200 OK",
                            "application/json",
                            &format!("{{\"url\":\"{}\"}}", json_esc(&stream_url)),
                        );
                    } else if method == "GET" && path_only == "/api/ui_state" {
                        let sf = ws_path.join("ui_state.json");
                        let txt = fs::read_to_string(&sf).unwrap_or_else(|_| "{}".into());
                        let clean = if txt.trim().starts_with('{') { txt } else { "{}".into() };
                        write_resp(&mut stream, "200 OK", "application/json", &clean);
                    } else if method == "POST" && path_only == "/api/ui_state" {
                        let f = parse_form_kv(&body);
                        let raw = f.get("data").map(|s| s.as_str()).unwrap_or(&body);
                        if raw.trim().starts_with('{') {
                            let _ = fs::write(ws_path.join("ui_state.json"), raw.trim().as_bytes());
                        }
                        write_resp(&mut stream, "200 OK", "text/plain", "OK");
                    } else if method == "GET" && path_only == "/api/native/status" {
                        write_resp(&mut stream, "200 OK", "application/json", "{\"native\":false,\"android\":false}");
                    } else if method == "GET" && path_only == "/api/verify" {
                        match verify_wal_ledger(&ws_path) {
                            Ok((n, h)) => write_resp(&mut stream, "200 OK", "text/plain", &format!("WAL VALID ({n} ops, head={})", &h[..12])),
                            Err(e) => write_resp(&mut stream, "500 Internal Server Error", "text/plain", &e),
                        }
                    } else if path_only == "/shutdown" {
                        sd.store(true, Ordering::SeqCst);
                        write_resp(&mut stream, "200 OK", "text/plain", "BYE");
                    } else {
                        write_resp(&mut stream, "404 Not Found", "text/plain", "not found");
                    }
                });
            }
            Err(ref e) if e.kind() == std::io::ErrorKind::WouldBlock => {
                std::thread::sleep(Duration::from_millis(10));
            }
            Err(_) => break,
        }
    }
    Ok(())
}
