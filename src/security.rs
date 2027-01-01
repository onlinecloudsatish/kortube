#![allow(dead_code)]
//! Pure-Rust Enterprise Security Engine for KorBoard (zero external dependencies).
//! - SHA-256, HMAC-SHA256, HKDF-SHA256, Constant-Time Eq
//! - RFC 4648 Base64 & Base64URL (no padding)
//! - RFC 8439 ChaCha20-Poly1305 AEAD
//! - RFC 7519 JWT (HS256 mint, decode, verify with exp/nbf checks)
//! - Basic Auth, HMAC-SHA256 Request Signing
//! - Encrypted Secret Vault (`.korpost.vault`, KPV1 ChaCha20-Poly1305)
//! - Tamper-Evident SHA-256 / HMAC Hash-Chained Audit Trail

use std::collections::BTreeMap;
use std::fs;
use std::path::Path;
use std::sync::atomic::{AtomicU64, Ordering};
use std::time::{SystemTime, UNIX_EPOCH};

static NONCE_SEQ: AtomicU64 = AtomicU64::new(1);

// ============================================================================
// Constant-Time Helpers & Encoding
// ============================================================================

pub fn ct_eq(a: &[u8], b: &[u8]) -> bool {
    let mut diff = a.len() ^ b.len();
    let n = a.len().min(b.len());
    for i in 0..n {
        diff |= (a[i] ^ b[i]) as usize;
    }
    diff == 0
}

pub fn hex_encode(bytes: &[u8]) -> String {
    const H: &[u8; 16] = b"0123456789abcdef";
    let mut out = String::with_capacity(bytes.len() * 2);
    for &b in bytes {
        out.push(H[(b >> 4) as usize] as char);
        out.push(H[(b & 0x0f) as usize] as char);
    }
    out
}

pub fn hex_decode(s: &str) -> Result<Vec<u8>, String> {
    let b = s.trim().as_bytes();
    if b.len() % 2 != 0 {
        return Err("invalid hex length".into());
    }
    let val = |c: u8| -> Result<u8, String> {
        match c {
            b'0'..=b'9' => Ok(c - b'0'),
            b'a'..=b'f' => Ok(c - b'a' + 10),
            b'A'..=b'F' => Ok(c - b'A' + 10),
            _ => Err("invalid hex char".into()),
        }
    };
    let mut out = Vec::with_capacity(b.len() / 2);
    for i in (0..b.len()).step_by(2) {
        out.push((val(b[i])? << 4) | val(b[i + 1])?);
    }
    Ok(out)
}

pub fn base64_encode(input: &[u8]) -> String {
    base64_enc_alpha(input, false, true)
}

pub fn base64url_encode(input: &[u8]) -> String {
    base64_enc_alpha(input, true, false)
}

#[inline]
fn base64_char(idx: u32, url: bool) -> char {
    let b = match idx {
        0..=25 => b'A' + (idx as u8),
        26..=51 => b'a' + ((idx - 26) as u8),
        52..=61 => b'0' + ((idx - 52) as u8),
        62 => if url { b'-' } else { b'+' },
        _ => if url { b'_' } else { b'/' },
    };
    b as char
}

fn base64_enc_alpha(input: &[u8], url: bool, pad: bool) -> String {
    let mut out = String::with_capacity((input.len() + 2) / 3 * 4);
    let mut i = 0;
    while i < input.len() {
        let b0 = input[i] as u32;
        let b1 = if i + 1 < input.len() { input[i + 1] as u32 } else { 0 };
        let b2 = if i + 2 < input.len() { input[i + 2] as u32 } else { 0 };
        let tri = (b0 << 16) | (b1 << 8) | b2;
        out.push(base64_char((tri >> 18) & 0x3f, url));
        out.push(base64_char((tri >> 12) & 0x3f, url));
        if i + 1 < input.len() {
            out.push(base64_char((tri >> 6) & 0x3f, url));
        } else if pad {
            out.push('=');
        }
        if i + 2 < input.len() {
            out.push(base64_char(tri & 0x3f, url));
        } else if pad {
            out.push('=');
        }
        i += 3;
    }
    out
}

pub fn base64url_decode(s: &str) -> Result<Vec<u8>, String> {
    let dec_ch = |c: u8| -> Result<u32, String> {
        match c {
            b'A'..=b'Z' => Ok((c - b'A') as u32),
            b'a'..=b'z' => Ok((c - b'a' + 26) as u32),
            b'0'..=b'9' => Ok((c - b'0' + 52) as u32),
            b'-' | b'+' => Ok(62),
            b'_' | b'/' => Ok(63),
            _ => Err("invalid base64url char".into()),
        }
    };
    let raw = s.trim().trim_end_matches('=').as_bytes();
    let mut out = Vec::with_capacity(raw.len() * 3 / 4);
    let mut i = 0;
    while i < raw.len() {
        let rem = raw.len() - i;
        if rem == 1 {
            return Err("invalid base64url length".into());
        }
        let a = dec_ch(raw[i])?;
        let b = dec_ch(raw[i + 1])?;
        let c = if rem >= 3 { dec_ch(raw[i + 2])? } else { 0 };
        let d = if rem >= 4 { dec_ch(raw[i + 3])? } else { 0 };
        let tri = (a << 18) | (b << 12) | (c << 6) | d;
        out.push(((tri >> 16) & 0xff) as u8);
        if rem >= 3 {
            out.push(((tri >> 8) & 0xff) as u8);
        }
        if rem >= 4 {
            out.push((tri & 0xff) as u8);
        }
        i += 4;
    }
    Ok(out)
}

