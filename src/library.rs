#![allow(dead_code)]
use crate::pqc::{mldsa65_keygen_internal, mldsa65_sign_ctx, MLDSA65_SK_BYTES};
use crate::security::{aead_seal, hex_encode, sha256};
use std::collections::BTreeMap;
use std::fs::{self, File, OpenOptions};
use std::io::{Read, Write};
use std::path::Path;

#[derive(Clone, Debug)]
pub struct LocalVideo {
    pub id: u64,
    pub title: String,
    pub channel: String,
    pub folder: String,
    pub path: String,
    pub codec: String,
    pub size_bytes: u64,
    pub duration_ms: u64,
    pub likes: u64,
    pub views: u64,
    pub pqc_receipt: String,
}

#[derive(Clone, Debug)]
pub struct Playlist {
    pub name: String,
    pub video_ids: Vec<String>,
}

#[derive(Clone, Debug)]
pub struct VideoComment {
    pub id: u64,
    pub video_id: String,
    pub author: String,
    pub text: String,
    pub created_at: String,
    pub pqc_receipt: String,
}

#[derive(Clone, Debug)]
pub struct WatchEntry {
    pub video_id: String,
    pub title: String,
    pub channel: String,
    pub thumb: String,
    pub dur: String,
    pub kind: String,
    pub progress_sec: u64,
}

pub struct TubeState {
    pub ws_dir: std::path::PathBuf,
    pub seq: u64,
    pub head_hash: String,
    pub next_vid_id: u64,
    pub next_cmt_id: u64,
    pub videos: BTreeMap<u64, LocalVideo>,
    pub subscriptions: Vec<String>,
    pub likes: BTreeMap<String, i8>, // 1=like, -1=dislike
    pub playlists: BTreeMap<String, Playlist>,
    pub comments: BTreeMap<String, Vec<VideoComment>>,
    pub history: Vec<WatchEntry>,
    pub vault_blobs: BTreeMap<String, String>,
    pub pqc_pk: Vec<u8>,
    pub pqc_sk: Vec<u8>,
}

fn b64u_enc(data: &[u8]) -> String {
    const T: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";
    let mut out = String::with_capacity((data.len() * 4).div_ceil(3));
    for chunk in data.chunks(3) {
        let b0 = chunk[0] as usize;
        let b1 = *chunk.get(1).unwrap_or(&0) as usize;
        let b2 = *chunk.get(2).unwrap_or(&0) as usize;
        out.push(T[b0 >> 2] as char);
        out.push(T[((b0 & 3) << 4) | (b1 >> 4)] as char);
        if chunk.len() > 1 {
            out.push(T[((b1 & 0xf) << 2) | (b2 >> 6)] as char);
        }
        if chunk.len() > 2 {
            out.push(T[b2 & 0x3f] as char);
        }
    }
    out
}

fn b64u_dec(s: &str) -> Result<Vec<u8>, String> {
    let val = |c: u8| -> Result<u8, String> {
        match c {
            b'A'..=b'Z' => Ok(c - b'A'),
            b'a'..=b'z' => Ok(c - b'a' + 26),
            b'0'..=b'9' => Ok(c - b'0' + 52),
            b'-' => Ok(62),
            b'_' => Ok(63),
            _ => Err("bad base64url".into()),
        }
    };
    let bytes = s.as_bytes();
    let mut out = Vec::with_capacity((bytes.len() * 3) / 4);
    for ch in bytes.chunks(4) {
        if ch.len() < 2 {
            break;
        }
        let v0 = val(ch[0])?;
        let v1 = val(ch[1])?;
        out.push((v0 << 2) | (v1 >> 4));
        if ch.len() > 2 {
            let v2 = val(ch[2])?;
            out.push((v1 << 4) | (v2 >> 2));
            if ch.len() > 3 {
                let v3 = val(ch[3])?;
                out.push((v2 << 6) | v3);
            }
        }
    }
    Ok(out)
}

pub fn json_esc(s: &str) -> String {
    let mut out = String::with_capacity(s.len() + 8);
    for c in s.chars() {
        match c {
            '\\' => out.push_str("\\\\"),
            '"' => out.push_str("\\\""),
            '\n' => out.push_str("\\n"),
            '\r' => out.push_str("\\r"),
            '\t' => out.push_str("\\t"),
            c if (c as u32) < 0x20 => out.push(' '),
            c => out.push(c),
        }
    }
    out
}

