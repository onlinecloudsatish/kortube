use crate::library::{
    build_recommendation_query, extract_taste_signals, json_esc, taste_suggestion_chips,
    verify_wal_ledger, TubeState, UserAccount, UserRegistry,
};
use std::collections::BTreeMap;
use std::ffi::CString;
use std::fs::{self, File};
use std::io::{BufRead, BufReader, Read, Seek, SeekFrom, Write};
use std::net::{TcpListener, TcpStream};
use std::os::raw::c_char;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::time::Duration;

static NATIVE_ANDROID_MODE: AtomicBool = AtomicBool::new(false);

pub type AndroidHttpFetchFn =
    extern "C" fn(*const c_char, *const c_char, *mut usize) -> *mut u8;
pub type AndroidHttpFreeFn = extern "C" fn(*mut u8, usize);

static ANDROID_HTTP_CB: Mutex<Option<(AndroidHttpFetchFn, AndroidHttpFreeFn)>> = Mutex::new(None);

pub fn set_android_native_http(fetch_fn: AndroidHttpFetchFn, free_fn: AndroidHttpFreeFn) {
    NATIVE_ANDROID_MODE.store(true, Ordering::SeqCst);
    *ANDROID_HTTP_CB.lock().unwrap() = Some((fetch_fn, free_fn));
}

pub fn http_get_bytes(url: &str, referer: &str, timeout_secs: u32) -> Option<Vec<u8>> {
    if let Some((fetch_fn, free_fn)) = *ANDROID_HTTP_CB.lock().unwrap() {
        let cu = CString::new(url).ok()?;
        let cr = CString::new(referer).ok()?;
        let mut out_len: usize = 0;
        let ptr = fetch_fn(cu.as_ptr(), cr.as_ptr(), &mut out_len);
        if ptr.is_null() || out_len == 0 {
            if !ptr.is_null() {
                free_fn(ptr, out_len);
            }
            return None;
        }
        let slice = unsafe { std::slice::from_raw_parts(ptr, out_len) };
        let data = slice.to_vec();
        free_fn(ptr, out_len);
        return Some(data);
    }
    let t_s = timeout_secs.max(2).to_string();
    let mut cmd = std::process::Command::new("curl");
    cmd.args(["-sSLf", "-m", &t_s, "-A", "Mozilla/5.0"]);
    if !referer.is_empty() {
        cmd.args(["-e", referer]);
    }
    cmd.arg(url);
    let out = cmd.output().ok()?;
    if out.status.success() {
        Some(out.stdout)
    } else {
        None
    }
}

pub fn http_get_str(url: &str, referer: &str, timeout_secs: u32) -> String {
    http_get_bytes(url, referer, timeout_secs)
        .map(|b| String::from_utf8_lossy(&b).into_owned())
        .unwrap_or_default()
}

pub fn http_post_json_str(url: &str, json_body: &str, timeout_secs: u32) -> String {
    if ANDROID_HTTP_CB.lock().unwrap().is_some() {
        let sentinel = format!("__POST_JSON__\n{json_body}");
        return http_get_str(url, &sentinel, timeout_secs);
    }
    let t_s = timeout_secs.max(2).to_string();
    let mut cmd = std::process::Command::new("curl");
    cmd.args([
        "-sSLf",
        "-m",
        &t_s,
        "-X",
        "POST",
        "-H",
        "Content-Type: application/json",
        "-H",
        "Origin: https://www.youtube.com",
        "-A",
        "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36",
        "--data-raw",
        json_body,
        url,
    ]);
    cmd.output()
        .ok()
        .filter(|o| o.status.success())
        .map(|o| String::from_utf8_lossy(&o.stdout).into_owned())
        .unwrap_or_default()
}

pub fn sha1_hex(data: &[u8]) -> String {
    let mut h0: u32 = 0x67452301;
    let mut h1: u32 = 0xEFCDAB89;
    let mut h2: u32 = 0x98BADCFE;
    let mut h3: u32 = 0x10325476;
    let mut h4: u32 = 0xC3D2E1F0;

    let bit_len = (data.len() as u64).wrapping_mul(8);
    let mut msg = data.to_vec();
    msg.push(0x80);
    while (msg.len() % 64) != 56 {
        msg.push(0);
    }
    msg.extend_from_slice(&bit_len.to_be_bytes());

    for chunk in msg.chunks_exact(64) {
        let mut w = [0u32; 80];
        for i in 0..16 {
            w[i] = u32::from_be_bytes([
                chunk[i * 4],
                chunk[i * 4 + 1],
                chunk[i * 4 + 2],
                chunk[i * 4 + 3],
            ]);
        }
        for i in 16..80 {
            w[i] = (w[i - 3] ^ w[i - 8] ^ w[i - 14] ^ w[i - 16]).rotate_left(1);
        }
        let (mut a, mut b, mut c, mut d, mut e) = (h0, h1, h2, h3, h4);
        for (i, &wi) in w.iter().enumerate() {
            let (f, k) = match i {
                0..=19 => ((b & c) | ((!b) & d), 0x5A827999u32),
                20..=39 => (b ^ c ^ d, 0x6ED9EBA1u32),
                40..=59 => ((b & c) | (b & d) | (c & d), 0x8F1BBCDCu32),
                _ => (b ^ c ^ d, 0xCA62C1D6u32),
            };
            let temp = a
                .rotate_left(5)
                .wrapping_add(f)
                .wrapping_add(e)
                .wrapping_add(k)
                .wrapping_add(wi);
            e = d;
            d = c;
            c = b.rotate_left(30);
            b = a;
            a = temp;
        }
        h0 = h0.wrapping_add(a);
        h1 = h1.wrapping_add(b);
        h2 = h2.wrapping_add(c);
        h3 = h3.wrapping_add(d);
        h4 = h4.wrapping_add(e);
    }
    format!("{h0:08x}{h1:08x}{h2:08x}{h3:08x}{h4:08x}")
}

pub fn extract_yt_cookie_val(cookie: &str, key: &str) -> Option<String> {
    for part in cookie.split(';') {
        let p = part.trim();
        if let Some((k, v)) = p.split_once('=') {
            if k.trim() == key {
                let val = v.trim().to_string();
                if !val.is_empty() {
                    return Some(val);
                }
            }
        }
    }
    None
}

pub fn extract_sapisid(cookie: &str) -> Option<String> {
    extract_yt_cookie_val(cookie, "SAPISID")
        .or_else(|| extract_yt_cookie_val(cookie, "__Secure-3PAPISID"))
        .or_else(|| extract_yt_cookie_val(cookie, "__Secure-1PAPISID"))
}

pub fn build_sapisidhash_header_at(sapisid: &str, unix_secs: u64, origin: &str) -> String {
    let payload = format!("{unix_secs} {sapisid} {origin}");
    let hex = sha1_hex(payload.as_bytes());
    format!("SAPISIDHASH {unix_secs}_{hex}")
}

pub fn build_sapisidhash_header_multi(cookie: &str) -> Option<String> {
    let now = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(1_767_225_600);
    let origin = "https://www.youtube.com";
    let mut parts: Vec<String> = Vec::new();
    if let Some(s) = extract_yt_cookie_val(cookie, "SAPISID") {
        let hex = sha1_hex(format!("{now} {s} {origin}").as_bytes());
        parts.push(format!("SAPISIDHASH {now}_{hex}"));
    }
    if let Some(s1) = extract_yt_cookie_val(cookie, "__Secure-1PAPISID") {
        let hex = sha1_hex(format!("{now} {s1} {origin}").as_bytes());
        parts.push(format!("SAPISID1PHASH {now}_{hex}"));
    }
    if let Some(s3) = extract_yt_cookie_val(cookie, "__Secure-3PAPISID") {
        let hex = sha1_hex(format!("{now} {s3} {origin}").as_bytes());
        parts.push(format!("SAPISID3PHASH {now}_{hex}"));
    }
    if parts.is_empty() {
        let sap = extract_sapisid(cookie)?;
        parts.push(build_sapisidhash_header_at(&sap, now, origin));
    }
    Some(parts.join(" "))
}

pub fn build_sapisidhash_header(cookie: &str) -> Option<String> {
    let sap = extract_sapisid(cookie)?;
    let now = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(1_767_225_600);
    Some(build_sapisidhash_header_at(&sap, now, "https://www.youtube.com"))
}

#[derive(Clone, Default)]
pub struct GoogleYtMeta {
    pub page_id: String,
    pub auth_user: String,
    pub client_ver: String,
    pub visitor: String,
}

fn load_google_yt_meta(user_dir: &Path) -> GoogleYtMeta {
    let rf = |n: &str| {
        fs::read_to_string(user_dir.join(n))
            .unwrap_or_default()
            .chars()
            .filter(|&c| c != '\r' && c != '\n' && c != '\0')
            .collect::<String>()
            .trim()
            .to_string()
    };
    let ver = rf("yt_google_client_ver.txt");
    let au = rf("yt_google_auth_user.txt");
    GoogleYtMeta {
        page_id: rf("yt_google_page_id.txt"),
        auth_user: if au.is_empty() { "0".into() } else { au },
        client_ver: if ver.is_empty() { "2.20261222.00.00".into() } else { ver },
        visitor: rf("yt_google_visitor.txt"),
    }
}

fn sanitize_cookie_header(raw: &str) -> String {
    raw.chars()
        .filter(|&c| c != '\r' && c != '\n' && c != '\0')
        .collect::<String>()
        .trim()
        .to_string()
}

pub fn http_post_json_authed_meta(
    url: &str,
    json_body: &str,
    cookie: &str,
    meta: &GoogleYtMeta,
    timeout_secs: u32,
) -> String {
    let clean_cookie = sanitize_cookie_header(cookie);
    let auth = match build_sapisidhash_header_multi(&clean_cookie) {
        Some(a) => a,
        None => return http_post_json_str(url, json_body, timeout_secs),
    };
    let ver = if meta.client_ver.is_empty() { "2.20261222.00.00" } else { meta.client_ver.as_str() };
    let au = if meta.auth_user.is_empty() { "0" } else { meta.auth_user.as_str() };
    if NATIVE_ANDROID_MODE.load(Ordering::SeqCst) {
        let sentinel = format!(
            "__AUTH_POST_JSON2__\n{clean_cookie}\n{auth}\n{ver}\n{au}\n{}\n{}\n{json_body}",
            meta.page_id, meta.visitor
        );
        return http_get_str(url, &sentinel, timeout_secs);
    }
    let t_s = timeout_secs.max(2).to_string();
    let cookie_hdr = format!("Cookie: {clean_cookie}");
    let auth_hdr = format!("Authorization: {auth}");
    let ver_hdr = format!("X-Youtube-Client-Version: {ver}");
    let au_hdr = format!("X-Goog-AuthUser: {au}");
    let mut cmd = std::process::Command::new("curl");
    let mut args: Vec<String> = vec![
        "-sSLf".into(),
        "-m".into(),
        t_s,
        "-X".into(),
        "POST".into(),
        "-H".into(),
        "Content-Type: application/json".into(),
        "-H".into(),
        "Origin: https://www.youtube.com".into(),
        "-H".into(),
        "Referer: https://www.youtube.com/".into(),
        "-H".into(),
        "X-Origin: https://www.youtube.com".into(),
        "-H".into(),
        "X-Youtube-Client-Name: 1".into(),
        "-H".into(),
        ver_hdr,
        "-H".into(),
        au_hdr,
        "-H".into(),
        cookie_hdr,
        "-H".into(),
        auth_hdr,
        "-A".into(),
        "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36".into(),
    ];
    if !meta.page_id.is_empty() {
        args.push("-H".into());
        args.push(format!("X-Goog-PageId: {}", meta.page_id));
    }
    if !meta.visitor.is_empty() {
        args.push("-H".into());
        args.push(format!("X-Goog-Visitor-Id: {}", meta.visitor));
    }
    args.push("--data-raw".into());
    args.push(json_body.into());
    args.push(url.into());
    cmd.args(args);
    cmd.output()
        .ok()
        .filter(|o| o.status.success())
        .map(|o| String::from_utf8_lossy(&o.stdout).into_owned())
        .unwrap_or_default()
}