// ============================================================================
// SHA-256, HMAC-SHA256, HKDF-SHA256
// ============================================================================

const K256: [u32; 64] = [
    0x428a2f98, 0x71374491, 0xb5c0fbcf, 0xe9b5dba5, 0x3956c25b, 0x59f111f1, 0x923f82a4, 0xab1c5ed5,
    0xd807aa98, 0x12835b01, 0x243185be, 0x550c7dc3, 0x72be5d74, 0x80deb1fe, 0x9bdc06a7, 0xc19bf174,
    0xe49b69c1, 0xefbe4786, 0x0fc19dc6, 0x240ca1cc, 0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
    0x983e5152, 0xa831c66d, 0xb00327c8, 0xbf597fc7, 0xc6e00bf3, 0xd5a79147, 0x06ca6351, 0x14292967,
    0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13, 0x650a7354, 0x766a0abb, 0x81c2c92e, 0x92722c85,
    0xa2bfe8a1, 0xa81a664b, 0xc24b8b70, 0xc76c51a3, 0xd192e819, 0xd6990624, 0xf40e3585, 0x106aa070,
    0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
    0x748f82ee, 0x78a5636f, 0x84c87814, 0x8cc70208, 0x90befffa, 0xa4506ceb, 0xbef9a3f7, 0xc67178f2,
];

pub fn sha256(data: &[u8]) -> [u8; 32] {
    let mut h: [u32; 8] = [
        0x6a09e667, 0xbb67ae85, 0x3c6ef372, 0xa54ff53a,
        0x510e527f, 0x9b05688c, 0x1f83d9ab, 0x5be0cd19,
    ];
    let bit_len = (data.len() as u64) * 8;
    let mut msg = data.to_vec();
    msg.push(0x80);
    while (msg.len() % 64) != 56 {
        msg.push(0);
    }
    msg.extend_from_slice(&bit_len.to_be_bytes());

    for chunk in msg.chunks_exact(64) {
        let mut w = [0u32; 64];
        for i in 0..16 {
            w[i] = u32::from_be_bytes([chunk[4 * i], chunk[4 * i + 1], chunk[4 * i + 2], chunk[4 * i + 3]]);
        }
        for i in 16..64 {
            let s0 = w[i - 15].rotate_right(7) ^ w[i - 15].rotate_right(18) ^ (w[i - 15] >> 3);
            let s1 = w[i - 2].rotate_right(17) ^ w[i - 2].rotate_right(19) ^ (w[i - 2] >> 10);
            w[i] = w[i - 16].wrapping_add(s0).wrapping_add(w[i - 7]).wrapping_add(s1);
        }
        let [mut a, mut b, mut c, mut d, mut e, mut f, mut g, mut hh] = h;
        for i in 0..64 {
            let s1 = e.rotate_right(6) ^ e.rotate_right(11) ^ e.rotate_right(25);
            let ch = (e & f) ^ ((!e) & g);
            let temp1 = hh.wrapping_add(s1).wrapping_add(ch).wrapping_add(K256[i]).wrapping_add(w[i]);
            let s0 = a.rotate_right(2) ^ a.rotate_right(13) ^ a.rotate_right(22);
            let maj = (a & b) ^ (a & c) ^ (b & c);
            let temp2 = s0.wrapping_add(maj);
            hh = g;
            g = f;
            f = e;
            e = d.wrapping_add(temp1);
            d = c;
            c = b;
            b = a;
            a = temp1.wrapping_add(temp2);
        }
        h[0] = h[0].wrapping_add(a);
        h[1] = h[1].wrapping_add(b);
        h[2] = h[2].wrapping_add(c);
        h[3] = h[3].wrapping_add(d);
        h[4] = h[4].wrapping_add(e);
        h[5] = h[5].wrapping_add(f);
        h[6] = h[6].wrapping_add(g);
        h[7] = h[7].wrapping_add(hh);
    }
    let mut out = [0u8; 32];
    for (i, word) in h.iter().enumerate() {
        out[4 * i..4 * i + 4].copy_from_slice(&word.to_be_bytes());
    }
    out
}