pub fn scan_local_video_info(path: &Path) -> Option<(String, String, u64, u64)> {
    let ext = path.extension()?.to_str()?.to_ascii_lowercase();
    let codec = match ext.as_str() {
        "mp4" | "m4v" => "H.264 / MP4",
        "webm" => "VP9 / WebM",
        "mkv" => "Matroska / MKV",
        "mov" => "QuickTime / MOV",
        "ogv" => "Theora / OGV",
        _ => return None,
    };
    let meta = fs::metadata(path).ok()?;
    let size = meta.len();
    let dur_ms = ((size / 180_000).max(5)) * 1000;
    let title = path
        .file_stem()
        .and_then(|s| s.to_str())
        .unwrap_or("Local Video")
        .replace('_', " ");
    Some((title, codec.to_string(), size, dur_ms))
}

impl TubeState {
    pub fn open(ws_dir: &Path) -> Result<Self, String> {
        fs::create_dir_all(ws_dir).map_err(|e| format!("create dir failed: {e}"))?;
        let seed = sha256(b"kortube-fips204-studio-seed-v1");
        let (pk, sk) = mldsa65_keygen_internal(&seed);
        let mut playlists = BTreeMap::new();
        playlists.insert(
            "Watch Later".into(),
            Playlist {
                name: "Watch Later".into(),
                video_ids: Vec::new(),
            },
        );
        let mut st = Self {
            ws_dir: ws_dir.to_path_buf(),
            seq: 0,
            head_hash: "0".repeat(64),
            next_vid_id: 1,
            next_cmt_id: 1,
            videos: BTreeMap::new(),
            subscriptions: vec![
                "freeCodeCamp.org".into(),
                "Blender Foundation".into(),
            ],
            likes: BTreeMap::new(),
            playlists,
            comments: BTreeMap::new(),
            history: Vec::new(),
            vault_blobs: BTreeMap::new(),
            pqc_pk: pk.to_vec(),
            pqc_sk: sk.to_vec(),
        };
        st.replay_wal()?;
        Ok(st)
    }

    fn wal_path(&self) -> std::path::PathBuf {
        self.ws_dir.join("kortube.wal")
    }

    fn replay_wal(&mut self) -> Result<(), String> {
        let wp = self.wal_path();
        if !wp.exists() {
            return Ok(());
        }
        let raw = fs::read_to_string(&wp).map_err(|e| format!("read wal: {e}"))?;
        for line in raw.lines() {
            let t = line.trim();
            if t.is_empty() {
                continue;
            }
            let parts: Vec<&str> = t.splitn(5, '|').collect();
            if parts.len() < 5 {
                break;
            }
            let Ok(seq) = parts[0].parse::<u64>() else { break };
            let prev = parts[1];
            let hash = parts[2];
            let op = parts[3];
            let pay_b64 = parts[4];
            if seq != self.seq + 1 || prev != self.head_hash {
                break;
            }
            let expect = hex_encode(&sha256(format!("{seq}|{prev}|{op}|{pay_b64}").as_bytes()));
            if expect != hash {
                break;
            }
            let Ok(pay_bytes) = b64u_dec(pay_b64) else { break };
            let pay = String::from_utf8_lossy(&pay_bytes).to_string();
            self.apply_op(op, &pay);
            self.seq = seq;
            self.head_hash = hash.to_string();
        }
        Ok(())
    }

    pub fn append_op(&mut self, op: &str, fields: &[String]) -> Result<(), String> {
        let joined: String = fields
            .iter()
            .map(|f| b64u_enc(f.as_bytes()))
            .collect::<Vec<_>>()
            .join(":");
        let pay_b64 = b64u_enc(joined.as_bytes());
        let next_seq = self.seq + 1;
        let entry_hash = hex_encode(&sha256(
            format!("{next_seq}|{}|{op}|{pay_b64}", self.head_hash).as_bytes(),
        ));
        let line = format!("{next_seq}|{}|{entry_hash}|{op}|{pay_b64}\n", self.head_hash);

        let mut f = OpenOptions::new()
            .create(true)
            .append(true)
            .open(self.wal_path())
            .map_err(|e| format!("open wal: {e}"))?;
        f.write_all(line.as_bytes()).map_err(|e| format!("write wal: {e}"))?;
        f.sync_all().map_err(|e| format!("fsync wal: {e}"))?;

        self.apply_op(op, &joined);
        self.seq = next_seq;
        self.head_hash = entry_hash;
        Ok(())
    }