pub fn http_post_json_authed(url: &str, json_body: &str, cookie: &str, timeout_secs: u32) -> String {
    http_post_json_authed_meta(url, json_body, cookie, &GoogleYtMeta::default(), timeout_secs)
}

pub fn http_post_json_with_ua(
    url: &str,
    json_body: &str,
    ua: &str,
    cookie: &str,
    timeout_secs: u32,
) -> String {
    let clean_cookie = sanitize_cookie_header(cookie);
    let auth = build_sapisidhash_header(&clean_cookie).unwrap_or_default();
    if NATIVE_ANDROID_MODE.load(Ordering::SeqCst) {
        let sentinel = format!("__UA_POST_JSON__\n{ua}\n{clean_cookie}\n{auth}\n{json_body}");
        return http_get_str(url, &sentinel, timeout_secs);
    }
    let t_s = timeout_secs.max(2).to_string();
    let mut cmd = std::process::Command::new("curl");
    let mut args: Vec<String> = vec![
        "-sSLf".into(),
        "-m".into(),
        t_s,
        "-X".into(),
        "POST".into(),
        "-H".into(),
        "Content-Type: application/json".into(),
        "-H".into(),
        "Origin: https://www.youtube.com".into(),
        "-A".into(),
        ua.to_string(),
    ];
    if !clean_cookie.is_empty() && !auth.is_empty() {
        args.push("-H".into());
        args.push("X-Goog-AuthUser: 0".into());
        args.push("-H".into());
        args.push(format!("Cookie: {clean_cookie}"));
        args.push("-H".into());
        args.push(format!("Authorization: {auth}"));
    }
    args.push("--data-raw".into());
    args.push(json_body.into());
    args.push(url.into());
    cmd.args(args);
    cmd.output()
        .ok()
        .filter(|o| o.status.success())
        .map(|o| String::from_utf8_lossy(&o.stdout).into_owned())
        .unwrap_or_default()
}

pub struct YtDirectStream {
    pub url: String,
    pub audio_url: String,
    pub hls_url: String,
    pub quality: String,
    pub ua: String,
    pub duration_ms: String,
    pub source: String,
}

fn extract_json_u64_after(win: &str, key: &str) -> u64 {
    let pat = format!("\"{key}\":");
    let Some(p) = win.find(&pat) else { return 0 };
    let rest = win[p + pat.len()..].trim_start();
    let digits: String = rest.chars().take_while(|c| c.is_ascii_digit()).collect();
    digits.parse().unwrap_or(0)
}

pub fn parse_yt_player_streams(raw: &str, ua: &str, source: &str) -> Option<YtDirectStream> {
    let sd_pos = raw.find("\"streamingData\":{")?;
    let sd = &raw[sd_pos..];
    let hls_url = extract_json_field_after(safe_prefix(sd, 64000), "\"streamingData\":", "hlsManifestUrl");
    let dur_ms = extract_json_field_after(safe_prefix(sd, 32000), "\"videoDetails\":", "lengthSeconds");
    let approx_ms = extract_json_field_after(safe_prefix(sd, 8000), "\"streamingData\":", "approxDurationMs");
    let duration_ms = if !approx_ms.is_empty() {
        approx_ms
    } else if let Ok(sec) = dur_ms.parse::<u64>() {
        (sec * 1000).to_string()
    } else {
        "0".into()
    };

    let adap_start = sd.find("\"adaptiveFormats\":[").unwrap_or(sd.len());
    let formats_slice = &sd[..adap_start];
    let mut best_video_url = String::new();
    let mut best_quality = String::new();
    let mut best_height = 0u64;

    let mut rest = formats_slice;
    while let Some(pos) = rest.find("\"itag\":") {
        let item = &rest[pos..];
        let end_off = item.find("},").unwrap_or_else(|| item.len().min(2600));
        let win = safe_prefix(item, end_off + 2);
        let url_val = extract_json_field_after(win, "\"itag\":", "url");
        let mime = extract_json_field_after(win, "\"itag\":", "mimeType");
        let qlabel = extract_json_field_after(win, "\"itag\":", "qualityLabel");
        let h = extract_json_u64_after(win, "height");
        if url_val.starts_with("https://") && mime.contains("video/mp4") && h >= best_height {
            best_height = h;
            best_video_url = url_val;
            best_quality = if qlabel.is_empty() { format!("{h}p") } else { qlabel };
        }
        if pos + 7 >= rest.len() { break; }
        rest = &rest[pos + 7..];
    }

    let mut best_audio_url = String::new();
    let mut best_bitrate = 0u64;
    if adap_start < sd.len() {
        let mut arest = &sd[adap_start..];
        while let Some(pos) = arest.find("\"itag\":") {
            let item = &arest[pos..];
            let end_off = item.find("},").unwrap_or_else(|| item.len().min(2600));
            let win = safe_prefix(item, end_off + 2);
            let url_val = extract_json_field_after(win, "\"itag\":", "url");
            let mime = extract_json_field_after(win, "\"itag\":", "mimeType");
            let br = extract_json_u64_after(win, "bitrate");
            if url_val.starts_with("https://") && mime.contains("audio/mp4") && br >= best_bitrate {
                best_bitrate = br;
                best_audio_url = url_val;
            } else if best_video_url.is_empty() && hls_url.is_empty() && url_val.starts_with("https://") && mime.contains("video/mp4") {
                let h = extract_json_u64_after(win, "height");
                if h >= 360 {
                    best_video_url = url_val;
                    best_quality = format!("{h}p");
                }
            }
            if pos + 7 >= arest.len() { break; }
            arest = &arest[pos + 7..];
        }
    }

    if best_video_url.is_empty() && hls_url.is_empty() && best_audio_url.is_empty() {
        return None;
    }
    Some(YtDirectStream {
        url: best_video_url,
        audio_url: best_audio_url,
        hls_url,
        quality: if best_quality.is_empty() { "HD".into() } else { best_quality },
        ua: ua.to_string(),
        duration_ms,
        source: source.to_string(),
    })
}

pub fn fetch_yt_direct_stream(video_id: &str, yt_cookie: &str) -> Option<YtDirectStream> {
    if !is_valid_yt_id(video_id) {
        return None;
    }
    let vr_ua = "com.google.android.apps.youtube.vr.oculus/1.61.48 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip";
    let vr_body = format!(
        "{{\"context\":{{\"client\":{{\"clientName\":\"ANDROID_VR\",\"clientVersion\":\"1.61.48\",\"deviceMake\":\"Oculus\",\"deviceModel\":\"Quest 3\",\"osName\":\"Android\",\"osVersion\":\"12L\",\"hl\":\"en\",\"gl\":\"IN\"}}}},\"videoId\":\"{}\",\"contentCheckOk\":true,\"racyCheckOk\":true}}",
        json_esc(video_id)
    );
    let raw_vr = http_post_json_with_ua(
        "https://www.youtube.com/youtubei/v1/player?prettyPrint=false",
        &vr_body,
        vr_ua,
        yt_cookie,
        10,
    );
    if !raw_vr.is_empty() {
        if let Some(st) = parse_yt_player_streams(&raw_vr, vr_ua, "android_vr") {
            return Some(st);
        }
    }

    let ios_ua = "com.google.ios.youtube/20.10.4 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)";
    let ios_body = format!(
        "{{\"context\":{{\"client\":{{\"clientName\":\"IOS\",\"clientVersion\":\"20.10.4\",\"deviceMake\":\"Apple\",\"deviceModel\":\"iPhone16,2\",\"osName\":\"iPhone\",\"osVersion\":\"18.3.2.22D82\",\"hl\":\"en\",\"gl\":\"IN\"}}}},\"videoId\":\"{}\",\"contentCheckOk\":true,\"racyCheckOk\":true}}",
        json_esc(video_id)
    );
    let raw_ios = http_post_json_with_ua(
        "https://www.youtube.com/youtubei/v1/player?prettyPrint=false",
        &ios_body,
        ios_ua,
        yt_cookie,
        10,
    );
    if !raw_ios.is_empty() {
        if let Some(st) = parse_yt_player_streams(&raw_ios, ios_ua, "ios") {
            return Some(st);
        }
    }

    if !yt_cookie.trim().is_empty() {
        let web_ua = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36";
        let web_body = format!(
            "{{\"context\":{{\"client\":{{\"clientName\":\"MWEB\",\"clientVersion\":\"2.20261201.01.00\",\"hl\":\"en\",\"gl\":\"IN\"}}}},\"videoId\":\"{}\",\"contentCheckOk\":true,\"racyCheckOk\":true}}",
            json_esc(video_id)
        );
        let raw_mweb = http_post_json_with_ua(
            "https://www.youtube.com/youtubei/v1/player?prettyPrint=false",
            &web_body,
            web_ua,
            yt_cookie,
            10,
        );
        if !raw_mweb.is_empty() {
            if let Some(st) = parse_yt_player_streams(&raw_mweb, web_ua, "mweb_authed") {
                return Some(st);
            }
        }
    }
    None
}

fn is_safe_remote_media_url(u: &str) -> bool {
    let rest = if let Some(r) = u.strip_prefix("https://") {
        r
    } else if let Some(r) = u.strip_prefix("http://") {
        r
    } else {
        return false;
    };
    let host = rest.split(['/', '?', ':']).next().unwrap_or("").to_ascii_lowercase();
    if host.is_empty()
        || host == "localhost"
        || host.starts_with("127.")
        || host.starts_with("0.")
        || host.starts_with("10.")
        || host.starts_with("169.254.")
        || host.starts_with("192.168.")
        || host.contains("[::1]")
        || host == "::1"
    {
        return false;
    }
    true
}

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
    write_resp_cookie(stream, status, ctype, body, None);
}

fn write_resp_cookie(
    stream: &mut TcpStream,
    status: &str,
    ctype: &str,
    body: &str,
    set_cookie: Option<&str>,
) {
    let bytes = body.as_bytes();
    let ck = match set_cookie {
        Some(c) if !c.is_empty() => format!("Set-Cookie: {c}\r\n"),
        _ => String::new(),
    };
    let head = format!(
        "HTTP/1.1 {status}\r\nContent-Type: {ctype}\r\n{ck}Referrer-Policy: strict-origin-when-cross-origin\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
        bytes.len()
    );
    let _ = stream.write_all(head.as_bytes());
    let _ = stream.write_all(bytes);
    let _ = stream.flush();
}