pub fn hmac_sha256(key: &[u8], data: &[u8]) -> [u8; 32] {
    let mut k0 = [0u8; 64];
    if key.len() > 64 {
        let kh = sha256(key);
        k0[..32].copy_from_slice(&kh);
    } else {
        k0[..key.len()].copy_from_slice(key);
    }
    let mut ipad = [0u8; 64];
    let mut opad = [0u8; 64];
    for i in 0..64 {
        ipad[i] = k0[i] ^ 0x36;
        opad[i] = k0[i] ^ 0x5c;
    }
    let mut inner = Vec::with_capacity(64 + data.len());
    inner.extend_from_slice(&ipad);
    inner.extend_from_slice(data);
    let ih = sha256(&inner);
    let mut outer = Vec::with_capacity(96);
    outer.extend_from_slice(&opad);
    outer.extend_from_slice(&ih);
    sha256(&outer)
}

pub fn hkdf_sha256_32(salt: &[u8], ikm: &[u8], info: &[u8]) -> [u8; 32] {
    let prk = hmac_sha256(salt, ikm);
    let mut msg = Vec::with_capacity(info.len() + 1);
    msg.extend_from_slice(info);
    msg.push(1u8);
    hmac_sha256(&prk, &msg)
}

// ============================================================================
// RFC 8439 ChaCha20-Poly1305 AEAD
// ============================================================================

#[inline]
fn qr(s: &mut [u32; 16], a: usize, b: usize, c: usize, d: usize) {
    s[a] = s[a].wrapping_add(s[b]);
    s[d] = (s[d] ^ s[a]).rotate_left(16);
    s[c] = s[c].wrapping_add(s[d]);
    s[b] = (s[b] ^ s[c]).rotate_left(12);
    s[a] = s[a].wrapping_add(s[b]);
    s[d] = (s[d] ^ s[a]).rotate_left(8);
    s[c] = s[c].wrapping_add(s[d]);
    s[b] = (s[b] ^ s[c]).rotate_left(7);
}

fn chacha20_block(key: &[u8; 32], counter: u32, nonce: &[u8; 12]) -> [u8; 64] {
    let mut init = [0u32; 16];
    init[0] = 0x61707865;
    init[1] = 0x3320646e;
    init[2] = 0x79622d32;
    init[3] = 0x6b206574;
    for i in 0..8 {
        init[4 + i] = u32::from_le_bytes([key[4 * i], key[4 * i + 1], key[4 * i + 2], key[4 * i + 3]]);
    }
    init[12] = counter;
    for i in 0..3 {
        init[13 + i] = u32::from_le_bytes([nonce[4 * i], nonce[4 * i + 1], nonce[4 * i + 2], nonce[4 * i + 3]]);
    }
    let mut st = init;
    for _ in 0..10 {
        qr(&mut st, 0, 4, 8, 12);
        qr(&mut st, 1, 5, 9, 13);
        qr(&mut st, 2, 6, 10, 14);
        qr(&mut st, 3, 7, 11, 15);
        qr(&mut st, 0, 5, 10, 15);
        qr(&mut st, 1, 6, 11, 12);
        qr(&mut st, 2, 7, 8, 13);
        qr(&mut st, 3, 4, 9, 14);
    }
    let mut out = [0u8; 64];
    for i in 0..16 {
        let w = st[i].wrapping_add(init[i]);
        out[4 * i..4 * i + 4].copy_from_slice(&w.to_le_bytes());
    }
    out
}

fn chacha20_xor(key: &[u8; 32], counter: u32, nonce: &[u8; 12], data: &[u8]) -> Vec<u8> {
    let mut out = vec![0u8; data.len()];
    let mut blk_idx = 0u32;
    let mut off = 0usize;
    while off < data.len() {
        let ks = chacha20_block(key, counter.wrapping_add(blk_idx), nonce);
        let take = (data.len() - off).min(64);
        for i in 0..take {
            out[off + i] = data[off + i] ^ ks[i];
        }
        off += take;
        blk_idx += 1;
    }
    out
}