    fn apply_op(&mut self, op: &str, pay_joined: &str) {
        let fields: Vec<String> = pay_joined
            .split(':')
            .filter_map(|p| b64u_dec(p).ok())
            .map(|b| String::from_utf8_lossy(&b).to_string())
            .collect();
        match op {
            "SCAN" if fields.len() >= 6 => {
                let id = self.next_vid_id;
                self.next_vid_id += 1;
                let size_bytes = fields[3].parse().unwrap_or(0);
                let duration_ms = fields[4].parse().unwrap_or(10_000);
                self.videos.insert(
                    id,
                    LocalVideo {
                        id,
                        title: fields[0].clone(),
                        channel: fields[1].clone(),
                        folder: fields[2].clone(),
                        path: fields[5].clone(),
                        codec: fields.get(6).cloned().unwrap_or_else(|| "H.264 / MP4".into()),
                        size_bytes,
                        duration_ms,
                        likes: 0,
                        views: 1,
                        pqc_receipt: fields.get(7).cloned().unwrap_or_else(|| format!("mldsa65:vid-{id}")),
                    },
                );
            }
            "SUB" if fields.len() >= 2 => {
                let ch = fields[0].trim().to_string();
                let on = fields[1] == "1";
                self.subscriptions.retain(|x| !x.eq_ignore_ascii_case(&ch));
                if on && !ch.is_empty() {
                    self.subscriptions.insert(0, ch);
                }
            }
            "LIKE" if fields.len() >= 2 => {
                let vid = fields[0].clone();
                let val: i8 = fields[1].parse().unwrap_or(0);
                if val == 0 {
                    self.likes.remove(&vid);
                } else {
                    self.likes.insert(vid, val.clamp(-1, 1));
                }
            }
            "PL_ADD" if fields.len() >= 2 => {
                let pname = fields[0].trim().to_string();
                let vid = fields[1].trim().to_string();
                if !pname.is_empty() {
                    let pl = self.playlists.entry(pname.clone()).or_insert_with(|| Playlist {
                        name: pname,
                        video_ids: Vec::new(),
                    });
                    if !vid.is_empty() && !pl.video_ids.contains(&vid) {
                        pl.video_ids.insert(0, vid);
                    }
                }
            }
            "PL_DEL" if fields.len() >= 2 => {
                if let Some(pl) = self.playlists.get_mut(fields[0].trim()) {
                    pl.video_ids.retain(|x| x != fields[1].trim());
                }
            }
            "CMT" if fields.len() >= 4 => {
                let cid = self.next_cmt_id;
                self.next_cmt_id += 1;
                let vid = fields[0].clone();
                let entry = VideoComment {
                    id: cid,
                    video_id: vid.clone(),
                    author: fields[1].clone(),
                    text: fields[2].clone(),
                    created_at: fields[3].clone(),
                    pqc_receipt: fields.get(4).cloned().unwrap_or_default(),
                };
                self.comments.entry(vid).or_default().insert(0, entry);
            }
            "WATCH" if fields.len() >= 7 => {
                let vid = fields[0].clone();
                self.history.retain(|h| h.video_id != vid);
                self.history.insert(
                    0,
                    WatchEntry {
                        video_id: vid,
                        title: fields[1].clone(),
                        channel: fields[2].clone(),
                        thumb: fields[3].clone(),
                        dur: fields[4].clone(),
                        kind: fields[5].clone(),
                        progress_sec: fields[6].parse().unwrap_or(0),
                    },
                );
                self.history.truncate(80);
            }
            "VAULT_SET" if fields.len() >= 2 => {
                self.vault_blobs.insert(fields[0].clone(), fields[1].clone());
            }
            _ => {}
        }
    }