fn extract_cookie_tok(cookie_hdr: &str) -> String {
    for part in cookie_hdr.split(';') {
        if let Some((k, v)) = part.trim().split_once('=') {
            if k.trim() == "kt_tok" {
                return v.trim().to_string();
            }
        }
    }
    String::new()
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

fn safe_prefix(s: &str, max_bytes: usize) -> &str {
    let mut end = s.len().min(max_bytes);
    while end > 0 && !s.is_char_boundary(end) {
        end -= 1;
    }
    &s[..end]
}

fn safe_slice_11(s: &str) -> Option<&str> {
    if s.len() >= 11 && s.is_char_boundary(11) && is_valid_yt_id(&s[..11]) {
        Some(&s[..11])
    } else {
        None
    }
}

fn extract_json_field_after(win: &str, anchor: &str, key: &str) -> String {
    let Some(ap) = win.find(anchor) else { return String::new() };
    let sub = safe_prefix(&win[ap..], 600);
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

fn is_valid_yt_id(id: &str) -> bool {
    id.len() == 11 && id.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'_')
}

fn extract_meta_contents(win: &str) -> (String, String, String) {
    let mut ch = String::new();
    let mut views = String::new();
    let mut pub_t = String::new();
    let Some(mr) = win.find("\"metadataRows\":[") else {
        return (ch, views, pub_t);
    };
    let sub = safe_prefix(&win[mr..], 2400);
    let mut rest = sub;
    let pat = "\"content\":\"";
    let mut idx = 0usize;
    while let Some(p) = rest.find(pat) {
        let after = &rest[p + pat.len()..];
        let mut s = String::new();
        let mut esc = false;
        let mut end = 0usize;
        for (i, c) in after.char_indices() {
            if esc {
                esc = false;
                s.push(if c == 'n' { ' ' } else { c });
            } else if c == '\\' {
                esc = true;
            } else if c == '"' {
                end = i + 1;
                break;
            } else {
                s.push(c);
            }
        }
        let s_tr = s.trim().to_string();
        if !s_tr.is_empty() && s_tr != "·" && !s_tr.starts_with("http") {
            match idx {
                0 => ch = s_tr,
                1 => views = s_tr,
                2 => {
                    pub_t = s_tr;
                    break;
                }
                _ => break,
            }
            idx += 1;
        }
        if end == 0 || end >= after.len() {
            break;
        }
        rest = &after[end..];
    }
    (ch, views, pub_t)
}

fn parse_yt_renderer_cards(raw: &str, out: &mut Vec<YtCard>, pat: &str, limit: usize) {
    let mut rest = raw;
    while out.len() < limit {
        let Some(pos) = rest.find(pat) else { break };
        let after = &rest[pos + pat.len()..];
        if let Some(id) = safe_slice_11(after) {
            if !out.iter().any(|c| c.id == id) {
                let win = safe_prefix(after, 4200);
                let mut title = extract_json_field_after(win, "\"title\":", "text");
                if title.is_empty() {
                    title = extract_json_field_after(win, "\"title\":", "simpleText");
                }
                let mut channel = extract_json_field_after(win, "\"ownerText\":", "text");
                if channel.is_empty() {
                    channel = extract_json_field_after(win, "\"longBylineText\":", "text");
                }
                if channel.is_empty() {
                    channel = extract_json_field_after(win, "\"shortBylineText\":", "text");
                }
                let views = extract_json_field_after(win, "\"shortViewCountText\":", "simpleText");
                let published = extract_json_field_after(win, "\"publishedTimeText\":", "simpleText");
                let dur = extract_json_field_after(win, "\"lengthText\":", "simpleText");
                let low_t = title.to_ascii_lowercase();
                let is_short = (!dur.is_empty() && dur.starts_with("0:"))
                    || low_t.contains("#shorts")
                    || low_t.contains("#short");
                if !title.is_empty() {
                    out.push(YtCard {
                        id: id.to_string(),
                        title,
                        channel: if channel.is_empty() { "Creator".into() } else { channel },
                        views: if views.is_empty() { "Trending".into() } else { views },
                        published: if published.is_empty() { "Recent".into() } else { published },
                        dur: if dur.is_empty() { "LIVE".into() } else { dur },
                        is_short,
                    });
                }
            }
        }
        rest = after;
    }
}

fn parse_yt_lockup_cards(raw: &str, out: &mut Vec<YtCard>, limit: usize) {
    let pat = "\"lockupViewModel\":{";
    let mut rest = raw;
    while out.len() < limit {
        let Some(pos) = rest.find(pat) else { break };
        let after = &rest[pos + pat.len()..];
        let head = safe_prefix(after, 140);
        if !head.contains("collectionThumbnailViewModel") {
            let win = safe_prefix(after, 6500);
            let id = {
                let mut found = String::new();
                for id_pat in [
                    "\"animationActivationTargetId\":\"",
                    "\"watchEndpoint\":{\"videoId\":\"",
                    "\"contentId\":\"",
                    "/vi/",
                ] {
                    if let Some(ip) = win.find(id_pat) {
                        let s = &win[ip + id_pat.len()..];
                        if let Some(v) = safe_slice_11(s) {
                            found = v.to_string();
                            break;
                        }
                    }
                }
                found
            };
            if !id.is_empty() && !out.iter().any(|c| c.id == id) {
                let title = extract_json_field_after(win, "\"lockupMetadataViewModel\":", "content");
                let dur = extract_json_field_after(win, "\"thumbnailBottomOverlayViewModel\":", "text");
                let (ch, views, pub_t) = extract_meta_contents(win);
                let low_t = title.to_ascii_lowercase();
                let is_short = dur.eq_ignore_ascii_case("SHORTS")
                    || (!dur.is_empty() && dur.starts_with("0:"))
                    || low_t.contains("#shorts")
                    || low_t.contains("#short");
                if !title.is_empty() {
                    out.push(YtCard {
                        id,
                        title,
                        channel: if ch.is_empty() { "Creator".into() } else { ch },
                        views: if views.is_empty() { "Recommended".into() } else { views },
                        published: if pub_t.is_empty() { "Recent".into() } else { pub_t },
                        dur: if dur.is_empty() { "HD".into() } else { dur },
                        is_short,
                    });
                }
            }
        }
        rest = after;
    }
}

fn parse_yt_shorts_lockup_cards(raw: &str, out: &mut Vec<YtCard>, limit: usize) {
    let pat = "\"shortsLockupViewModel\":{";
    let mut rest = raw;
    while out.len() < limit {
        let Some(pos) = rest.find(pat) else { break };
        let after = &rest[pos + pat.len()..];
        let win = safe_prefix(after, 3200);
        let id = if let Some(sp) = win.find("\"shorts-shelf-item-") {
            safe_slice_11(&win[sp + 19..]).unwrap_or("").to_string()
        } else if let Some(rp) = win.find("\"reelWatchEndpoint\":{\"videoId\":\"") {
            safe_slice_11(&win[rp + 32..]).unwrap_or("").to_string()
        } else {
            String::new()
        };
        if !id.is_empty() && !out.iter().any(|c| c.id == id) {
            let acc = extract_json_field_after(win, "\"entityId\":", "accessibilityText");
            let clean = acc.split(" - play Short").next().unwrap_or(&acc).trim();
            let mut title = clean.to_string();
            let mut views = "Shorts".to_string();
            let parts: Vec<&str> = clean.rsplitn(3, ", ").collect();
            if parts.len() == 3 {
                title = parts[2].trim().to_string();
                views = parts[1].trim().to_string();
            }
            if !title.is_empty() {
                out.push(YtCard {
                    id,
                    title,
                    channel: "YouTube Shorts".into(),
                    views,
                    published: "Shorts".into(),
                    dur: "0:59".into(),
                    is_short: true,
                });
            }
        }
        rest = after;
    }
}

fn extract_continuation_token(raw: &str) -> String {
    let mut last = String::new();
    for marker in ["\"continuationItemRenderer\":{", "\"continuationItemViewModel\":{"] {
        let mut rest = raw;
        while let Some(pos) = rest.find(marker) {
            let after = &rest[pos + marker.len()..];
            let win = safe_prefix(after, 4096);
            if let Some(cp) = win.find("\"continuationCommand\":") {
                let sub = &win[cp..];
                if let Some(tp) = sub.find("\"token\":\"") {
                    let val_start = &sub[tp + 9..];
                    let mut esc = false;
                    let mut end_idx = 0usize;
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
                    if end_idx > 0 {
                        let tok = json_unescape(&val_start[..end_idx]);
                        if !tok.is_empty() {
                            last = tok;
                        }
                    }
                }
            }
            rest = after;
        }
        if !last.is_empty() {
            break;
        }
    }
    last
}

fn parse_yt_innertube_cards_and_token(raw: &str) -> (Vec<YtCard>, String) {
    let mut cards = Vec::new();
    parse_yt_renderer_cards(raw, &mut cards, "\"videoRenderer\":{\"videoId\":\"", 60);
    parse_yt_renderer_cards(raw, &mut cards, "\"gridVideoRenderer\":{\"videoId\":\"", 60);
    parse_yt_renderer_cards(raw, &mut cards, "\"compactVideoRenderer\":{\"videoId\":\"", 60);
    parse_yt_renderer_cards(raw, &mut cards, "\"playlistVideoRenderer\":{\"videoId\":\"", 60);
    parse_yt_renderer_cards(raw, &mut cards, "\"reelItemRenderer\":{\"videoId\":\"", 75);
    parse_yt_lockup_cards(raw, &mut cards, 60);
    parse_yt_shorts_lockup_cards(raw, &mut cards, 75);
    let next_token = extract_continuation_token(raw);
    (cards, next_token)
}

fn parse_yt_channel_items(raw: &str) -> Vec<String> {
    let mut chans: Vec<String> = Vec::new();
    for pat in ["\"channelRenderer\":{", "\"gridChannelRenderer\":{"] {
        let mut rest = raw;
        while chans.len() < 40 {
            let Some(pos) = rest.find(pat) else { break };
            let after = &rest[pos + pat.len()..];
            let win = safe_prefix(after, 2600);
            let mut title = extract_json_field_after(win, "\"title\":", "simpleText");
            if title.is_empty() {
                title = extract_json_field_after(win, "\"title\":", "text");
            }
            if !title.is_empty() && !chans.iter().any(|x| x.eq_ignore_ascii_case(&title)) {
                chans.push(title);
            }
            rest = after;
        }
    }
    chans
}

fn fetch_yt_account_profile_meta(cookie: &str, meta: &GoogleYtMeta) -> (String, String) {
    let ver = if meta.client_ver.is_empty() { "2.20261222.00.00" } else { meta.client_ver.as_str() };
    let body = format!(
        "{{\"context\":{{\"client\":{{\"clientName\":\"WEB\",\"clientVersion\":\"{}\",\"hl\":\"en\",\"gl\":\"IN\"}}}}}}",
        json_esc(ver)
    );
    let raw = http_post_json_authed_meta(
        "https://www.youtube.com/youtubei/v1/account/account_menu?prettyPrint=false",
        &body,
        cookie,
        meta,
        8,
    );
    if raw.is_empty() {
        return (String::new(), String::new());
    }
    let name = extract_json_field_after(&raw, "\"accountName\":", "simpleText");
    let handle = extract_json_field_after(&raw, "\"channelHandle\":", "simpleText");
    let display = if !name.is_empty() {
        name
    } else if !handle.is_empty() {
        handle
    } else {
        String::new()
    };
    let avatar = extract_json_field_after(&raw, "\"accountPhoto\":", "url");
    (display, avatar)
}

fn parse_yt_playlist_items(raw: &str) -> Vec<(String, String, String, String)> {
    let mut pls: Vec<(String, String, String, String)> = Vec::new();
    for pat in ["\"gridPlaylistRenderer\":{\"playlistId\":\"", "\"playlistRenderer\":{\"playlistId\":\""] {
        let mut rest = raw;
        while pls.len() < 32 {
            let Some(pos) = rest.find(pat) else { break };
            let after = &rest[pos + pat.len()..];
            if let Some(q) = after.find('"') {
                let id = &after[..q];
                let win = safe_prefix(after, 3200);
                let title = {
                    let s = extract_json_field_after(win, "\"title\":", "simpleText");
                    if !s.is_empty() { s } else { extract_json_field_after(win, "\"title\":", "text") }
                };
                let count = extract_json_field_after(win, "\"videoCountShortText\":", "simpleText");
                let thumb = extract_json_field_after(win, "\"thumbnails\":[", "url");
                if !id.is_empty() && !title.is_empty() && !pls.iter().any(|x| x.0 == id) {
                    pls.push((
                        id.to_string(),
                        title,
                        if count.is_empty() { "Playlist".into() } else { count },
                        thumb,
                    ));
                }
            }
            rest = after;
        }
    }
    pls
}

fn build_yt_browse_body(client_name: &str, ver: &str, meta: &GoogleYtMeta, browse_id: &str, continuation: &str) -> String {
    let vis_field = if meta.visitor.is_empty() {
        String::new()
    } else {
        format!(",\"visitorData\":\"{}\"", json_esc(&meta.visitor))
    };
    let user_obj = if meta.page_id.is_empty() {
        "{\"lockedSafetyMode\":false}".to_string()
    } else {
        format!("{{\"lockedSafetyMode\":false,\"onBehalfOfUser\":\"{}\"}}", json_esc(&meta.page_id))
    };
    let ctx = format!(
        "\"context\":{{\"client\":{{\"clientName\":\"{}\",\"clientVersion\":\"{}\",\"hl\":\"en\",\"gl\":\"IN\"{vis_field}}},\"user\":{user_obj}}}",
        json_esc(client_name),
        json_esc(ver)
    );
    if !continuation.trim().is_empty() {
        format!("{{{ctx},\"continuation\":\"{}\"}}", json_esc(continuation.trim()))
    } else {
        format!("{{{ctx},\"browseId\":\"{}\"}}", json_esc(browse_id))
    }
}

fn fetch_yt_browse_page_meta(
    cookie: &str,
    meta: &GoogleYtMeta,
    browse_id: &str,
    continuation: &str,
) -> (Vec<YtCard>, String, String) {
    let ver = if meta.client_ver.is_empty() { "2.20261222.00.00" } else { meta.client_ver.as_str() };
    let body = build_yt_browse_body("WEB", ver, meta, browse_id, continuation);
    let raw = http_post_json_authed_meta(
        "https://www.youtube.com/youtubei/v1/browse?prettyPrint=false",
        &body,
        cookie,
        meta,
        12,
    );
    let (cards, next_tok) = if !raw.is_empty() {
        parse_yt_innertube_cards_and_token(&raw)
    } else {
        (Vec::new(), String::new())
    };
    if !cards.is_empty() || !continuation.trim().is_empty() {
        return (cards, next_tok, raw);
    }
    let mbody = build_yt_browse_body("MWEB", "2.20261222.00.00", meta, browse_id, continuation);
    let mraw = http_post_json_authed_meta(
        "https://www.youtube.com/youtubei/v1/browse?prettyPrint=false",
        &mbody,
        cookie,
        meta,
        12,
    );
    if mraw.is_empty() {
        return (cards, next_tok, raw);
    }
    let (mcards, mnext) = parse_yt_innertube_cards_and_token(&mraw);
    if !mcards.is_empty() {
        (mcards, mnext, mraw)
    } else {
        (cards, next_tok, raw)
    }
}

fn select_fresh_seed(term: &str, refresh: u64, lang: &str, _genre: &str) -> String {
    const FRESH_POOL: &[&str] = &[
        "trending viral videos music tech 2026",
        "live news headlines world updates today",
        "telugu latest video songs trailer 4k",
        "stand up comedy live special full",
        "science space exploration 4k documentary",
        "hindi bollywood new hits video songs",
        "gaming walkthrough highlights 4k 60fps",
        "acoustic live sessions concert 4k",
        "cinematic travel drone 4k hdr film",
        "rust systems engineering tech conference",
        "telugu evergreen old classic songs jukebox",
        "sports highlights thrilling moments 2026",
        "movie behind the scenes vfx breakdown",
        "hollywood action trailer 4k ultra hd",
        "cooking street food world tour 4k",
        "astronomy black holes cosmos documentary",
    ];
    let tr = term.trim();
    if tr == "__fresh_home__" || (refresh > 0 && tr == "trending tech documentary music 2026") {
        let idx = (refresh as usize) % FRESH_POOL.len();
        return FRESH_POOL[idx].to_string();
    }
    if refresh > 0 && !lang.is_empty() {
        let lang_pool = [
            format!("{lang} trending latest 2026"),
            format!("{lang} evergreen classic hits songs"),
            format!("{lang} comedy scenes funny shows"),
            format!("{lang} audio jukebox full songs"),
            format!("{lang} blockbuster trailers cinema"),
        ];
        return lang_pool[(refresh as usize) % lang_pool.len()].clone();
    }
    if refresh > 0 && !tr.is_empty() {
        let tags = ["", "classic hits", "full collection", "latest", "best of"];
        let tag = tags[(refresh as usize) % tags.len()];
        if !tag.is_empty() {
            return format!("{tr} {tag}");
        }
    }
    if tr.is_empty() {
        FRESH_POOL[0].to_string()
    } else {
        tr.to_string()
    }
}

fn fetch_yt_hub_browse_cards(hub_id: &str, shorts_only: bool) -> (Vec<YtCard>, String) {
    let body = format!(
        "{{\"context\":{{\"client\":{{\"clientName\":\"WEB\",\"clientVersion\":\"2.20261222.00.00\",\"hl\":\"en\",\"gl\":\"IN\"}}}},\"browseId\":\"{}\"}}",
        json_esc(hub_id)
    );
    let raw = http_post_json_str(
        "https://www.youtube.com/youtubei/v1/browse?prettyPrint=false",
        &body,
        10,
    );
    if raw.is_empty() {
        return (Vec::new(), String::new());
    }
    let (mut cards, next_token) = parse_yt_innertube_cards_and_token(&raw);
    if shorts_only {
        let s: Vec<YtCard> = cards.iter().filter(|c| c.is_short).cloned().collect();
        if !s.is_empty() { cards = s; }
    } else {
        let normal: Vec<YtCard> = cards.iter().filter(|c| !c.is_short).cloned().collect();
        if normal.len() >= 8 { cards = normal; }
    }
    (cards, next_token)
}

fn fetch_yt_feed_page_sp(
    term: &str,
    continuation: &str,
    shorts_only: bool,
    params_sp: &str,
) -> (Vec<YtCard>, String) {
    let sp_part = if !params_sp.is_empty() && continuation.trim().is_empty() {
        format!(",\"params\":\"{}\"", json_esc(params_sp))
    } else {
        String::new()
    };
    let body = if !continuation.trim().is_empty() {
        format!(
            "{{\"context\":{{\"client\":{{\"clientName\":\"WEB\",\"clientVersion\":\"2.20261222.00.00\",\"hl\":\"en\",\"gl\":\"IN\"}}}},\"continuation\":\"{}\"}}",
            json_esc(continuation.trim())
        )
    } else {
        format!(
            "{{\"context\":{{\"client\":{{\"clientName\":\"WEB\",\"clientVersion\":\"2.20261222.00.00\",\"hl\":\"en\",\"gl\":\"IN\"}}}},\"query\":\"{}\"{sp_part}}}",
            json_esc(term)
        )
    };
    let mut raw = http_post_json_str(
        "https://www.youtube.com/youtubei/v1/search?prettyPrint=false",
        &body,
        10,
    );
    if raw.is_empty() && continuation.trim().is_empty() {
        let api_url = ["https", "://www.youtube.com/results?search_query=", &pct_enc(term)].join("");
        raw = http_get_str(&api_url, "", 8);
    }
    let (mut cards, next_token) = if !raw.is_empty() {
        parse_yt_innertube_cards_and_token(&raw)
    } else {
        (Vec::new(), String::new())
    };
    if shorts_only {
        let mut s_cards: Vec<YtCard> = cards.iter().filter(|c| c.is_short).cloned().collect();
        if s_cards.is_empty() {
            s_cards = cards;
        }
        cards = s_cards;
    } else {
        let normal: Vec<YtCard> = cards.iter().filter(|c| !c.is_short).cloned().collect();
        if normal.len() >= 8 {
            cards = normal;
        }
    }
    (cards, next_token)
}

fn fetch_yt_feed_page(
    term: &str,
    continuation: &str,
    shorts_only: bool,
) -> (Vec<YtCard>, String) {
    fetch_yt_feed_page_sp(term, continuation, shorts_only, "")
}

fn fetch_yt_next_page(video_id: &str, continuation: &str) -> (Vec<YtCard>, String) {
    let body = if !continuation.trim().is_empty() {
        format!(
            "{{\"context\":{{\"client\":{{\"clientName\":\"WEB\",\"clientVersion\":\"2.20261201.01.00\",\"hl\":\"en\",\"gl\":\"IN\"}}}},\"continuation\":\"{}\"}}",
            json_esc(continuation.trim())
        )
    } else {
        format!(
            "{{\"context\":{{\"client\":{{\"clientName\":\"WEB\",\"clientVersion\":\"2.20261201.01.00\",\"hl\":\"en\",\"gl\":\"IN\"}}}},\"videoId\":\"{}\"}}",
            json_esc(video_id.trim())
        )
    };
    let raw = http_post_json_str(
        "https://www.youtube.com/youtubei/v1/next?prettyPrint=false",
        &body,
        10,
    );
    if raw.is_empty() {
        return (Vec::new(), String::new());
    }
    let (mut cards, next_tok) = parse_yt_innertube_cards_and_token(&raw);
    cards.retain(|c| c.id != video_id);
    (cards, next_tok)
}

#[allow(dead_code)]
fn fetch_yt_feed(term: &str, shorts_only: bool, _local_port: u16) -> Vec<YtCard> {
    fetch_yt_feed_page(term, "", shorts_only).0
}

fn clean_song_query(title: &str, artist: &str) -> String {
    let base = title.split('|').next().unwrap_or(title);
    let mut cleaned = String::with_capacity(base.len());
    let mut paren = 0i32;
    let mut brack = 0i32;
    for ch in base.chars() {
        match ch {
            '(' => paren += 1,
            ')' if paren > 0 => paren -= 1,
            '[' => brack += 1,
            ']' if brack > 0 => brack -= 1,
            _ if paren == 0 && brack == 0 => cleaned.push(ch),
            _ => {}
        }
    }
    let lower = cleaned.to_ascii_lowercase();
    let mut kept = cleaned.as_str();
    for cut in [
        "full video song",
        "official video",
        "lyrical video",
        "video song",
        "audio song",
        "4k",
        "full hd",
    ] {
        if let Some(p) = lower.find(cut) {
            kept = &cleaned[..p];
            break;
        }
    }
    let t = kept.trim().trim_matches(|c: char| c == '-' || c == ':' || c == '/').trim();
    if t.is_empty() {
        title.split_whitespace().take(5).collect::<Vec<_>>().join(" ")
    } else if !artist.is_empty() && artist != "Creator" && !t.to_ascii_lowercase().contains(&artist.to_ascii_lowercase()) {
        format!("{t} {}", artist.split_whitespace().take(2).collect::<Vec<_>>().join(" "))
    } else {
        t.to_string()
    }
}

fn extract_json_raw_str(json: &str, key: &str) -> Option<String> {
    let pat = format!("\"{key}\":\"");
    let pos = json.find(&pat)?;
    let rest = &json[pos + pat.len()..];
    let mut esc = false;
    let mut end_idx = None;
    for (i, ch) in rest.char_indices() {
        if esc {
            esc = false;
        } else if ch == '\\' {
            esc = true;
        } else if ch == '"' {
            end_idx = Some(i);
            break;
        }
    }
    let raw = &rest[..end_idx?];
    let mut out = String::with_capacity(raw.len());
    let mut chars = raw.chars().peekable();
    while let Some(c) = chars.next() {
        if c == '\\' {
            match chars.next() {
                Some('n') => out.push('\n'),
                Some('r') => {}
                Some('t') => out.push(' '),
                Some('"') => out.push('"'),
                Some('\\') => out.push('\\'),
                Some('/') => out.push('/'),
                Some('u') => {
                    let hex: String = chars.by_ref().take(4).collect();
                    if let Ok(code) = u32::from_str_radix(&hex, 16) {
                        if let Some(uc) = char::from_u32(code) {
                            out.push(uc);
                        }
                    }
                }
                Some(other) => out.push(other),
                None => break,
            }
        } else {
            out.push(c);
        }
    }
    Some(out)
}

fn fetch_synced_lyrics_json(title: &str, artist: &str) -> String {
    let query = clean_song_query(title, artist);
    if query.is_empty() {
        return "{\"found\":false,\"synced\":false,\"lines\":[]}".into();
    }
    let url = [
        "https",
        "://lrclib.net/api/search?q=",
        &pct_enc(&query),
    ]
    .join("");
    let raw = http_get_str(&url, "", 6);
    if raw.trim().starts_with('[') {
        if let Some(lrc) = extract_json_raw_str(&raw, "syncedLyrics") {
            let mut items = Vec::new();
            for line in lrc.lines() {
                let tr = line.trim();
                if let Some(after_open) = tr.strip_prefix('[') {
                    if let Some((ts, txt)) = after_open.split_once(']') {
                        if let Some((mm_s, ss_s)) = ts.split_once(':') {
                            if let (Ok(mm), Ok(ss)) = (mm_s.trim().parse::<f64>(), ss_s.trim().parse::<f64>()) {
                                let clean_txt = txt.trim();
                                if !clean_txt.is_empty() {
                                    let sec = mm * 60.0 + ss;
                                    items.push(format!("{{\"sec\":{sec:.2},\"text\":\"{}\"}}", json_esc(clean_txt)));
                                }
                            }
                        }
                    }
                }
            }
            if !items.is_empty() {
                return format!("{{\"found\":true,\"synced\":true,\"query\":\"{}\",\"lines\":[{}]}}", json_esc(&query), items.join(","));
            }
        }
        if let Some(plain) = extract_json_raw_str(&raw, "plainLyrics") {
            let mut items = Vec::new();
            for (idx, line) in plain.lines().enumerate() {
                let tr = line.trim();
                if !tr.is_empty() {
                    let sec = (idx as f64) * 3.5;
                    items.push(format!("{{\"sec\":{sec:.2},\"text\":\"{}\"}}", json_esc(tr)));
                }
                if items.len() >= 80 {
                    break;
                }
            }
            if !items.is_empty() {
                return format!("{{\"found\":true,\"synced\":false,\"query\":\"{}\",\"lines\":[{}]}}", json_esc(&query), items.join(","));
            }
        }
    }
    format!("{{\"found\":false,\"synced\":false,\"query\":\"{}\",\"lines\":[]}}", json_esc(&query))
}

fn cards_to_json(cards: &[YtCard]) -> String {
    let items: Vec<String> = cards
        .iter()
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
    items.join(",")
}

fn parse_suggest_json(raw: &str) -> Vec<String> {
    let mut out = Vec::new();
    let Some((_, after_outer)) = raw.split_once('[') else { return out };
    let Some((_, after_inner)) = after_outer.split_once('[') else { return out };
    let mut in_q = false;
    let mut esc = false;
    let mut cur = String::new();
    for ch in after_inner.chars() {
        if !in_q {
            if ch == ']' {
                break;
            } else if ch == '"' {
                in_q = true;
                cur.clear();
            }
        } else if esc {
            cur.push('\\');
            cur.push(ch);
            esc = false;
        } else if ch == '\\' {
            esc = true;
        } else if ch == '"' {
            in_q = false;
            let dec = json_unescape(&cur);
            if !dec.trim().is_empty() {
                out.push(dec);
            }
        } else {
            cur.push(ch);
        }
    }
    out
}

struct TubeHub {
    ws_dir: PathBuf,
    registry: Mutex<UserRegistry>,
    guest: Arc<Mutex<TubeState>>,
    users: Mutex<BTreeMap<String, Arc<Mutex<TubeState>>>>,
}

impl TubeHub {
    fn open(ws_dir: &Path) -> Result<Self, String> {
        let guest = Arc::new(Mutex::new(TubeState::open(ws_dir)?));
        let registry = Mutex::new(UserRegistry::open(ws_dir)?);
        Ok(Self {
            ws_dir: ws_dir.to_path_buf(),
            registry,
            guest,
            users: Mutex::new(BTreeMap::new()),
        })
    }

    fn user_state(&self, username: &str) -> Arc<Mutex<TubeState>> {
        let mut map = self.users.lock().unwrap();
        if let Some(arc) = map.get(username) {
            return Arc::clone(arc);
        }
        let u_dir = self.ws_dir.join("users").join(username);
        let st = TubeState::open_user(&u_dir).unwrap_or_else(|_| {
            TubeState::open(&self.ws_dir).expect("fallback guest state")
        });
        let arc = Arc::new(Mutex::new(st));
        map.insert(username.to_string(), Arc::clone(&arc));
        arc
    }

    fn resolve(&self, token: &str) -> (Option<UserAccount>, PathBuf, Arc<Mutex<TubeState>>) {
        if !token.is_empty() {
            let acc_opt = self.registry.lock().unwrap().verify_token(token).cloned();
            if let Some(acc) = acc_opt {
                let u_dir = self.ws_dir.join("users").join(&acc.username);
                let arc = self.user_state(&acc.username);
                return (Some(acc), u_dir, arc);
            }
        }
        (None, self.ws_dir.clone(), Arc::clone(&self.guest))
    }
}

pub fn serve_http_ui(
    ws_dir: &Path,
    listen_addr: &str,
    on_listen: Option<Arc<Mutex<Option<String>>>>,
) -> Result<(), String> {
    let shutdown = Arc::new(AtomicBool::new(false));
    serve_http_ui_with_shutdown(ws_dir, listen_addr, on_listen, shutdown)
}

pub fn serve_http_ui_with_shutdown(
    ws_dir: &Path,
    listen_addr: &str,
    on_listen: Option<Arc<Mutex<Option<String>>>>,
    shutdown: Arc<AtomicBool>,
) -> Result<(), String> {
    let hub = Arc::new(TubeHub::open(ws_dir)?);
    let listener = TcpListener::bind(listen_addr)
        .map_err(|e| format!("kortube ui bind `{listen_addr}` failed: {e}"))?;
    let _ = listener.set_nonblocking(true);
    if let Ok(local) = listener.local_addr() {
        let s = local.to_string();
        if let Some(slot) = on_listen {
            *slot.lock().unwrap() = Some(s.clone());
        }
        println!("KORTUBE_UI_LISTENING {s}");
        let _ = std::io::stdout().flush();
    }

    while !shutdown.load(Ordering::SeqCst) {
        match listener.accept() {
            Ok((mut stream, _)) => {
                let sd = Arc::clone(&shutdown);
                let hub_c = Arc::clone(&hub);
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
                    let mut cookie_tok = String::new();
                    let mut hdr_tok = String::new();
                    loop {
                        let mut hdr = String::new();
                        if reader.read_line(&mut hdr).is_err() || hdr.trim().is_empty() {
                            break;
                        }
                        if let Some((k, v)) = hdr.split_once(':') {
                            let kl = k.trim();
                            let vv = v.trim();
                            if kl.eq_ignore_ascii_case("content-length") {
                                clen = vv.parse().unwrap_or(0).min(4 * 1024 * 1024);
                            } else if kl.eq_ignore_ascii_case("range") {
                                range_hdr = Some(vv.to_string());
                            } else if kl.eq_ignore_ascii_case("cookie") {
                                cookie_tok = extract_cookie_tok(vv);
                            } else if kl.eq_ignore_ascii_case("x-kortube-token") {
                                hdr_tok = vv.to_string();
                            }
                        }
                    }
                    let mut buf = vec![0u8; clen];
                    if clen > 0 {
                        let _ = reader.read_exact(&mut buf);
                    }
                    let body = String::from_utf8_lossy(&buf).to_string();
                    let req_tok = if !hdr_tok.is_empty() { hdr_tok } else { cookie_tok };
                    let (active_user, user_dir, lib) = hub_c.resolve(&req_tok);

                    if method == "GET" && path_only == "/" {
                        write_resp(
                            &mut stream,
                            "200 OK",
                            "text/html; charset=utf-8",
                            include_str!("../ui/index.html"),
                        );
                    } else if method == "GET" && path_only == "/favicon.ico" {
                        write_resp(&mut stream, "204 No Content", "image/x-icon", "");
                    } else if method == "POST" && path_only == "/api/auth/register" {
                        let f = parse_form_kv(&body);
                        let uname = f.get("username").map(|s| s.as_str()).unwrap_or("");
                        let pw = f.get("password").map(|s| s.as_str()).unwrap_or("");
                        let disp = f.get("display_name").map(|s| s.as_str()).unwrap_or("");
                        let res = hub_c.registry.lock().unwrap().register(uname, pw, disp);
                        match res {
                            Ok((acc, tok)) => {
                                let _ = hub_c.user_state(&acc.username);
                                let cookie = format!("kt_tok={tok}; Path=/; SameSite=Lax; HttpOnly");
                                let json = format!(
                                    "{{\"ok\":true,\"token\":\"{}\",\"user\":{{\"username\":\"{}\",\"display_name\":\"{}\"}}}}",
                                    json_esc(&tok),
                                    json_esc(&acc.username),
                                    json_esc(&acc.display_name)
                                );
                                write_resp_cookie(&mut stream, "200 OK", "application/json", &json, Some(&cookie));
                            }
                            Err(e) => {
                                let json = format!("{{\"ok\":false,\"error\":\"{}\"}}", json_esc(&e));
                                write_resp(&mut stream, "400 Bad Request", "application/json", &json);
                            }
                        }
                    } else if method == "POST" && path_only == "/api/auth/login" {
                        let f = parse_form_kv(&body);
                        let uname = f.get("username").map(|s| s.as_str()).unwrap_or("");
                        let pw = f.get("password").map(|s| s.as_str()).unwrap_or("");
                        let res = hub_c.registry.lock().unwrap().login(uname, pw);
                        match res {
                            Ok((acc, tok)) => {
                                let _ = hub_c.user_state(&acc.username);
                                let cookie = format!("kt_tok={tok}; Path=/; SameSite=Lax; HttpOnly");
                                let json = format!(
                                    "{{\"ok\":true,\"token\":\"{}\",\"user\":{{\"username\":\"{}\",\"display_name\":\"{}\"}}}}",
                                    json_esc(&tok),
                                    json_esc(&acc.username),
                                    json_esc(&acc.display_name)
                                );
                                write_resp_cookie(&mut stream, "200 OK", "application/json", &json, Some(&cookie));
                            }
                            Err(e) => {
                                let json = format!("{{\"ok\":false,\"error\":\"{}\"}}", json_esc(&e));
                                write_resp(&mut stream, "401 Unauthorized", "application/json", &json);
                            }
                        }
                    } else if method == "POST" && path_only == "/api/auth/logout" {
                        let cookie = "kt_tok=; Path=/; Max-Age=0; SameSite=Lax; HttpOnly";
                        write_resp_cookie(&mut stream, "200 OK", "application/json", "{\"ok\":true}", Some(cookie));
                    } else if method == "GET" && path_only == "/api/auth/me" {
                        let profiles: Vec<String> = hub_c
                            .registry
                            .lock()
                            .unwrap()
                            .users
                            .values()
                            .map(|u| {
                                format!(
                                    "{{\"username\":\"{}\",\"display_name\":\"{}\"}}",
                                    json_esc(&u.username),
                                    json_esc(&u.display_name)
                                )
                            })
                            .collect();
                        let st = lib.lock().unwrap();
                        let (lang, genre) = st.top_taste();
                        let has_hist = !st.history.is_empty()
                            || !st.lang_scores.is_empty()
                            || !st.genre_scores.is_empty()
                            || !st.subscriptions.is_empty()
                            || !st.likes.is_empty()
                            || st.playlists.iter().any(|p| !p.1.video_ids.is_empty());
                        let rec_q = if has_hist {
                            if lang.is_empty() && genre.is_empty() && !st.subscriptions.is_empty() {
                                st.subscriptions.last().cloned().unwrap_or_default()
                            } else {
                                build_recommendation_query(&lang, &genre, "home")
                            }
                        } else {
                            String::new()
                        };
                        let chips: Vec<String> = taste_suggestion_chips(&lang, &genre)
                            .into_iter()
                            .map(|c| format!("\"{}\"", json_esc(&c)))
                            .collect();
                        let rqs: Vec<String> = st
                            .recent_queries
                            .iter()
                            .rev()
                            .take(8)
                            .map(|q| format!("\"{}\"", json_esc(q)))
                            .collect();
                        let user_json = match &active_user {
                            Some(u) => format!(
                                "{{\"username\":\"{}\",\"display_name\":\"{}\"}}",
                                json_esc(&u.username),
                                json_esc(&u.display_name)
                            ),
                            None => "null".into(),
                        };
                        let out = format!(
                            "{{\"signed_in\":{},\"user\":{},\"profiles\":[{}],\"taste\":{{\"lang\":\"{}\",\"genre\":\"{}\",\"has_history\":{},\"recommended_query\":\"{}\",\"chips\":[{}],\"recent_queries\":[{}]}}}}",
                            active_user.is_some(),
                            user_json,
                            profiles.join(","),
                            json_esc(&lang),
                            json_esc(&genre),
                            has_hist,
                            json_esc(&rec_q),
                            chips.join(","),
                            rqs.join(",")
                        );
                        write_resp(&mut stream, "200 OK", "application/json", &out);
                    } else if method == "GET" && path_only == "/api/recommendations" {
                        let qm = parse_form_kv(query_str);
                        let mode = qm.get("mode").map(|s| s.as_str()).unwrap_or("home");
                        let seed_title = qm.get("seed_title").map(|s| s.as_str()).unwrap_or("");
                        let seed_channel = qm.get("seed_channel").map(|s| s.as_str()).unwrap_or("");
                        let seed_query = qm.get("seed_query").map(|s| s.as_str()).unwrap_or("");
                        let cont_early = qm.get("continuation").map(|s| s.trim()).unwrap_or("");
                        let yt_cookie = fs::read_to_string(user_dir.join("yt_google_cookie.txt"))
                            .unwrap_or_default()
                            .trim()
                            .to_string();
                        if !yt_cookie.is_empty() && mode == "home" && seed_title.trim().is_empty() && seed_query.trim().is_empty() {
                            let meta = load_google_yt_meta(&user_dir);
                            let (gcards, gnext, _) = fetch_yt_browse_page_meta(&yt_cookie, &meta, "FEwhat_to_watch", cont_early);
                            if !gcards.is_empty() {
                                let (tl, tg) = lib.lock().unwrap().top_taste();
                                let chips: Vec<String> = taste_suggestion_chips(&tl, &tg)
                                    .into_iter()
                                    .map(|c| format!("\"{}\"", json_esc(&c)))
                                    .collect();
                                let out = format!(
                                    "{{\"personalized\":true,\"source\":\"google_youtube\",\"lang\":\"{}\",\"genre\":\"{}\",\"query\":\"google_home\",\"next_token\":\"{}\",\"chips\":[{}],\"items\":[{}]}}",
                                    json_esc(&tl),
                                    json_esc(&tg),
                                    json_esc(&gnext),
                                    chips.join(","),
                                    cards_to_json(&gcards)
                                );
                                write_resp(&mut stream, "200 OK", "application/json", &out);
                                return;
                            }
                        }
                        let seed_taste = extract_taste_signals(seed_title, seed_channel, seed_query);
                        let (top_lang, top_genre, has_hist, subs_snap) = {
                            let st = lib.lock().unwrap();
                            let (l, g) = st.top_taste();
                            let hh = !st.history.is_empty()
                                || !st.lang_scores.is_empty()
                                || !st.genre_scores.is_empty()
                                || !st.subscriptions.is_empty()
                                || !st.likes.is_empty()
                                || st.playlists.iter().any(|p| !p.1.video_ids.is_empty());
                            (l, g, hh, st.subscriptions.clone())
                        };
                        let eff_lang = if !seed_taste.0.is_empty() {
                            seed_taste.0.clone()
                        } else {
                            top_lang.clone()
                        };
                        let eff_genre = if !seed_taste.1.is_empty() {
                            seed_taste.1.clone()
                        } else {
                            top_genre.clone()
                        };
                        let has_seed = !seed_title.trim().is_empty() || !seed_query.trim().is_empty();
                        if !has_hist && !has_seed {
                            let chips: Vec<String> = taste_suggestion_chips("", "")
                                .into_iter()
                                .map(|c| format!("\"{}\"", json_esc(&c)))
                                .collect();
                            let out = format!(
                                "{{\"personalized\":false,\"lang\":\"\",\"genre\":\"\",\"query\":\"\",\"chips\":[{}],\"items\":[]}}",
                                chips.join(",")
                            );
                            write_resp(&mut stream, "200 OK", "application/json", &out);
                            return;
                        }
                        let cont = qm.get("continuation").map(|s| s.trim()).unwrap_or("");
                        let refresh_num: u64 = qm.get("refresh").and_then(|s| s.parse().ok()).unwrap_or(0);
                        let base_q = if eff_lang.is_empty() && eff_genre.is_empty() && !seed_query.trim().is_empty() {
                            seed_query.trim().to_string()
                        } else if eff_lang.is_empty() && eff_genre.is_empty() && !seed_title.trim().is_empty() {
                            seed_title.split_whitespace().take(4).collect::<Vec<_>>().join(" ")
                        } else if eff_lang.is_empty() && eff_genre.is_empty() && !subs_snap.is_empty() {
                            subs_snap[(refresh_num as usize) % subs_snap.len()].clone()
                        } else {
                            build_recommendation_query(&eff_lang, &eff_genre, mode)
                        };
                        let rec_q = if cont.is_empty() && refresh_num > 0 {
                            select_fresh_seed(&base_q, refresh_num, &eff_lang, &eff_genre)
                        } else {
                            base_q
                        };
                        let sp_rec = if cont.is_empty() && refresh_num % 2 == 1 { "EgIIAw%3D%3D" } else { "" };
                        let (mut cards, next_token) = fetch_yt_feed_page_sp(&rec_q, cont, false, sp_rec);
                        if cont.is_empty() && mode == "home" && !subs_snap.is_empty() && seed_title.trim().is_empty() {
                            let sub_ch = &subs_snap[(refresh_num as usize) % subs_snap.len()];
                            let (sub_cards, _) = fetch_yt_feed_page_sp(sub_ch, "", false, "CAI%3D");
                            for sc in sub_cards.into_iter().take(6).rev() {
                                if !cards.iter().any(|x| x.id == sc.id) {
                                    cards.insert(0, sc);
                                }
                            }
                        }
                        if cont.is_empty() && subs_snap.is_empty() {
                            cards.sort_by_key(|c| {
                                let (cl, cg) = extract_taste_signals(&c.title, &c.channel, "");
                                let mut sc = 0i32;
                                if !eff_lang.is_empty() && cl == eff_lang {
                                    sc += 4;
                                } else if !top_lang.is_empty() && cl == top_lang {
                                    sc += 2;
                                }
                                if !eff_genre.is_empty() && cg == eff_genre {
                                    sc += 3;
                                } else if !top_genre.is_empty() && cg == top_genre {
                                    sc += 1;
                                }
                                std::cmp::Reverse(sc)
                            });
                        }
                        let chips: Vec<String> = taste_suggestion_chips(&eff_lang, &eff_genre)
                            .into_iter()
                            .map(|c| format!("\"{}\"", json_esc(&c)))
                            .collect();
                        let out = format!(
                            "{{\"personalized\":true,\"lang\":\"{}\",\"genre\":\"{}\",\"query\":\"{}\",\"next_token\":\"{}\",\"chips\":[{}],\"items\":[{}]}}",
                            json_esc(&eff_lang),
                            json_esc(&eff_genre),
                            json_esc(&rec_q),
                            json_esc(&next_token),
                            chips.join(","),
                            cards_to_json(&cards)
                        );
                        write_resp(&mut stream, "200 OK", "application/json", &out);
                    } else if method == "GET" && path_only == "/api/suggestions" {
                        let qm = parse_form_kv(query_str);
                        let q = qm.get("q").map(|s| s.trim()).unwrap_or("");
                        let (top_lang, top_genre, recent) = {
                            let st = lib.lock().unwrap();
                            let (l, g) = st.top_taste();
                            (l, g, st.recent_queries.clone())
                        };
                        let mut suggestions: Vec<String> = Vec::new();
                        let mut push_unique = |s: String| {
                            let t = s.trim().to_string();
                            if !t.is_empty()
                                && !suggestions.iter().any(|x| x.eq_ignore_ascii_case(&t))
                            {
                                suggestions.push(t);
                            }
                        };
                        let ql = q.to_ascii_lowercase();
                        for rq in recent.iter().rev() {
                            if ql.is_empty() || rq.to_ascii_lowercase().contains(&ql) {
                                push_unique(rq.clone());
                            }
                        }
                        if !q.is_empty() && !top_lang.is_empty() && !ql.contains(&top_lang) {
                            push_unique(format!("{top_lang} {q}"));
                        }
                        for ch in taste_suggestion_chips(&top_lang, &top_genre) {
                            if ql.is_empty() || ch.to_ascii_lowercase().contains(&ql) {
                                push_unique(ch);
                            }
                        }
                        let suggest_q = if !q.is_empty() {
                            if !top_lang.is_empty() && q.len() >= 2 && !ql.contains(&top_lang) {
                                format!("{top_lang} {q}")
                            } else {
                                q.to_string()
                            }
                        } else if !top_lang.is_empty() {
                            build_recommendation_query(&top_lang, &top_genre, "home")
                        } else {
                            String::new()
                        };
                        if !suggest_q.is_empty() {
                            let surl = [
                                "https",
                                "://suggestqueries.google.com/complete/search?client=firefox&ds=yt&q=",
                                &pct_enc(&suggest_q),
                            ]
                            .join("");
                            let raw_sug = http_get_str(&surl, "", 4);
                            if !raw_sug.is_empty() {
                                for item in parse_suggest_json(&raw_sug) {
                                    push_unique(item);
                                }
                            }
                        }
                        suggestions.truncate(10);
                        let sj: Vec<String> = suggestions
                            .iter()
                            .map(|s| format!("\"{}\"", json_esc(s)))
                            .collect();
                        let out = format!(
                            "{{\"query\":\"{}\",\"lang\":\"{}\",\"genre\":\"{}\",\"suggestions\":[{}]}}",
                            json_esc(q),
                            json_esc(&top_lang),
                            json_esc(&top_genre),
                            sj.join(",")
                        );
                        write_resp(&mut stream, "200 OK", "application/json", &out);
                    } else if method == "GET" && path_only == "/api/state" {
                        let st = lib.lock().unwrap();
                        let (top_lang, top_genre) = st.top_taste();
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
                        let user_json = match &active_user {
                            Some(u) => format!(
                                "{{\"username\":\"{}\",\"display_name\":\"{}\"}}",
                                json_esc(&u.username),
                                json_esc(&u.display_name)
                            ),
                            None => "null".into(),
                        };
                        let out = format!(
                            "{{\"seq\":{},\"head\":\"{}\",\"signed_in\":{},\"user\":{},\"top_lang\":\"{}\",\"top_genre\":\"{}\",\"videos\":[{}],\"subscriptions\":[{}],\"likes\":{{{}}},\"playlists\":[{}],\"comments\":{{{}}},\"history\":[{}]}}",
                            st.seq,
                            &st.head_hash[..12],
                            active_user.is_some(),
                            user_json,
                            json_esc(&top_lang),
                            json_esc(&top_genre),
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
                        let vpath = {
                            let p = lib.lock().unwrap().videos.get(&id).map(|v| v.path.clone());
                            if p.is_some() {
                                p
                            } else {
                                hub_c.guest.lock().unwrap().videos.get(&id).map(|v| v.path.clone())
                            }
                        };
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
                        } else if low.ends_with(".m4a") {
                            "audio/mp4"
                        } else if low.ends_with(".mp3") {
                            "audio/mpeg"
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
                        let def_author = active_user
                            .as_ref()
                            .map(|u| u.display_name.as_str())
                            .unwrap_or("Viewer");
                        let author = f.get("author").map(|s| s.as_str()).filter(|s| !s.trim().is_empty()).unwrap_or(def_author);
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
                        let q_hint = f.get("query").map(|s| s.as_str()).unwrap_or("");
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
                        if !q_hint.trim().is_empty() {
                            st.record_taste(title, ch, q_hint, 3);
                        }
                        write_resp(&mut stream, "200 OK", "text/plain", "OK");
                    } else if method == "GET" && path_only == "/api/yt/feed" {
                        let qm = parse_form_kv(query_str);
                        let term = qm.get("q").map(|s| s.as_str()).unwrap_or("__fresh_home__");
                        let cont = qm.get("continuation").map(|s| s.trim()).unwrap_or("");
                        let shorts_only = qm.get("shorts").map(|s| s.as_str()) == Some("1");
                        let raw_refresh = qm.get("refresh").map(|s| s.as_str()).unwrap_or("");
                        let refresh_num: u64 = if raw_refresh == "auto" || (raw_refresh.is_empty() && term == "__fresh_home__") {
                            std::time::SystemTime::now()
                                .duration_since(std::time::UNIX_EPOCH)
                                .map(|d| ((d.as_millis() as u64) / 1000) % 10007 + 1)
                                .unwrap_or(1)
                        } else {
                            raw_refresh.parse().unwrap_or(0)
                        };
                        let track = qm.get("track").map(|s| s.as_str()) == Some("1");
                        if term == "__fresh_home__" && !shorts_only {
                            let yt_cookie = fs::read_to_string(user_dir.join("yt_google_cookie.txt"))
                                .unwrap_or_default()
                                .trim()
                                .to_string();
                            if !yt_cookie.is_empty() {
                                let meta = load_google_yt_meta(&user_dir);
                                let (gcards, gnext, _) = fetch_yt_browse_page_meta(&yt_cookie, &meta, "FEwhat_to_watch", cont);
                                if !gcards.is_empty() {
                                    write_resp(
                                        &mut stream,
                                        "200 OK",
                                        "application/json",
                                        &format!(
                                            "{{\"query\":\"google_home\",\"source\":\"google_youtube\",\"next_token\":\"{}\",\"items\":[{}]}}",
                                            json_esc(&gnext),
                                            cards_to_json(&gcards)
                                        ),
                                    );
                                    return;
                                }
                            }
                            if cont.is_empty() && refresh_num > 0 && refresh_num % 4 == 0 {
                                const LIVE_HUBS: &[&str] = &[
                                    "UC4R8DWoMoI7CAwX8_LjQHig",
                                    "UCOpNcN46UbXVtpKMrmU4Abg",
                                    "UCYfdidRxbB8Qhf0Nx7ioOYw",
                                    "UCEgdi0XIXXZ-qJOFPf4JSKw",
                                ];
                                let hub_id = LIVE_HUBS[((refresh_num / 4) as usize) % LIVE_HUBS.len()];
                                let (mut hcards, hnext) = fetch_yt_hub_browse_cards(hub_id, false);
                                if !hcards.is_empty() {
                                    let rot = (refresh_num as usize) % hcards.len();
                                    hcards.rotate_left(rot);
                                    write_resp(
                                        &mut stream,
                                        "200 OK",
                                        "application/json",
                                        &format!(
                                            "{{\"query\":\"youtube_live_hub\",\"source\":\"youtube_browse\",\"next_token\":\"{}\",\"items\":[{}]}}",
                                            json_esc(&hnext),
                                            cards_to_json(&hcards)
                                        ),
                                    );
                                    return;
                                }
                            }
                        }
                        let eff_term = if cont.is_empty() {
                            select_fresh_seed(term, refresh_num, "", "")
                        } else {
                            term.to_string()
                        };
                        if track && cont.is_empty() && !eff_term.trim().is_empty() {
                            lib.lock().unwrap().record_taste("", "", &eff_term, 2);
                        }
                        let sp = if cont.is_empty() && term == "__fresh_home__" && !shorts_only {
                            const SP_POOL: &[&str] = &["EgIIAw%3D%3D", "CAI%3D", "", "EgIIAg%3D%3D"];
                            SP_POOL[(refresh_num as usize) % SP_POOL.len()]
                        } else {
                            ""
                        };
                        let (mut verified, next_token) = fetch_yt_feed_page_sp(&eff_term, cont, shorts_only, sp);
                        if cont.is_empty() && !verified.is_empty() && refresh_num > 0 && term == "__fresh_home__" {
                            let rot = (refresh_num as usize) % verified.len();
                            verified.rotate_left(rot);
                        }
                        write_resp(
                            &mut stream,
                            "200 OK",
                            "application/json",
                            &format!(
                                "{{\"query\":\"{}\",\"next_token\":\"{}\",\"items\":[{}]}}",
                                json_esc(&eff_term),
                                json_esc(&next_token),
                                cards_to_json(&verified)
                            ),
                        );
                    } else if method == "GET" && path_only == "/api/yt/next" {
                        let qm = parse_form_kv(query_str);
                        let vid = qm.get("v").map(|s| s.trim()).unwrap_or("");
                        let cont = qm.get("continuation").map(|s| s.trim()).unwrap_or("");
                        let (items, next_token) = fetch_yt_next_page(vid, cont);
                        write_resp(
                            &mut stream,
                            "200 OK",
                            "application/json",
                            &format!(
                                "{{\"next_token\":\"{}\",\"items\":[{}]}}",
                                json_esc(&next_token),
                                cards_to_json(&items)
                            ),
                        );
                    } else if method == "GET" && path_only == "/api/yt/google_status" {
                        let c = fs::read_to_string(user_dir.join("yt_google_cookie.txt"))
                            .unwrap_or_default();
                        let clean = sanitize_cookie_header(&c);
                        let has_sap = extract_sapisid(&clean).is_some();
                        let nm = fs::read_to_string(user_dir.join("yt_google_name.txt"))
                            .unwrap_or_default()
                            .trim()
                            .to_string();
                        let connected = !clean.is_empty() && has_sap;
                        write_resp(
                            &mut stream,
                            "200 OK",
                            "application/json",
                            &format!(
                                "{{\"connected\":{},\"has_sapisid\":{},\"account_name\":\"{}\"}}",
                                connected,
                                has_sap,
                                json_esc(if nm.is_empty() && connected { "Google YouTube Account" } else { &nm })
                            ),
                        );
                    } else if method == "POST" && path_only == "/api/yt/google_auth" {
                        let trim_b = body.trim();
                        let (cookie_val, hint_name, page_id, auth_user, client_ver, visitor) = if trim_b.starts_with('{') {
                            let fake = format!("\"root\":{trim_b}");
                            (
                                extract_json_field_after(&fake, "\"root\":", "cookie"),
                                extract_json_field_after(&fake, "\"root\":", "name"),
                                extract_json_field_after(&fake, "\"root\":", "page_id"),
                                extract_json_field_after(&fake, "\"root\":", "auth_user"),
                                extract_json_field_after(&fake, "\"root\":", "client_version"),
                                extract_json_field_after(&fake, "\"root\":", "visitor_data"),
                            )
                        } else {
                            let f = parse_form_kv(&body);
                            (
                                f.get("cookie").cloned().unwrap_or_default(),
                                f.get("name").cloned().unwrap_or_default(),
                                f.get("page_id").cloned().unwrap_or_default(),
                                f.get("auth_user").cloned().unwrap_or_default(),
                                f.get("client_version").cloned().unwrap_or_default(),
                                f.get("visitor_data").cloned().unwrap_or_default(),
                            )
                        };
                        let clean_cookie = sanitize_cookie_header(&cookie_val);
                        if extract_sapisid(&clean_cookie).is_none() {
                            write_resp(
                                &mut stream,
                                "400 Bad Request",
                                "application/json",
                                "{\"ok\":false,\"error\":\"Cookie must include YouTube SAPISID or __Secure-3PAPISID\"}",
                            );
                            return;
                        }
                        let _ = fs::create_dir_all(&user_dir);
                        let _ = fs::write(user_dir.join("yt_google_cookie.txt"), clean_cookie.as_bytes());
                        let _ = fs::write(user_dir.join("yt_google_page_id.txt"), page_id.trim().as_bytes());
                        let _ = fs::write(user_dir.join("yt_google_auth_user.txt"), if auth_user.trim().is_empty() { b"0" as &[u8] } else { auth_user.trim().as_bytes() });
                        let _ = fs::write(user_dir.join("yt_google_client_ver.txt"), client_ver.trim().as_bytes());
                        let _ = fs::write(user_dir.join("yt_google_visitor.txt"), visitor.trim().as_bytes());
                        let meta = load_google_yt_meta(&user_dir);
                        let (acct_name, avatar) = fetch_yt_account_profile_meta(&clean_cookie, &meta);
                        let verified_live = !acct_name.is_empty();
                        let final_name = if !acct_name.is_empty() {
                            acct_name
                        } else if !hint_name.trim().is_empty() {
                            hint_name.trim().to_string()
                        } else {
                            "Google YouTube Account".into()
                        };
                        let _ = fs::write(user_dir.join("yt_google_name.txt"), final_name.as_bytes());
                        write_resp(
                            &mut stream,
                            "200 OK",
                            "application/json",
                            &format!(
                                "{{\"ok\":true,\"connected\":true,\"verified_live\":{},\"account_name\":\"{}\",\"avatar\":\"{}\"}}",
                                verified_live,
                                json_esc(&final_name),
                                json_esc(&avatar)
                            ),
                        );
                    } else if (method == "DELETE" && path_only == "/api/yt/google_auth")
                        || (method == "POST" && path_only == "/api/yt/google_logout")
                    {
                        for fnm in [
                            "yt_google_cookie.txt",
                            "yt_google_name.txt",
                            "yt_google_page_id.txt",
                            "yt_google_auth_user.txt",
                            "yt_google_client_ver.txt",
                            "yt_google_visitor.txt",
                        ] {
                            let _ = fs::remove_file(user_dir.join(fnm));
                        }
                        write_resp(&mut stream, "200 OK", "application/json", "{\"ok\":true,\"connected\":false}");
                    } else if method == "GET" && path_only == "/api/yt/google_feed" {
                        let qm = parse_form_kv(query_str);
                        let tab = qm.get("tab").map(|s| s.as_str()).unwrap_or("home");
                        let cont = qm.get("continuation").map(|s| s.trim()).unwrap_or("");
                        let pl_id = qm.get("id").map(|s| s.trim()).unwrap_or("");
                        let browse_id = match tab {
                            "subs" | "subscriptions" => "FEsubscriptions".to_string(),
                            "channels" => "FEchannels".to_string(),
                            "library" | "playlists" => "FElibrary".to_string(),
                            "history" => "FEhistory".to_string(),
                            "liked" | "likes" => "VLLL".to_string(),
                            "playlist" if !pl_id.is_empty() => {
                                if pl_id.starts_with("VL") || pl_id.starts_with("LL") {
                                    pl_id.to_string()
                                } else {
                                    format!("VL{pl_id}")
                                }
                            }
                            _ => "FEwhat_to_watch".to_string(),
                        };
                        let c = fs::read_to_string(user_dir.join("yt_google_cookie.txt"))
                            .unwrap_or_default();
                        let clean = sanitize_cookie_header(&c);
                        if clean.is_empty() || extract_sapisid(&clean).is_none() {
                            write_resp(
                                &mut stream,
                                "200 OK",
                                "application/json",
                                &format!("{{\"connected\":false,\"tab\":\"{}\",\"next_token\":\"\",\"items\":[],\"playlists\":[],\"channels\":[]}}", json_esc(tab)),
                            );
                            return;
                        }
                        let meta = load_google_yt_meta(&user_dir);
                        let (mut items, next_tok, raw_resp) = fetch_yt_browse_page_meta(&clean, &meta, &browse_id, cont);
                        let mut channels: Vec<String> = Vec::new();
                        if browse_id == "FEsubscriptions" && cont.is_empty() {
                            let (_, _, ch_raw) = fetch_yt_browse_page_meta(&clean, &meta, "FEchannels", "");
                            channels = parse_yt_channel_items(&ch_raw);
                            if items.is_empty() && !channels.is_empty() {
                                for ch_name in channels.iter().take(3) {
                                    let (ch_vids, _) = fetch_yt_feed_page_sp(ch_name, "", false, "CAI%3D");
                                    for cv in ch_vids.into_iter().take(5) {
                                        if !items.iter().any(|x| x.id == cv.id) {
                                            items.push(cv);
                                        }
                                    }
                                }
                            }
                        }
                        let pls = if browse_id == "FElibrary" {
                            parse_yt_playlist_items(&raw_resp)
                        } else {
                            Vec::new()
                        };
                        let pls_json: Vec<String> = pls
                            .iter()
                            .map(|(pid, title, count, thumb)| {
                                format!(
                                    "{{\"id\":\"{}\",\"title\":\"{}\",\"count\":\"{}\",\"thumb\":\"{}\"}}",
                                    json_esc(pid),
                                    json_esc(title),
                                    json_esc(count),
                                    json_esc(thumb)
                                )
                            })
                            .collect();
                        let ch_json: Vec<String> = channels
                            .iter()
                            .map(|cn| format!("\"{}\"", json_esc(cn)))
                            .collect();
                        write_resp(
                            &mut stream,
                            "200 OK",
                            "application/json",
                            &format!(
                                "{{\"connected\":true,\"tab\":\"{}\",\"next_token\":\"{}\",\"items\":[{}],\"playlists\":[{}],\"channels\":[{}]}}",
                                json_esc(tab),
                                json_esc(&next_tok),
                                cards_to_json(&items),
                                pls_json.join(","),
                                ch_json.join(",")
                            ),
                        );
                    } else if method == "GET" && path_only == "/api/yt/stream" {
                        let qm = parse_form_kv(query_str);
                        let vid = qm.get("v").map(|s| s.trim()).unwrap_or("");
                        if !is_valid_yt_id(vid) {
                            write_resp(&mut stream, "400 Bad Request", "application/json", "{\"ok\":false,\"fallback\":\"embed\"}");
                            return;
                        }
                        let yt_cookie = fs::read_to_string(user_dir.join("yt_google_cookie.txt"))
                            .unwrap_or_default()
                            .trim()
                            .to_string();
                        match fetch_yt_direct_stream(vid, &yt_cookie) {
                            Some(st) => {
                                let out = format!(
                                    "{{\"ok\":true,\"video_id\":\"{}\",\"url\":\"{}\",\"audio_url\":\"{}\",\"hls_url\":\"{}\",\"quality\":\"{}\",\"ua\":\"{}\",\"duration_ms\":\"{}\",\"source\":\"{}\"}}",
                                    json_esc(vid),
                                    json_esc(&st.url),
                                    json_esc(&st.audio_url),
                                    json_esc(&st.hls_url),
                                    json_esc(&st.quality),
                                    json_esc(&st.ua),
                                    json_esc(&st.duration_ms),
                                    json_esc(&st.source)
                                );
                                write_resp(&mut stream, "200 OK", "application/json", &out);
                            }
                            None => {
                                write_resp(
                                    &mut stream,
                                    "200 OK",
                                    "application/json",
                                    &format!("{{\"ok\":false,\"fallback\":\"embed\",\"video_id\":\"{}\",\"url\":\"\"}}", json_esc(vid)),
                                );
                            }
                        }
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
                        let json = http_get_str(&api_url, "", 10);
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
                        let txt = http_get_str(&api_url, "", 10);
                        let mut mp4_name = String::new();
                        if !txt.is_empty() {
                            let mut rest = txt.as_str();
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
                    } else if method == "GET" && path_only == "/api/lyrics" {
                        let qm = parse_form_kv(query_str);
                        let title = qm.get("title").map(|s| s.as_str()).unwrap_or("");
                        let artist = qm.get("artist").map(|s| s.as_str()).unwrap_or("");
                        let out = fetch_synced_lyrics_json(title, artist);
                        write_resp(&mut stream, "200 OK", "application/json", &out);
                    } else if method == "GET" && path_only == "/api/music/home" {
                        let qm = parse_form_kv(query_str);
                        let refresh_num: u64 = qm.get("refresh").and_then(|s| s.parse().ok()).unwrap_or(0);
                        let (top_lang, _) = lib.lock().unwrap().top_taste();
                        let reg_lang = if top_lang.is_empty() { "telugu" } else { top_lang.as_str() };
                        let quick_q = select_fresh_seed(&format!("{reg_lang} hit video songs 2026"), refresh_num, reg_lang, "video songs");
                        let audio_q = format!("{reg_lang} audio songs jukebox lofi classics");
                        let live_q = "official music album live session 4k 2026";
                        let h1 = std::thread::spawn(move || fetch_yt_feed_page(&quick_q, "", false));
                        let h2 = std::thread::spawn(move || fetch_yt_feed_page(&audio_q, "", false));
                        let h3 = std::thread::spawn(move || fetch_yt_feed_page(live_q, "", false));
                        let (quick, next_tok) = h1.join().unwrap_or_default();
                        let (audio, _) = h2.join().unwrap_or_default();
                        let (live, _) = h3.join().unwrap_or_default();
                        let out = format!(
                            "{{\"lang\":\"{}\",\"next_token\":\"{}\",\"quick_picks\":[{}],\"audio_tracks\":[{}],\"albums_live\":[{}]}}",
                            json_esc(reg_lang),
                            json_esc(&next_tok),
                            cards_to_json(&quick),
                            cards_to_json(&audio),
                            cards_to_json(&live)
                        );
                        write_resp(&mut stream, "200 OK", "application/json", &out);
                    } else if method == "POST" && path_only == "/api/download" {
                        let f = parse_form_kv(&body);
                        let url = f.get("url").map(|s| s.trim()).unwrap_or("");
                        let title = f.get("title").map(|s| s.trim()).filter(|s| !s.is_empty()).unwrap_or("KorTube Download");
                        let channel = f.get("channel").map(|s| s.trim()).filter(|s| !s.is_empty()).unwrap_or("Offline Library");
                        let mtype = if f.get("media_type").map(|s| s.as_str()) == Some("audio") {
                            "audio"
                        } else {
                            "video"
                        };
                        if !is_safe_remote_media_url(url) {
                            write_resp(&mut stream, "400 Bad Request", "application/json", "{\"ok\":false,\"error\":\"Invalid or unsafe media URL\"}");
                            return;
                        }
                        let bytes = match http_get_bytes(url, "", 25) {
                            Some(b) if !b.is_empty() && b.len() <= 64 * 1024 * 1024 => b,
                            Some(_) => {
                                write_resp(&mut stream, "413 Payload Too Large", "application/json", "{\"ok\":false,\"error\":\"File exceeds 64MB offline cap\"}");
                                return;
                            }
                            None => {
                                write_resp(&mut stream, "502 Bad Gateway", "application/json", "{\"ok\":false,\"error\":\"Failed to download remote media\"}");
                                return;
                            }
                        };
                        let folder = if mtype == "audio" { "Downloads Audio" } else { "Downloads Video" };
                        let ext = if mtype == "audio" {
                            if url.to_ascii_lowercase().contains(".mp3") { "mp3" } else { "m4a" }
                        } else if url.to_ascii_lowercase().contains(".webm") {
                            "webm"
                        } else {
                            "mp4"
                        };
                        let safe_name: String = title
                            .chars()
                            .map(|c| if c.is_ascii_alphanumeric() || c == '-' || c == '_' { c } else { '_' })
                            .take(48)
                            .collect();
                        let dl_dir = user_dir.join("downloads").join(mtype);
                        let _ = fs::create_dir_all(&dl_dir);
                        let ts = std::time::SystemTime::now()
                            .duration_since(std::time::UNIX_EPOCH)
                            .map(|d| d.as_secs())
                            .unwrap_or(1);
                        let dest = dl_dir.join(format!("{safe_name}_{ts}.{ext}"));
                        if fs::write(&dest, &bytes).is_err() {
                            write_resp(&mut stream, "500 Internal Server Error", "application/json", "{\"ok\":false,\"error\":\"Failed writing offline file\"}");
                            return;
                        }
                        let dest_str = dest.to_string_lossy().to_string();
                        let codec = if mtype == "audio" { "AUDIO DL" } else { "MP4 DL" };
                        let sz = bytes.len() as u64;
                        let mut st = lib.lock().unwrap();
                        let rcpt = format!("mldsa65:dl-{ts}");
                        let _ = st.append_op(
                            "SCAN",
                            &[
                                title.to_string(),
                                channel.to_string(),
                                folder.to_string(),
                                sz.to_string(),
                                "0".into(),
                                dest_str.clone(),
                                codec.to_string(),
                                rcpt,
                            ],
                        );
                        let loc_id = st.videos.keys().last().copied().unwrap_or(1);
                        let json = format!(
                            "{{\"ok\":true,\"id\":\"loc-{loc_id}\",\"folder\":\"{}\",\"size_bytes\":{sz},\"media_type\":\"{mtype}\"}}",
                            json_esc(folder)
                        );
                        write_resp(&mut stream, "200 OK", "application/json", &json);
                    } else if method == "GET" && path_only == "/api/ui_state" {
                        let sf = user_dir.join("ui_state.json");
                        let txt = fs::read_to_string(&sf).unwrap_or_else(|_| "{}".into());
                        let clean = if txt.trim().starts_with('{') { txt } else { "{}".into() };
                        write_resp(&mut stream, "200 OK", "application/json", &clean);
                    } else if method == "POST" && path_only == "/api/ui_state" {
                        let _ = fs::create_dir_all(&user_dir);
                        let f = parse_form_kv(&body);
                        let raw = f.get("data").map(|s| s.as_str()).unwrap_or(&body);
                        if raw.trim().starts_with('{') {
                            let _ = fs::write(user_dir.join("ui_state.json"), raw.trim().as_bytes());
                        }
                        write_resp(&mut stream, "200 OK", "text/plain", "OK");
                    } else if method == "GET" && path_only == "/api/native/status" {
                        let is_and = NATIVE_ANDROID_MODE.load(Ordering::SeqCst);
                        write_resp(
                            &mut stream,
                            "200 OK",
                            "application/json",
                            &format!("{{\"native\":true,\"android\":{is_and},\"rust_so\":{is_and}}}"),
                        );
                    } else if method == "GET" && path_only == "/api/verify" {
                        match verify_wal_ledger(&user_dir) {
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