fn poly1305_mac(otk: &[u8; 32], msg: &[u8]) -> [u8; 16] {
    let mut r = [0u8; 16];
    r.copy_from_slice(&otk[..16]);
    r[3] &= 15;
    r[7] &= 15;
    r[11] &= 15;
    r[15] &= 15;
    r[4] &= 252;
    r[8] &= 252;
    r[12] &= 252;

    let r0 = u32::from_le_bytes([r[0], r[1], r[2], r[3]]) as u128;
    let r1 = u32::from_le_bytes([r[4], r[5], r[6], r[7]]) as u128;
    let r2 = u32::from_le_bytes([r[8], r[9], r[10], r[11]]) as u128;
    let r3 = u32::from_le_bytes([r[12], r[13], r[14], r[15]]) as u128;
    let r_full = r0 | (r1 << 32) | (r2 << 64) | (r3 << 96);

    let r_limbs = [
        (r_full & 0x3ffffff) as u64,
        ((r_full >> 26) & 0x3ffffff) as u64,
        ((r_full >> 52) & 0x3ffffff) as u64,
        ((r_full >> 78) & 0x3ffffff) as u64,
        ((r_full >> 104) & 0x3ffffff) as u64,
    ];
    let s1 = r_limbs[1] * 5;
    let s2 = r_limbs[2] * 5;
    let s3 = r_limbs[3] * 5;
    let s4 = r_limbs[4] * 5;

    let mut h = [0u64; 5];
    for chunk in msg.chunks(16) {
        let mut buf = [0u8; 17];
        buf[..chunk.len()].copy_from_slice(chunk);
        buf[chunk.len()] = 1;
        let lo = u64::from_le_bytes(buf[0..8].try_into().unwrap());
        let hi = u64::from_le_bytes(buf[8..16].try_into().unwrap());
        let hibit = (buf[16] as u64) << 24;
        h[0] += lo & 0x3ffffff;
        h[1] += (lo >> 26) & 0x3ffffff;
        h[2] += ((lo >> 52) | (hi << 12)) & 0x3ffffff;
        h[3] += (hi >> 14) & 0x3ffffff;
        h[4] += (hi >> 40) | hibit;

        let t0 = (h[0] as u128) * (r_limbs[0] as u128)
            + (h[1] as u128) * (s4 as u128)
            + (h[2] as u128) * (s3 as u128)
            + (h[3] as u128) * (s2 as u128)
            + (h[4] as u128) * (s1 as u128);
        let t1 = (h[0] as u128) * (r_limbs[1] as u128)
            + (h[1] as u128) * (r_limbs[0] as u128)
            + (h[2] as u128) * (s4 as u128)
            + (h[3] as u128) * (s3 as u128)
            + (h[4] as u128) * (s2 as u128);
        let t2 = (h[0] as u128) * (r_limbs[2] as u128)
            + (h[1] as u128) * (r_limbs[1] as u128)
            + (h[2] as u128) * (r_limbs[0] as u128)
            + (h[3] as u128) * (s4 as u128)
            + (h[4] as u128) * (s3 as u128);
        let t3 = (h[0] as u128) * (r_limbs[3] as u128)
            + (h[1] as u128) * (r_limbs[2] as u128)
            + (h[2] as u128) * (r_limbs[1] as u128)
            + (h[3] as u128) * (r_limbs[0] as u128)
            + (h[4] as u128) * (s4 as u128);
        let t4 = (h[0] as u128) * (r_limbs[4] as u128)
            + (h[1] as u128) * (r_limbs[3] as u128)
            + (h[2] as u128) * (r_limbs[2] as u128)
            + (h[3] as u128) * (r_limbs[1] as u128)
            + (h[4] as u128) * (r_limbs[0] as u128);

        let mut d0 = t0;
        let mut d1 = t1 + (d0 >> 26);
        d0 &= 0x3ffffff;
        let mut d2 = t2 + (d1 >> 26);
        d1 &= 0x3ffffff;
        let mut d3 = t3 + (d2 >> 26);
        d2 &= 0x3ffffff;
        let mut d4 = t4 + (d3 >> 26);
        d3 &= 0x3ffffff;
        d0 += (d4 >> 26) * 5;
        d4 &= 0x3ffffff;
        d1 += d0 >> 26;
        d0 &= 0x3ffffff;
        h = [d0 as u64, d1 as u64, d2 as u64, d3 as u64, d4 as u64];
    }

    let mut c = h[1] >> 26;
    h[1] &= 0x3ffffff;
    h[2] += c;
    c = h[2] >> 26;
    h[2] &= 0x3ffffff;
    h[3] += c;
    c = h[3] >> 26;
    h[3] &= 0x3ffffff;
    h[4] += c;
    c = h[4] >> 26;
    h[4] &= 0x3ffffff;
    h[0] += c * 5;
    c = h[0] >> 26;
    h[0] &= 0x3ffffff;
    h[1] += c;

    let mut g = [0u64; 5];
    g[0] = h[0].wrapping_add(5);
    c = g[0] >> 26;
    g[0] &= 0x3ffffff;
    g[1] = h[1].wrapping_add(c);
    c = g[1] >> 26;
    g[1] &= 0x3ffffff;
    g[2] = h[2].wrapping_add(c);
    c = g[2] >> 26;
    g[2] &= 0x3ffffff;
    g[3] = h[3].wrapping_add(c);
    c = g[3] >> 26;
    g[3] &= 0x3ffffff;
    g[4] = h[4].wrapping_add(c).wrapping_sub(1u64 << 26);

    let mask = ((g[4] >> 63).wrapping_sub(1)) as u64;
    for i in 0..5 {
        h[i] = (h[i] & !mask) | (g[i] & mask);
    }

    let f0 = ((h[0] | (h[1] << 26)) & 0xffffffff) as u64;
    let f1 = (((h[1] >> 6) | (h[2] << 20)) & 0xffffffff) as u64;
    let f2 = (((h[2] >> 12) | (h[3] << 14)) & 0xffffffff) as u64;
    let f3 = (((h[3] >> 18) | (h[4] << 8)) & 0xffffffff) as u64;

    let s0 = u32::from_le_bytes(otk[16..20].try_into().unwrap()) as u64;
    let s1 = u32::from_le_bytes(otk[20..24].try_into().unwrap()) as u64;
    let s2 = u32::from_le_bytes(otk[24..28].try_into().unwrap()) as u64;
    let s3 = u32::from_le_bytes(otk[28..32].try_into().unwrap()) as u64;

    let a0 = f0 + s0;
    let a1 = f1 + s1 + (a0 >> 32);
    let a2 = f2 + s2 + (a1 >> 32);
    let a3 = f3 + s3 + (a2 >> 32);
    let mut tag = [0u8; 16];
    tag[0..4].copy_from_slice(&(a0 as u32).to_le_bytes());
    tag[4..8].copy_from_slice(&(a1 as u32).to_le_bytes());
    tag[8..12].copy_from_slice(&(a2 as u32).to_le_bytes());
    tag[12..16].copy_from_slice(&(a3 as u32).to_le_bytes());
    tag
}