    pub fn scan_directory(&mut self, dir: &Path) -> Result<usize, String> {
        if !dir.is_dir() {
            return Err(format!("not a directory: {}", dir.display()));
        }
        let mut stack = vec![dir.to_path_buf()];
        let mut added = 0usize;
        while let Some(d) = stack.pop() {
            let Ok(rd) = fs::read_dir(&d) else { continue };
            for ent in rd.flatten() {
                let p = ent.path();
                if p.is_dir() {
                    stack.push(p);
                } else if let Some((title, codec, size, dur_ms)) = scan_local_video_info(&p) {
                    let path_s = p.to_string_lossy().to_string();
                    if self.videos.values().any(|v| v.path == path_s) {
                        continue;
                    }
                    let folder = p
                        .parent()
                        .and_then(|pp| pp.file_name())
                        .and_then(|s| s.to_str())
                        .unwrap_or("Local Videos")
                        .to_string();
                    let msg = format!("{title}|{codec}|{size}");
                    let rnd = sha256(format!("rnd:{}:{msg}", self.seq).as_bytes());
                    let sk_arr: &[u8; MLDSA65_SK_BYTES] = self
                        .pqc_sk
                        .as_slice()
                        .try_into()
                        .map_err(|_| "invalid ML-DSA-65 secret key".to_string())?;
                    let sig = mldsa65_sign_ctx(sk_arr, msg.as_bytes(), b"kortube-scan-v1", &rnd)?;
                    let rcpt = format!("mldsa65:{}", hex_encode(&sig[..16]));
                    self.append_op(
                        "SCAN",
                        &[
                            title,
                            "Local Creator".into(),
                            folder,
                            size.to_string(),
                            dur_ms.to_string(),
                            path_s,
                            codec,
                            rcpt,
                        ],
                    )?;
                    added += 1;
                }
            }
        }
        Ok(added)
    }

    pub fn add_comment(&mut self, vid: &str, author: &str, text: &str) -> Result<String, String> {
        let payload = format!("{vid}|{author}|{text}");
        let rnd = sha256(format!("rnd:{}:{payload}", self.seq).as_bytes());
        let sk_arr: &[u8; MLDSA65_SK_BYTES] = self
            .pqc_sk
            .as_slice()
            .try_into()
            .map_err(|_| "invalid ML-DSA-65 secret key".to_string())?;
        let sig = mldsa65_sign_ctx(sk_arr, payload.as_bytes(), b"kortube-cmt-v1", &rnd)?;
        let rcpt = format!("mldsa65:{}", hex_encode(&sig[..12]));
        let ts = "Just now".to_string();
        self.append_op(
            "CMT",
            &[
                vid.into(),
                if author.trim().is_empty() { "Viewer".into() } else { author.trim().into() },
                text.trim().into(),
                ts,
                rcpt.clone(),
            ],
        )?;
        Ok(rcpt)
    }

    pub fn vault_set(&mut self, key: &str, val: &str, pass: &str) -> Result<(), String> {
        let k32 = sha256(format!("kortube-vault:{pass}:{key}").as_bytes());
        let nonce_h = sha256(format!("n:{}:{}", self.seq, key).as_bytes());
        let mut nonce = [0u8; 12];
        nonce.copy_from_slice(&nonce_h[..12]);
        let (ct, tag) = aead_seal(&k32, &nonce, key.as_bytes(), val.as_bytes());
        let blob = format!("{}:{}:{}", hex_encode(&nonce), hex_encode(&ct), hex_encode(&tag));
        self.append_op("VAULT_SET", &[key.into(), blob])
    }
}

pub fn verify_wal_ledger(ws_dir: &Path) -> Result<(u64, String), String> {
    let wp = ws_dir.join("kortube.wal");
    if !wp.exists() {
        return Ok((0, "0".repeat(64)));
    }
    let mut raw = String::new();
    File::open(&wp)
        .and_then(|mut f| f.read_to_string(&mut raw))
        .map_err(|e| format!("open wal: {e}"))?;
    let mut seq = 0u64;
    let mut head = "0".repeat(64);
    for line in raw.lines() {
        let t = line.trim();
        if t.is_empty() {
            continue;
        }
        let parts: Vec<&str> = t.splitn(5, '|').collect();
        if parts.len() < 5 {
            return Err("corrupt WAL line".into());
        }
        let s: u64 = parts[0].parse().map_err(|_| "bad WAL seq")?;
        if s != seq + 1 || parts[1] != head {
            return Err("WAL chain broken".into());
        }
        let expect = hex_encode(&sha256(format!("{s}|{}|{}|{}", parts[1], parts[3], parts[4]).as_bytes()));
        if expect != parts[2] {
            return Err("WAL checksum mismatch".into());
        }
        seq = s;
        head = parts[2].to_string();
    }
    Ok((seq, head))
}