fn poly1305_aead_input(aad: &[u8], ct: &[u8]) -> Vec<u8> {
    let mut mac_data = Vec::with_capacity(aad.len() + ct.len() + 48);
    mac_data.extend_from_slice(aad);
    while mac_data.len() % 16 != 0 {
        mac_data.push(0);
    }
    mac_data.extend_from_slice(ct);
    while mac_data.len() % 16 != 0 {
        mac_data.push(0);
    }
    mac_data.extend_from_slice(&(aad.len() as u64).to_le_bytes());
    mac_data.extend_from_slice(&(ct.len() as u64).to_le_bytes());
    mac_data
}

pub fn aead_seal(key: &[u8; 32], nonce: &[u8; 12], aad: &[u8], pt: &[u8]) -> (Vec<u8>, [u8; 16]) {
    let blk0 = chacha20_block(key, 0, nonce);
    let mut otk = [0u8; 32];
    otk.copy_from_slice(&blk0[..32]);
    let ct = chacha20_xor(key, 1, nonce, pt);
    let mac_in = poly1305_aead_input(aad, &ct);
    let tag = poly1305_mac(&otk, &mac_in);
    (ct, tag)
}

pub fn aead_decrypt(key: &[u8; 32], nonce: &[u8; 12], aad: &[u8], ct: &[u8], auth_mac: &[u8; 16]) -> Result<Vec<u8>, String> {
    let blk0 = chacha20_block(key, 0, nonce);
    let mut otk = [0u8; 32];
    otk.copy_from_slice(&blk0[..32]);
    let mac_in = poly1305_aead_input(aad, ct);
    let exp = poly1305_mac(&otk, &mac_in);
    if !ct_eq(&exp, auth_mac) {
        return Err("AEAD authentication tag mismatch (wrong key or tampered vault)".into());
    }
    Ok(chacha20_xor(key, 1, nonce, ct))
}

fn fresh_nonce_12() -> [u8; 12] {
    let ns = SystemTime::now().duration_since(UNIX_EPOCH).unwrap_or_default().as_nanos();
    let seq = NONCE_SEQ.fetch_add(1, Ordering::SeqCst);
    let pid = std::process::id();
    let mut seed = Vec::with_capacity(32);
    seed.extend_from_slice(b"korpost-aead-nonce");
    seed.extend_from_slice(&ns.to_le_bytes());
    seed.extend_from_slice(&seq.to_le_bytes());
    seed.extend_from_slice(&pid.to_le_bytes());
    let h = sha256(&seed);
    let mut out = [0u8; 12];
    out.copy_from_slice(&h[..12]);
    out
}

pub fn now_unix_secs() -> u64 {
    SystemTime::now().duration_since(UNIX_EPOCH).unwrap_or_default().as_secs()
}

// ============================================================================
// Enterprise Auth: Basic Auth, JWT (HS256), HMAC Request Signing
// ============================================================================

pub fn basic_auth_header(user_pass: &str) -> String {
    format!("Basic {}", base64_encode(user_pass.as_bytes()))
}

pub fn sign_hmac_request(
    method: &str,
    url: &str,
    body: &str,
    secret: &str,
) -> (String, String) {
    let ts = now_unix_secs().to_string();
    let payload = format!("{}\n{}\n{}\n{}", method.trim().to_ascii_uppercase(), url.trim(), ts, body);
    let mac = hmac_sha256(secret.as_bytes(), payload.as_bytes());
    (ts, format!("sha256={}", hex_encode(&mac)))
}

pub fn jwt_mint(claims_json: &str, secret: &str, ttl_secs: u64) -> Result<String, String> {
    let trimmed = claims_json.trim();
    if !trimmed.starts_with('{') || !trimmed.ends_with('}') {
        return Err("JWT claims must be a JSON object `{...}`".into());
    }
    let payload = if ttl_secs > 0 && !trimmed.contains("\"exp\"") {
        let now = now_unix_secs();
        let exp = now.saturating_add(ttl_secs);
        let inner = trimmed[1..trimmed.len() - 1].trim();
        if inner.is_empty() {
            format!("{{\"iat\":{now},\"exp\":{exp}}}")
        } else {
            format!("{{{inner},\"iat\":{now},\"exp\":{exp}}}")
        }
    } else {
        trimmed.to_string()
    };
    let hdr_b64 = base64url_encode(b"{\"alg\":\"HS256\",\"typ\":\"JWT\"}");
    let pay_b64 = base64url_encode(payload.as_bytes());
    let signing_input = format!("{hdr_b64}.{pay_b64}");
    let sig = hmac_sha256(secret.as_bytes(), signing_input.as_bytes());
    let sig_b64 = base64url_encode(&sig);
    Ok(format!("{signing_input}.{sig_b64}"))
}

#[derive(Debug, Clone)]
pub struct DecodedJwt {
    pub header_json: String,
    pub payload_json: String,
    pub sig_b64: String,
}

pub fn jwt_decode(token: &str) -> Result<DecodedJwt, String> {
    let clean = token.trim().strip_prefix("Bearer ").unwrap_or(token.trim());
    let mut parts = clean.split('.');
    let h = parts.next().ok_or("missing JWT header")?;
    let p = parts.next().ok_or("missing JWT payload")?;
    let s = parts.next().ok_or("missing JWT signature")?;
    if parts.next().is_some() {
        return Err("invalid JWT segment count".into());
    }
    let hb = base64url_decode(h)?;
    let pb = base64url_decode(p)?;
    let header_json = String::from_utf8(hb).map_err(|_| "JWT header not UTF-8".to_string())?;
    let payload_json = String::from_utf8(pb).map_err(|_| "JWT payload not UTF-8".to_string())?;
    Ok(DecodedJwt {
        header_json,
        payload_json,
        sig_b64: s.to_string(),
    })
}

fn extract_json_u64_claim(json: &str, key: &str) -> Option<u64> {
    let pat = format!("\"{key}\"");
    let pos = json.find(&pat)?;
    let rest = &json[pos + pat.len()..];
    let colon = rest.find(':')?;
    let after = rest[colon + 1..].trim_start();
    let digits: String = after.chars().take_while(|c| c.is_ascii_digit()).collect();
    digits.parse().ok()
}

pub fn jwt_verify(token: &str, secret: &str, now_secs: u64) -> Result<DecodedJwt, String> {
    let decoded = jwt_decode(token)?;
    if !decoded.header_json.contains("\"HS256\"") {
        return Err("unsupported JWT alg (only HS256 supported)".into());
    }
    let clean = token.trim().strip_prefix("Bearer ").unwrap_or(token.trim());
    let last_dot = clean.rfind('.').ok_or("malformed JWT")?;
    let signing_input = &clean[..last_dot];
    let got_sig = base64url_decode(&decoded.sig_b64)?;
    let exp_sig = hmac_sha256(secret.as_bytes(), signing_input.as_bytes());
    if !ct_eq(&got_sig, &exp_sig) {
        return Err("JWT signature verification failed".into());
    }
    if let Some(exp) = extract_json_u64_claim(&decoded.payload_json, "exp") {
        if now_secs >= exp {
            return Err(format!("JWT expired at {exp} (now={now_secs})"));
        }
    }
    if let Some(nbf) = extract_json_u64_claim(&decoded.payload_json, "nbf") {
        if now_secs < nbf {
            return Err(format!("JWT not active until {nbf} (now={now_secs})"));
        }
    }
    Ok(decoded)
}

// ============================================================================
// Encrypted Secret Vault (`.korpost.vault`, KPV1 ChaCha20-Poly1305)
// ============================================================================

fn vault_path(dir: &Path) -> std::path::PathBuf {
    let mut p = std::path::PathBuf::from(dir);
    p.push(".korpost.vault");
    p
}

fn derive_vault_key(master_secret: &str) -> Result<[u8; 32], String> {
    if master_secret.trim().is_empty() {
        return Err("vault master secret is empty (pass `--vault-key` or set `KORPOST_VAULT_KEY`)".into());
    }
    Ok(hkdf_sha256_32(
        b"korpost-vault-salt-v1",
        master_secret.as_bytes(),
        b"korpost-chacha20-poly1305",
    ))
}

fn serialize_vault_map(map: &BTreeMap<String, String>) -> Vec<u8> {
    let mut out = Vec::new();
    for (k, v) in map {
        let kb = k.as_bytes();
        let vb = v.as_bytes();
        out.extend_from_slice(&(kb.len() as u32).to_le_bytes());
        out.extend_from_slice(kb);
        out.extend_from_slice(&(vb.len() as u32).to_le_bytes());
        out.extend_from_slice(vb);
    }
    out
}

fn parse_vault_map(bytes: &[u8]) -> Result<BTreeMap<String, String>, String> {
    let mut map = BTreeMap::new();
    let mut i = 0usize;
    while i < bytes.len() {
        if i + 4 > bytes.len() {
            return Err("corrupt vault key len".into());
        }
        let kl = u32::from_le_bytes(bytes[i..i + 4].try_into().unwrap()) as usize;
        i += 4;
        if i + kl + 4 > bytes.len() {
            return Err("corrupt vault entry".into());
        }
        let k = String::from_utf8_lossy(&bytes[i..i + kl]).to_string();
        i += kl;
        let vl = u32::from_le_bytes(bytes[i..i + 4].try_into().unwrap()) as usize;
        i += 4;
        if i + vl > bytes.len() {
            return Err("corrupt vault val".into());
        }
        let v = String::from_utf8_lossy(&bytes[i..i + vl]).to_string();
        i += vl;
        map.insert(k, v);
    }
    Ok(map)
}

pub fn vault_load_map(dir: &Path, master_secret: &str) -> Result<BTreeMap<String, String>, String> {
    let vp = vault_path(dir);
    if !vp.exists() {
        return Ok(BTreeMap::new());
    }
    let raw = fs::read_to_string(&vp).map_err(|e| format!("failed reading vault: {e}"))?;
    let mut parts = raw.trim().split(':');
    if parts.next() != Some("KPV1") {
        return Err("unsupported vault format (expected KPV1)".into());
    }
    let nb = hex_decode(parts.next().ok_or("missing vault nonce")?)?;
    let tb = hex_decode(parts.next().ok_or("missing vault tag")?)?;
    let cb = hex_decode(parts.next().ok_or("missing vault ct")?)?;
    if nb.len() != 12 || tb.len() != 16 {
        return Err("invalid vault header sizes".into());
    }
    let mut nonce = [0u8; 12];
    let mut tag = [0u8; 16];
    nonce.copy_from_slice(&nb);
    tag.copy_from_slice(&tb);
    let key = derive_vault_key(master_secret)?;
    let pt = aead_decrypt(&key, &nonce, b"korpost-vault-v1", &cb, &tag)?;
    parse_vault_map(&pt)
}

pub fn vault_save_map(
    dir: &Path,
    map: &BTreeMap<String, String>,
    master_secret: &str,
) -> Result<(), String> {
    fs::create_dir_all(dir).map_err(|e| format!("failed creating vault dir: {e}"))?;
    let key = derive_vault_key(master_secret)?;
    let nonce = fresh_nonce_12();
    let pt = serialize_vault_map(map);
    let (ct, tag) = aead_seal(&key, &nonce, b"korpost-vault-v1", &pt);
    let line = format!("KPV1:{}:{}:{}", hex_encode(&nonce), hex_encode(&tag), hex_encode(&ct));
    fs::write(vault_path(dir), line).map_err(|e| format!("failed writing vault: {e}"))
}

pub fn vault_set(dir: &Path, k: &str, v: &str, master_secret: &str) -> Result<(), String> {
    let clean_k = k.trim();
    if clean_k.is_empty() || clean_k.contains('}') {
        return Err("invalid vault key name".into());
    }
    let mut map = vault_load_map(dir, master_secret)?;
    map.insert(clean_k.to_string(), v.to_string());
    vault_save_map(dir, &map, master_secret)
}

pub fn vault_get(dir: &Path, k: &str, master_secret: &str) -> Result<String, String> {
    let map = vault_load_map(dir, master_secret)?;
    map.get(k.trim())
        .cloned()
        .ok_or_else(|| format!("vault key `{}` not found", k.trim()))
}

pub fn vault_list(dir: &Path, master_secret: &str) -> Result<Vec<String>, String> {
    let map = vault_load_map(dir, master_secret)?;
    Ok(map.keys().cloned().collect())
}

// ============================================================================
// Tamper-Evident Hash-Chained Audit Log
// ============================================================================

pub fn append_audit_entry(
    log_path: &Path,
    method: &str,
    url: &str,
    status: u16,
    ms: u64,
    bytes: usize,
    hmac_key: Option<&str>,
) -> Result<String, String> {
    let existing = if log_path.exists() {
        fs::read_to_string(log_path).map_err(|e| format!("read audit log failed: {e}"))?
    } else {
        String::new()
    };
    let mut seq = 1u64;
    let mut prev_hash = "0".repeat(64);
    for line in existing.lines().filter(|l| !l.trim().is_empty()) {
        seq += 1;
        if let Some(h) = extract_json_str_field(line, "hash") {
            prev_hash = h;
        }
    }
    let ts = now_unix_secs();
    let clean_url = url.replace('"', "").replace('\n', "");
    let clean_method = method.trim().to_ascii_uppercase();
    let core = format!("{seq}|{ts}|{clean_method}|{clean_url}|{status}|{ms}|{bytes}|{prev_hash}");
    let entry_hash = hex_encode(&sha256(core.as_bytes()));
    let mac_hex = match hmac_key {
        Some(k) if !k.is_empty() => hex_encode(&hmac_sha256(k.as_bytes(), entry_hash.as_bytes())),
        _ => String::new(),
    };
    let row = format!(
        "{{\"seq\":{seq},\"ts\":{ts},\"method\":\"{clean_method}\",\"url\":\"{clean_url}\",\"status\":{status},\"ms\":{ms},\"bytes\":{bytes},\"prev\":\"{prev_hash}\",\"hash\":\"{entry_hash}\",\"hmac\":\"{mac_hex}\"}}\n"
    );
    let mut full = existing;
    full.push_str(&row);
    if let Some(parent) = log_path.parent() {
        if !parent.as_os_str().is_empty() {
            let _ = fs::create_dir_all(parent);
        }
    }
    fs::write(log_path, full).map_err(|e| format!("write audit log failed: {e}"))?;
    Ok(entry_hash)
}

fn extract_json_str_field(line: &str, key: &str) -> Option<String> {
    let pat = format!("\"{key}\":\"");
    let pos = line.find(&pat)?;
    let rest = &line[pos + pat.len()..];
    let end = rest.find('"')?;
    Some(rest[..end].to_string())
}

pub fn verify_audit_log(log_path: &Path, hmac_key: Option<&str>) -> Result<usize, String> {
    let raw = fs::read_to_string(log_path)
        .map_err(|e| format!("failed reading audit log `{}`: {e}", log_path.display()))?;
    let mut expected_prev = "0".repeat(64);
    let mut count = 0usize;
    for (idx, line) in raw.lines().filter(|l| !l.trim().is_empty()).enumerate() {
        let seq = extract_json_u64_claim(line, "seq").ok_or("missing seq")?;
        let ts = extract_json_u64_claim(line, "ts").ok_or("missing ts")?;
        let status = extract_json_u64_claim(line, "status").ok_or("missing status")?;
        let ms = extract_json_u64_claim(line, "ms").ok_or("missing ms")?;
        let bytes = extract_json_u64_claim(line, "bytes").ok_or("missing bytes")?;
        let method = extract_json_str_field(line, "method").ok_or("missing method")?;
        let url = extract_json_str_field(line, "url").ok_or("missing url")?;
        let prev = extract_json_str_field(line, "prev").ok_or("missing prev")?;
        let hash = extract_json_str_field(line, "hash").ok_or("missing hash")?;
        let hmac_val = extract_json_str_field(line, "hmac").unwrap_or_default();

        if seq != (idx as u64 + 1) {
            return Err(format!("audit chain sequence break at line {}", idx + 1));
        }
        if prev != expected_prev {
            return Err(format!("audit prev_hash mismatch at seq {seq}"));
        }
        let core = format!("{seq}|{ts}|{method}|{url}|{status}|{ms}|{bytes}|{prev}");
        let calc = hex_encode(&sha256(core.as_bytes()));
        if !ct_eq(calc.as_bytes(), hash.as_bytes()) {
            return Err(format!("audit entry tampered at seq {seq}"));
        }
        if let Some(k) = hmac_key {
            if !k.is_empty() {
                let exp_hmac = hex_encode(&hmac_sha256(k.as_bytes(), hash.as_bytes()));
                if !ct_eq(exp_hmac.as_bytes(), hmac_val.as_bytes()) {
                    return Err(format!("audit HMAC verification failed at seq {seq}"));
                }
            }
        }
        expected_prev = hash;
        count += 1;
    }
    Ok(count)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn enterprise_jwt_vault_aead_hmac_and_audit_chain_work() {
        let tok = jwt_mint("{\"sub\":\"svc-api\",\"role\":\"admin\"}", "top-key-sec", 300).unwrap();
        let dec = jwt_verify(&tok, "top-key-sec", now_unix_secs()).unwrap();
        assert!(dec.payload_json.contains("\"role\":\"admin\""));
        assert!(jwt_verify(&tok, "wrong-key", now_unix_secs()).is_err());

        let basic = basic_auth_header("alice:s3cr3t");
        assert!(basic.starts_with("Basic "));

        let (ts, sig) = sign_hmac_request("POST", "https://api.example.com/v1", "{\"a\":1}", "hmac-k");
        assert!(!ts.is_empty());
        assert!(sig.starts_with("sha256="));

        let ts_ns = SystemTime::now().duration_since(UNIX_EPOCH).unwrap().as_nanos();
        let dir = std::path::PathBuf::from(format!("{}/kp_sec_{ts_ns}", std::env::temp_dir().display()));
        vault_set(&dir, "API_KEY", "kp-live-999", "master-pass").unwrap();
        assert_eq!(vault_get(&dir, "API_KEY", "master-pass").unwrap(), "kp-live-999");
        assert!(vault_get(&dir, "API_KEY", "bad-pass").is_err());

        let mut alog = dir.clone();
        alog.push("audit.jsonl");
        append_audit_entry(&alog, "GET", "http://127.0.0.1:8080/ok", 200, 4, 12, Some("aud-k")).unwrap();
        append_audit_entry(&alog, "POST", "http://127.0.0.1:8080/item", 201, 7, 44, Some("aud-k")).unwrap();
        assert_eq!(verify_audit_log(&alog, Some("aud-k")).unwrap(), 2);
        let _ = fs::remove_dir_all(&dir);
    }
}
