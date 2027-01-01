//! Pure-Rust NIST FIPS 202 (SHAKE/SHA3) + NIST FIPS 204 ML-DSA-65 for KorPost.
#![allow(dead_code)]
use crate::security::{base64url_decode, base64url_encode, ct_eq as constant_time_eq, hex_decode, hex_encode, now_unix_secs, sha256};

// ============================================================================
// 1. NIST FIPS 202 — Keccak-f[1600], SHA3-256, SHA3-512, SHAKE128, SHAKE256
// ============================================================================

const KECCAK_RC: [u64; 24] = [
    0x0000000000000001,
    0x0000000000008082,
    0x800000000000808a,
    0x8000000080008000,
    0x000000000000808b,
    0x0000000080000001,
    0x8000000080008081,
    0x8000000000008009,
    0x000000000000008a,
    0x0000000000000088,
    0x0000000080008009,
    0x000000008000000a,
    0x000000008000808b,
    0x800000000000008b,
    0x8000000000008089,
    0x8000000000008003,
    0x8000000000008002,
    0x8000000000000080,
    0x000000000000800a,
    0x800000008000000a,
    0x8000000080008081,
    0x8000000000008080,
    0x0000000080000001,
    0x8000000080008008,
];

const KECCAK_RHO: [u32; 25] = [
    0, 1, 62, 28, 27,
    36, 44, 6, 55, 20,
    3, 10, 43, 25, 39,
    41, 45, 15, 21, 8,
    18, 2, 61, 56, 14,
];

const KECCAK_PI: [usize; 25] = [
    0, 10, 20, 5, 15,
    16, 1, 11, 21, 6,
    7, 17, 2, 12, 22,
    23, 8, 18, 3, 13,
    14, 24, 9, 19, 4,
];

fn keccak_f1600(st: &mut [u64; 25]) {
    for &rc in &KECCAK_RC {
        let mut c = [0u64; 5];
        for x in 0..5 {
            c[x] = st[x] ^ st[x + 5] ^ st[x + 10] ^ st[x + 15] ^ st[x + 20];
        }
        let mut d = [0u64; 5];
        for x in 0..5 {
            d[x] = c[(x + 4) % 5] ^ c[(x + 1) % 5].rotate_left(1);
        }
        for i in 0..25 {
            st[i] ^= d[i % 5];
        }

        let mut b = [0u64; 25];
        for i in 0..25 {
            b[KECCAK_PI[i]] = st[i].rotate_left(KECCAK_RHO[i]);
        }

        for y in (0..25).step_by(5) {
            for x in 0..5 {
                let b0 = b[y + x];
                let b1 = b[y + (x + 1) % 5];
                let b2 = b[y + (x + 2) % 5];
                st[y + x] = b0 ^ ((!b1) & b2);
            }
        }
        st[0] ^= rc;
    }
}

fn keccak_sponge(rate: usize, ds_byte: u8, input: &[u8], out_len: usize) -> Vec<u8> {
    let mut st = [0u64; 25];
    let mut offset = 0usize;
    while offset + rate <= input.len() {
        for i in 0..(rate / 8) {
            let off = offset + i * 8;
            let lane = u64::from_le_bytes(input[off..off + 8].try_into().unwrap());
            st[i] ^= lane;
        }
        keccak_f1600(&mut st);
        offset += rate;
    }

    let mut block = vec![0u8; rate];
    let rem = &input[offset..];
    block[..rem.len()].copy_from_slice(rem);
    block[rem.len()] ^= ds_byte;
    block[rate - 1] ^= 0x80;
    for i in 0..(rate / 8) {
        let off = i * 8;
        let lane = u64::from_le_bytes(block[off..off + 8].try_into().unwrap());
        st[i] ^= lane;
    }
    keccak_f1600(&mut st);

    let mut out = Vec::with_capacity(out_len);
    while out.len() < out_len {
        for i in 0..(rate / 8) {
            let bytes = st[i].to_le_bytes();
            let take = (out_len - out.len()).min(8);
            out.extend_from_slice(&bytes[..take]);
            if out.len() == out_len {
                return out;
            }
        }
        keccak_f1600(&mut st);
    }
    out
}

pub fn sha3_256_bytes(input: &[u8]) -> [u8; 32] {
    keccak_sponge(136, 0x06, input, 32).try_into().unwrap()
}

pub fn sha3_512_bytes(input: &[u8]) -> [u8; 64] {
    keccak_sponge(72, 0x06, input, 64).try_into().unwrap()
}

pub fn shake128_bytes(input: &[u8], out_len: usize) -> Vec<u8> {
    keccak_sponge(168, 0x1f, input, out_len)
}

pub fn shake256_bytes(input: &[u8], out_len: usize) -> Vec<u8> {
    keccak_sponge(136, 0x1f, input, out_len)
}



pub const MLDSA_N: usize = 256;
pub const MLDSA_Q: i64 = 8_380_417;
pub const MLDSA_D: u32 = 13;
pub const MLDSA_K: usize = 6;
pub const MLDSA_L: usize = 5;
pub const MLDSA_ETA: i64 = 4;
pub const MLDSA_TAU: usize = 49;
pub const MLDSA_BETA: i64 = 196; // tau * eta = 49 * 4
pub const MLDSA_GAMMA1: i64 = 1 << 19; // 524_288
pub const MLDSA_GAMMA2: i64 = (MLDSA_Q - 1) / 32; // 261_888
pub const MLDSA_OMEGA: usize = 55;
pub const MLDSA_CTILDE_BYTES: usize = 48;

pub const MLDSA65_PK_BYTES: usize = 1952; // 32 + 6 * 320
pub const MLDSA65_SK_BYTES: usize = 4032; // 32 + 32 + 64 + 5*128 + 6*128 + 6*416
pub const MLDSA65_SIG_BYTES: usize = 3309; // 48 + 5*640 + 55 + 6

fn bitrev8(x: usize) -> usize {
    let mut r = 0usize;
    for b in 0..8 {
        if (x >> b) & 1 == 1 {
            r |= 1 << (7 - b);
        }
    }
    r
}

fn mod_pow(mut base: i64, mut exp: usize) -> i64 {
    let mut res = 1i64;
    base = base.rem_euclid(MLDSA_Q);
    while exp > 0 {
        if exp & 1 == 1 {
            res = (res * base).rem_euclid(MLDSA_Q);
        }
        base = (base * base).rem_euclid(MLDSA_Q);
        exp >>= 1;
    }
    res
}

fn ntt(mut a: [i64; MLDSA_N]) -> [i64; MLDSA_N] {
    let mut m = 0usize;
    let mut len = 128usize;
    while len >= 1 {
        let mut start = 0usize;
        while start < MLDSA_N {
            m += 1;
            let z = mod_pow(1753, bitrev8(m));
            for j in start..(start + len) {
                let t = (z * a[j + len]).rem_euclid(MLDSA_Q);
                a[j + len] = (a[j] - t).rem_euclid(MLDSA_Q);
                a[j] = (a[j] + t).rem_euclid(MLDSA_Q);
            }
            start += 2 * len;
        }
        len >>= 1;
    }
    a
}

fn inv_ntt(mut a: [i64; MLDSA_N]) -> [i64; MLDSA_N] {
    let mut m = 256usize;
    let mut len = 1usize;
    while len < MLDSA_N {
        let mut start = 0usize;
        while start < MLDSA_N {
            m -= 1;
            let z = (MLDSA_Q - mod_pow(1753, bitrev8(m))).rem_euclid(MLDSA_Q);
            for j in start..(start + len) {
                let t = a[j];
                a[j] = (t + a[j + len]).rem_euclid(MLDSA_Q);
                a[j + len] = (z * (t - a[j + len])).rem_euclid(MLDSA_Q);
            }
            start += 2 * len;
        }
        len <<= 1;
    }
    // 256^-1 mod 8380417 = 8347681
    for c in &mut a {
        *c = (*c * 8_347_681).rem_euclid(MLDSA_Q);
    }
    a
}

fn poly_add(a: &[i64; MLDSA_N], b: &[i64; MLDSA_N]) -> [i64; MLDSA_N] {
    let mut out = [0i64; MLDSA_N];
    for i in 0..MLDSA_N {
        out[i] = (a[i] + b[i]).rem_euclid(MLDSA_Q);
    }
    out
}

fn poly_sub(a: &[i64; MLDSA_N], b: &[i64; MLDSA_N]) -> [i64; MLDSA_N] {
    let mut out = [0i64; MLDSA_N];
    for i in 0..MLDSA_N {
        out[i] = (a[i] - b[i]).rem_euclid(MLDSA_Q);
    }
    out
}

fn poly_mul_ntt(a: &[i64; MLDSA_N], b: &[i64; MLDSA_N]) -> [i64; MLDSA_N] {
    let mut out = [0i64; MLDSA_N];
    for i in 0..MLDSA_N {
        out[i] = (a[i] * b[i]).rem_euclid(MLDSA_Q);
    }
    out
}

fn center_mod_q(x: i64) -> i64 {
    let r = x.rem_euclid(MLDSA_Q);
    if r > (MLDSA_Q - 1) / 2 {
        r - MLDSA_Q
    } else {
        r
    }
}

fn poly_inf_norm(a: &[i64; MLDSA_N]) -> i64 {
    a.iter().map(|&c| center_mod_q(c).abs()).max().unwrap_or(0)
}

fn power2round(r: i64) -> (i64, i64) {
    let r = r.rem_euclid(MLDSA_Q);
    let m = 1i64 << MLDSA_D;
    let mut r0 = r.rem_euclid(m);
    if r0 > (m >> 1) {
        r0 -= m;
    }
    let r1 = (r - r0) >> MLDSA_D;
    (r1, r0)
}

fn decompose(r: i64) -> (i64, i64) {
    let r = r.rem_euclid(MLDSA_Q);
    let two_g2 = 2 * MLDSA_GAMMA2;
    let mut r0 = r.rem_euclid(two_g2);
    if r0 > MLDSA_GAMMA2 {
        r0 -= two_g2;
    }
    if r - r0 == MLDSA_Q - 1 {
        (0, r0 - 1)
    } else {
        ((r - r0) / two_g2, r0)
    }
}

fn high_bits(r: i64) -> i64 {
    decompose(r).0
}

fn make_hint(z: i64, r: i64) -> u8 {
    let r1 = high_bits(r);
    let v1 = high_bits((r + z).rem_euclid(MLDSA_Q));
    if r1 != v1 { 1 } else { 0 }
}

fn use_hint(h: u8, r: i64) -> i64 {
    let (r1, r0) = decompose(r);
    if h == 0 {
        return r1;
    }
    let m = 16i64; // (q - 1) / (2 * gamma2) = 16
    if r0 > 0 {
        (r1 + 1).rem_euclid(m)
    } else {
        (r1 - 1).rem_euclid(m)
    }
}

fn sample_ntt_a(rho: &[u8; 32], s: u8, r: u8) -> [i64; MLDSA_N] {
    let mut inp = [0u8; 34];
    inp[..32].copy_from_slice(rho);
    inp[32] = s;
    inp[33] = r;
    let stream = shake128_bytes(&inp, 1024);
    let mut a = [0i64; MLDSA_N];
    let mut idx = 0usize;
    let mut pos = 0usize;
    while idx < MLDSA_N && pos + 2 < stream.len() {
        let b0 = stream[pos] as i64;
        let b1 = stream[pos + 1] as i64;
        let b2 = (stream[pos + 2] & 0x7f) as i64;
        pos += 3;
        let cand = b0 | (b1 << 8) | (b2 << 16);
        if cand < MLDSA_Q {
            a[idx] = cand;
            idx += 1;
        }
    }
    a
}

fn rej_bounded_poly(seed: &[u8], nonce: u16) -> [i64; MLDSA_N] {
    let mut inp = Vec::with_capacity(seed.len() + 2);
    inp.extend_from_slice(seed);
    inp.extend_from_slice(&nonce.to_le_bytes());
    let stream = shake256_bytes(&inp, 512);
    let mut a = [0i64; MLDSA_N];
    let mut idx = 0usize;
    for &byte in &stream {
        let z0 = (byte & 0x0f) as i64;
        let z1 = (byte >> 4) as i64;
        if z0 < 9 && idx < MLDSA_N {
            a[idx] = (MLDSA_ETA - z0).rem_euclid(MLDSA_Q);
            idx += 1;
        }
        if z1 < 9 && idx < MLDSA_N {
            a[idx] = (MLDSA_ETA - z1).rem_euclid(MLDSA_Q);
            idx += 1;
        }
        if idx >= MLDSA_N {
            break;
        }
    }
    a
}

fn expand_mask(rho_prime: &[u8; 64], mu_idx: u16) -> [i64; MLDSA_N] {
    let mut inp = [0u8; 66];
    inp[..64].copy_from_slice(rho_prime);
    inp[64..66].copy_from_slice(&mu_idx.to_le_bytes());
    let stream = shake256_bytes(&inp, 640);
    bit_unpack_20(&stream)
}

fn sample_in_ball(c_tilde: &[u8]) -> [i64; MLDSA_N] {
    let stream = shake256_bytes(c_tilde, 512);
    let mut signs = u64::from_le_bytes(stream[0..8].try_into().unwrap());
    let mut pos = 8usize;
    let mut c = [0i64; MLDSA_N];
    for i in (MLDSA_N - MLDSA_TAU)..MLDSA_N {
        let mut j = stream[pos] as usize;
        pos += 1;
        while j > i {
            j = stream[pos] as usize;
            pos += 1;
        }
        c[i] = c[j];
        c[j] = if signs & 1 == 1 { MLDSA_Q - 1 } else { 1 };
        signs >>= 1;
    }
    c
}

fn simple_bit_pack(bits: usize, coeffs: &[i64; MLDSA_N]) -> Vec<u8> {
    let mut out = vec![0u8; 32 * bits];
    let mut bit_pos = 0usize;
    for &c in coeffs {
        let v = c as u64;
        for b in 0..bits {
            if (v >> b) & 1 == 1 {
                out[bit_pos / 8] |= 1 << (bit_pos % 8);
            }
            bit_pos += 1;
        }
    }
    out
}

fn simple_bit_unpack(bits: usize, bytes: &[u8]) -> [i64; MLDSA_N] {
    let mut coeffs = [0i64; MLDSA_N];
    let mut bit_pos = 0usize;
    for coeff in &mut coeffs {
        let mut v = 0i64;
        for b in 0..bits {
            if (bytes[bit_pos / 8] >> (bit_pos % 8)) & 1 == 1 {
                v |= 1i64 << b;
            }
            bit_pos += 1;
        }
        *coeff = v;
    }
    coeffs
}

fn pack_eta4(coeffs: &[i64; MLDSA_N]) -> Vec<u8> {
    let mapped: [i64; MLDSA_N] = coeffs.map(|c| MLDSA_ETA - center_mod_q(c));
    simple_bit_pack(4, &mapped)
}

fn unpack_eta4(bytes: &[u8]) -> [i64; MLDSA_N] {
    simple_bit_unpack(4, bytes).map(|v| (MLDSA_ETA - v).rem_euclid(MLDSA_Q))
}

fn pack_t0(coeffs: &[i64; MLDSA_N]) -> Vec<u8> {
    let mapped: [i64; MLDSA_N] = coeffs.map(|c| (1i64 << (MLDSA_D - 1)) - center_mod_q(c));
    simple_bit_pack(13, &mapped)
}

fn unpack_t0(bytes: &[u8]) -> [i64; MLDSA_N] {
    simple_bit_unpack(13, bytes).map(|v| ((1i64 << (MLDSA_D - 1)) - v).rem_euclid(MLDSA_Q))
}

fn bit_pack_20(coeffs: &[i64; MLDSA_N]) -> Vec<u8> {
    let mapped: [i64; MLDSA_N] = coeffs.map(|c| MLDSA_GAMMA1 - center_mod_q(c));
    simple_bit_pack(20, &mapped)
}

fn bit_unpack_20(bytes: &[u8]) -> [i64; MLDSA_N] {
    simple_bit_unpack(20, bytes).map(|v| (MLDSA_GAMMA1 - v).rem_euclid(MLDSA_Q))
}

fn pack_hint(h: &[[u8; MLDSA_N]; MLDSA_K]) -> Vec<u8> {
    let mut out = vec![0u8; MLDSA_OMEGA + MLDSA_K];
    let mut idx = 0usize;
    for i in 0..MLDSA_K {
        for j in 0..MLDSA_N {
            if h[i][j] != 0 {
                out[idx] = j as u8;
                idx += 1;
            }
        }
        out[MLDSA_OMEGA + i] = idx as u8;
    }
    out
}

fn unpack_hint(bytes: &[u8]) -> Option<[[u8; MLDSA_N]; MLDSA_K]> {
    if bytes.len() != MLDSA_OMEGA + MLDSA_K {
        return None;
    }
    let mut h = [[0u8; MLDSA_N]; MLDSA_K];
    let mut idx = 0usize;
    for i in 0..MLDSA_K {
        let limit = bytes[MLDSA_OMEGA + i] as usize;
        if limit < idx || limit > MLDSA_OMEGA {
            return None;
        }
        let mut prev: Option<u8> = None;
        for &pos_byte in &bytes[idx..limit] {
            if let Some(p) = prev {
                if pos_byte <= p {
                    return None;
                }
            }
            prev = Some(pos_byte);
            h[i][pos_byte as usize] = 1;
        }
        idx = limit;
    }
    for &pad in &bytes[idx..MLDSA_OMEGA] {
        if pad != 0 {
            return None;
        }
    }
    Some(h)
}

/// Generates a deterministic FIPS 204 ML-DSA-65 keypair `(pk: 1952B, sk: 4032B)` from a 32-byte seed.
pub fn mldsa65_keygen_internal(
    xi: &[u8; 32],
) -> ([u8; MLDSA65_PK_BYTES], [u8; MLDSA65_SK_BYTES]) {
    let mut h_in = [0u8; 34];
    h_in[..32].copy_from_slice(xi);
    h_in[32] = MLDSA_K as u8;
    h_in[33] = MLDSA_L as u8;
    let expanded = shake256_bytes(&h_in, 128);
    let rho: [u8; 32] = expanded[0..32].try_into().unwrap();
    let rho_prime = &expanded[32..96];
    let k_seed: [u8; 32] = expanded[96..128].try_into().unwrap();

    let mut a_hat = [[[0i64; MLDSA_N]; MLDSA_L]; MLDSA_K];
    for i in 0..MLDSA_K {
        for j in 0..MLDSA_L {
            a_hat[i][j] = sample_ntt_a(&rho, j as u8, i as u8);
        }
    }

    let mut s1 = [[0i64; MLDSA_N]; MLDSA_L];
    let mut s2 = [[0i64; MLDSA_N]; MLDSA_K];
    for i in 0..MLDSA_L {
        s1[i] = rej_bounded_poly(rho_prime, i as u16);
    }
    for i in 0..MLDSA_K {
        s2[i] = rej_bounded_poly(rho_prime, (MLDSA_L + i) as u16);
    }

    let s1_hat: [[i64; MLDSA_N]; MLDSA_L] = std::array::from_fn(|i| ntt(s1[i]));
    let mut t1 = [[0i64; MLDSA_N]; MLDSA_K];
    let mut t0 = [[0i64; MLDSA_N]; MLDSA_K];
    for i in 0..MLDSA_K {
        let mut acc = [0i64; MLDSA_N];
        for j in 0..MLDSA_L {
            acc = poly_add(&acc, &poly_mul_ntt(&a_hat[i][j], &s1_hat[j]));
        }
        let t_i = poly_add(&inv_ntt(acc), &s2[i]);
        for c in 0..MLDSA_N {
            let (hi, lo) = power2round(t_i[c]);
            t1[i][c] = hi;
            t0[i][c] = lo;
        }
    }

    let mut pk = [0u8; MLDSA65_PK_BYTES];
    pk[0..32].copy_from_slice(&rho);
    for i in 0..MLDSA_K {
        pk[32 + i * 320..32 + (i + 1) * 320].copy_from_slice(&simple_bit_pack(10, &t1[i]));
    }
    let tr = shake256_bytes(&pk, 64);

    let mut sk = [0u8; MLDSA65_SK_BYTES];
    sk[0..32].copy_from_slice(&rho);
    sk[32..64].copy_from_slice(&k_seed);
    sk[64..128].copy_from_slice(&tr);
    let mut off = 128;
    for i in 0..MLDSA_L {
        sk[off..off + 128].copy_from_slice(&pack_eta4(&s1[i]));
        off += 128;
    }
    for i in 0..MLDSA_K {
        sk[off..off + 128].copy_from_slice(&pack_eta4(&s2[i]));
        off += 128;
    }
    for i in 0..MLDSA_K {
        sk[off..off + 416].copy_from_slice(&pack_t0(&t0[i]));
        off += 416;
    }
    (pk, sk)
}

/// FIPS 204 ML-DSA-65 internal deterministic/hedged signing producing exact 3309B signature.
pub fn mldsa65_sign_internal(
    sk: &[u8; MLDSA65_SK_BYTES],
    msg: &[u8],
    rnd: &[u8; 32],
) -> [u8; MLDSA65_SIG_BYTES] {
    let rho: [u8; 32] = sk[0..32].try_into().unwrap();
    let k_seed = &sk[32..64];
    let tr = &sk[64..128];

    let mut off = 128;
    let mut s1_hat = [[0i64; MLDSA_N]; MLDSA_L];
    for i in 0..MLDSA_L {
        s1_hat[i] = ntt(unpack_eta4(&sk[off..off + 128]));
        off += 128;
    }
    let mut s2_hat = [[0i64; MLDSA_N]; MLDSA_K];
    for i in 0..MLDSA_K {
        s2_hat[i] = ntt(unpack_eta4(&sk[off..off + 128]));
        off += 128;
    }
    let mut t0_hat = [[0i64; MLDSA_N]; MLDSA_K];
    for i in 0..MLDSA_K {
        t0_hat[i] = ntt(unpack_t0(&sk[off..off + 416]));
        off += 416;
    }

    let mut a_hat = [[[0i64; MLDSA_N]; MLDSA_L]; MLDSA_K];
    for i in 0..MLDSA_K {
        for j in 0..MLDSA_L {
            a_hat[i][j] = sample_ntt_a(&rho, j as u8, i as u8);
        }
    }

    // Pure ML-DSA M' = [0x00, 0x00] || msg; mu = H(tr || M', 64)
    let mut mu_in = Vec::with_capacity(64 + 2 + msg.len());
    mu_in.extend_from_slice(tr);
    mu_in.extend_from_slice(&[0u8, 0u8]);
    mu_in.extend_from_slice(msg);
    let mu = shake256_bytes(&mu_in, 64);

    let mut rp_in = Vec::with_capacity(32 + 32 + 64);
    rp_in.extend_from_slice(k_seed);
    rp_in.extend_from_slice(rnd);
    rp_in.extend_from_slice(&mu);
    let rho_prime: [u8; 64] = shake256_bytes(&rp_in, 64).try_into().unwrap();

    let mut kappa = 0u16;
    loop {
        let y: [[i64; MLDSA_N]; MLDSA_L] =
            std::array::from_fn(|j| expand_mask(&rho_prime, kappa + j as u16));
        kappa = kappa.wrapping_add(MLDSA_L as u16);

        let y_hat: [[i64; MLDSA_N]; MLDSA_L] = std::array::from_fn(|j| ntt(y[j]));
        let mut w = [[0i64; MLDSA_N]; MLDSA_K];
        let mut w1_packed = Vec::with_capacity(MLDSA_K * 128);
        for i in 0..MLDSA_K {
            let mut acc = [0i64; MLDSA_N];
            for j in 0..MLDSA_L {
                acc = poly_add(&acc, &poly_mul_ntt(&a_hat[i][j], &y_hat[j]));
            }
            w[i] = inv_ntt(acc);
            let w1_i = w[i].map(high_bits);
            w1_packed.extend_from_slice(&simple_bit_pack(4, &w1_i));
        }

        let mut c_in = Vec::with_capacity(64 + w1_packed.len());
        c_in.extend_from_slice(&mu);
        c_in.extend_from_slice(&w1_packed);
        let c_tilde = shake256_bytes(&c_in, MLDSA_CTILDE_BYTES);
        let c_hat = ntt(sample_in_ball(&c_tilde));

        let mut z = [[0i64; MLDSA_N]; MLDSA_L];
        let mut z_ok = true;
        for j in 0..MLDSA_L {
            let cs1 = inv_ntt(poly_mul_ntt(&c_hat, &s1_hat[j]));
            z[j] = poly_add(&y[j], &cs1);
            if poly_inf_norm(&z[j]) >= MLDSA_GAMMA1 - MLDSA_BETA {
                z_ok = false;
                break;
            }
        }
        if !z_ok {
            continue;
        }

        let mut r0_ok = true;
        let mut w_minus_cs2 = [[0i64; MLDSA_N]; MLDSA_K];
        for i in 0..MLDSA_K {
            let cs2 = inv_ntt(poly_mul_ntt(&c_hat, &s2_hat[i]));
            w_minus_cs2[i] = poly_sub(&w[i], &cs2);
            let r0_norm = w_minus_cs2[i]
                .iter()
                .map(|&v| decompose(v).1.abs())
                .max()
                .unwrap_or(0);
            if r0_norm >= MLDSA_GAMMA2 - MLDSA_BETA {
                r0_ok = false;
                break;
            }
        }
        if !r0_ok {
            continue;
        }

        let mut h = [[0u8; MLDSA_N]; MLDSA_K];
        let mut h_count = 0usize;
        let mut ct0_ok = true;
        for i in 0..MLDSA_K {
            let ct0 = inv_ntt(poly_mul_ntt(&c_hat, &t0_hat[i]));
            if poly_inf_norm(&ct0) >= MLDSA_GAMMA2 {
                ct0_ok = false;
                break;
            }
            for idx in 0..MLDSA_N {
                let neg_ct0 = (MLDSA_Q - ct0[idx]).rem_euclid(MLDSA_Q);
                let r_plus_ct0 = (w_minus_cs2[i][idx] + ct0[idx]).rem_euclid(MLDSA_Q);
                let bit = make_hint(neg_ct0, r_plus_ct0);
                h[i][idx] = bit;
                h_count += bit as usize;
            }
        }
        if !ct0_ok || h_count > MLDSA_OMEGA {
            continue;
        }

        let mut sig = [0u8; MLDSA65_SIG_BYTES];
        sig[0..MLDSA_CTILDE_BYTES].copy_from_slice(&c_tilde);
        let mut soff = MLDSA_CTILDE_BYTES;
        for j in 0..MLDSA_L {
            sig[soff..soff + 640].copy_from_slice(&bit_pack_20(&z[j]));
            soff += 640;
        }
        sig[soff..MLDSA65_SIG_BYTES].copy_from_slice(&pack_hint(&h));
        return sig;
    }
}

/// FIPS 204 ML-DSA-65 verification. Returns `true` iff `(pk, msg, sig)` is mathematically valid.
pub fn mldsa65_verify_internal(
    pk: &[u8; MLDSA65_PK_BYTES],
    msg: &[u8],
    sig: &[u8; MLDSA65_SIG_BYTES],
) -> bool {
    let rho: [u8; 32] = pk[0..32].try_into().unwrap();
    let mut t1_hat = [[0i64; MLDSA_N]; MLDSA_K];
    for i in 0..MLDSA_K {
        let t1_i = simple_bit_unpack(10, &pk[32 + i * 320..32 + (i + 1) * 320])
            .map(|c| (c << MLDSA_D).rem_euclid(MLDSA_Q));
        t1_hat[i] = ntt(t1_i);
    }

    let c_tilde = &sig[0..MLDSA_CTILDE_BYTES];
    let mut soff = MLDSA_CTILDE_BYTES;
    let mut z_hat = [[0i64; MLDSA_N]; MLDSA_L];
    for j in 0..MLDSA_L {
        let z_j = bit_unpack_20(&sig[soff..soff + 640]);
        if poly_inf_norm(&z_j) >= MLDSA_GAMMA1 - MLDSA_BETA {
            return false;
        }
        z_hat[j] = ntt(z_j);
        soff += 640;
    }
    let Some(h) = unpack_hint(&sig[soff..MLDSA65_SIG_BYTES]) else {
        return false;
    };

    let tr = shake256_bytes(pk, 64);
    let mut mu_in = Vec::with_capacity(64 + 2 + msg.len());
    mu_in.extend_from_slice(&tr);
    mu_in.extend_from_slice(&[0u8, 0u8]);
    mu_in.extend_from_slice(msg);
    let mu = shake256_bytes(&mu_in, 64);

    let c_hat = ntt(sample_in_ball(c_tilde));
    let mut w1_packed = Vec::with_capacity(MLDSA_K * 128);
    for i in 0..MLDSA_K {
        let mut az = [0i64; MLDSA_N];
        for j in 0..MLDSA_L {
            let a_ij = sample_ntt_a(&rho, j as u8, i as u8);
            az = poly_add(&az, &poly_mul_ntt(&a_ij, &z_hat[j]));
        }
        let ct1 = poly_mul_ntt(&c_hat, &t1_hat[i]);
        let w_approx = inv_ntt(poly_sub(&az, &ct1));
        let mut w1_i = [0i64; MLDSA_N];
        for idx in 0..MLDSA_N {
            w1_i[idx] = use_hint(h[i][idx], w_approx[idx]);
        }
        w1_packed.extend_from_slice(&simple_bit_pack(4, &w1_i));
    }

    let mut c_in = Vec::with_capacity(64 + w1_packed.len());
    c_in.extend_from_slice(&mu);
    c_in.extend_from_slice(&w1_packed);
    let c_tilde_prime = shake256_bytes(&c_in, MLDSA_CTILDE_BYTES);
    constant_time_eq(c_tilde, &c_tilde_prime)
}

/// FIPS 204 Algorithm 2 ML-DSA-65 context-bound signing (`ctx.len() <= 255`).
pub fn mldsa65_sign_ctx(
    sk: &[u8; MLDSA65_SK_BYTES],
    msg: &[u8],
    ctx: &[u8],
    rnd: &[u8; 32],
) -> Result<[u8; MLDSA65_SIG_BYTES], String> {
    if ctx.len() > 255 {
        return Err("FIPS 204 context string exceeds 255 bytes".into());
    }
    let tr = &sk[64..128];
    let mut mu_in = Vec::with_capacity(64 + 2 + ctx.len() + msg.len());
    mu_in.extend_from_slice(tr);
    mu_in.push(0x00);
    mu_in.push(ctx.len() as u8);
    mu_in.extend_from_slice(ctx);
    mu_in.extend_from_slice(msg);
    let mu: [u8; 64] = shake256_bytes(&mu_in, 64).try_into().unwrap();
    Ok(mldsa65_sign_mu(sk, &mu, rnd))
}

/// FIPS 204 Algorithm 3 ML-DSA-65 context-bound verification (`ctx.len() <= 255`).
pub fn mldsa65_verify_ctx(
    pk: &[u8; MLDSA65_PK_BYTES],
    msg: &[u8],
    ctx: &[u8],
    sig: &[u8; MLDSA65_SIG_BYTES],
) -> bool {
    if ctx.len() > 255 {
        return false;
    }
    let tr = shake256_bytes(pk, 64);
    let mut mu_in = Vec::with_capacity(64 + 2 + ctx.len() + msg.len());
    mu_in.extend_from_slice(&tr);
    mu_in.push(0x00);
    mu_in.push(ctx.len() as u8);
    mu_in.extend_from_slice(ctx);
    mu_in.extend_from_slice(msg);
    let mu: [u8; 64] = shake256_bytes(&mu_in, 64).try_into().unwrap();
    mldsa65_verify_mu(pk, &mu, sig)
}

fn mldsa65_sign_mu(
    sk: &[u8; MLDSA65_SK_BYTES],
    mu: &[u8; 64],
    rnd: &[u8; 32],
) -> [u8; MLDSA65_SIG_BYTES] {
    let rho: [u8; 32] = sk[0..32].try_into().unwrap();
    let k_seed = &sk[32..64];
    let mut off = 128;
    let mut s1_hat = [[0i64; MLDSA_N]; MLDSA_L];
    for i in 0..MLDSA_L {
        s1_hat[i] = ntt(unpack_eta4(&sk[off..off + 128]));
        off += 128;
    }
    let mut s2_hat = [[0i64; MLDSA_N]; MLDSA_K];
    for i in 0..MLDSA_K {
        s2_hat[i] = ntt(unpack_eta4(&sk[off..off + 128]));
        off += 128;
    }
    let mut t0_hat = [[0i64; MLDSA_N]; MLDSA_K];
    for i in 0..MLDSA_K {
        t0_hat[i] = ntt(unpack_t0(&sk[off..off + 416]));
        off += 416;
    }
    let mut a_hat = [[[0i64; MLDSA_N]; MLDSA_L]; MLDSA_K];
    for i in 0..MLDSA_K {
        for j in 0..MLDSA_L {
            a_hat[i][j] = sample_ntt_a(&rho, j as u8, i as u8);
        }
    }
    let mut rp_in = Vec::with_capacity(32 + 32 + 64);
    rp_in.extend_from_slice(k_seed);
    rp_in.extend_from_slice(rnd);
    rp_in.extend_from_slice(mu);
    let rho_prime: [u8; 64] = shake256_bytes(&rp_in, 64).try_into().unwrap();
    let mut kappa = 0u16;
    loop {
        let y: [[i64; MLDSA_N]; MLDSA_L] =
            std::array::from_fn(|j| expand_mask(&rho_prime, kappa + j as u16));
        kappa = kappa.wrapping_add(MLDSA_L as u16);
        let y_hat: [[i64; MLDSA_N]; MLDSA_L] = std::array::from_fn(|j| ntt(y[j]));
        let mut w = [[0i64; MLDSA_N]; MLDSA_K];
        let mut w1_packed = Vec::with_capacity(MLDSA_K * 128);
        for i in 0..MLDSA_K {
            let mut acc = [0i64; MLDSA_N];
            for j in 0..MLDSA_L {
                acc = poly_add(&acc, &poly_mul_ntt(&a_hat[i][j], &y_hat[j]));
            }
            w[i] = inv_ntt(acc);
            let w1_i = w[i].map(high_bits);
            w1_packed.extend_from_slice(&simple_bit_pack(4, &w1_i));
        }
        let mut c_in = Vec::with_capacity(64 + w1_packed.len());
        c_in.extend_from_slice(mu);
        c_in.extend_from_slice(&w1_packed);
        let c_tilde = shake256_bytes(&c_in, MLDSA_CTILDE_BYTES);
        let c_hat = ntt(sample_in_ball(&c_tilde));
        let mut z = [[0i64; MLDSA_N]; MLDSA_L];
        let mut z_ok = true;
        for j in 0..MLDSA_L {
            let cs1 = inv_ntt(poly_mul_ntt(&c_hat, &s1_hat[j]));
            z[j] = poly_add(&y[j], &cs1);
            // Branchless-style full scan so coefficient failure position isn't short-circuited
            let mut max_c = 0i64;
            for &coef in &z[j] {
                let c_centered = center_mod_q(coef).abs();
                if c_centered > max_c {
                    max_c = c_centered;
                }
            }
            if max_c >= MLDSA_GAMMA1 - MLDSA_BETA {
                z_ok = false;
            }
        }
        if !z_ok {
            continue;
        }
        let mut r0_ok = true;
        let mut w_minus_cs2 = [[0i64; MLDSA_N]; MLDSA_K];
        for i in 0..MLDSA_K {
            let cs2 = inv_ntt(poly_mul_ntt(&c_hat, &s2_hat[i]));
            w_minus_cs2[i] = poly_sub(&w[i], &cs2);
            let r0_norm = w_minus_cs2[i]
                .iter()
                .map(|&v| decompose(v).1.abs())
                .max()
                .unwrap_or(0);
            if r0_norm >= MLDSA_GAMMA2 - MLDSA_BETA {
                r0_ok = false;
            }
        }
        if !r0_ok {
            continue;
        }
        let mut h = [[0u8; MLDSA_N]; MLDSA_K];
        let mut h_count = 0usize;
        let mut ct0_ok = true;
        for i in 0..MLDSA_K {
            let ct0 = inv_ntt(poly_mul_ntt(&c_hat, &t0_hat[i]));
            if poly_inf_norm(&ct0) >= MLDSA_GAMMA2 {
                ct0_ok = false;
                break;
            }
            for idx in 0..MLDSA_N {
                let neg_ct0 = (MLDSA_Q - ct0[idx]).rem_euclid(MLDSA_Q);
                let r_plus_ct0 = (w_minus_cs2[i][idx] + ct0[idx]).rem_euclid(MLDSA_Q);
                let bit = make_hint(neg_ct0, r_plus_ct0);
                h[i][idx] = bit;
                h_count += bit as usize;
            }
        }
        if !ct0_ok || h_count > MLDSA_OMEGA {
            continue;
        }
        let mut sig = [0u8; MLDSA65_SIG_BYTES];
        sig[0..MLDSA_CTILDE_BYTES].copy_from_slice(&c_tilde);
        let mut soff = MLDSA_CTILDE_BYTES;
        for j in 0..MLDSA_L {
            sig[soff..soff + 640].copy_from_slice(&bit_pack_20(&z[j]));
            soff += 640;
        }
        sig[soff..MLDSA65_SIG_BYTES].copy_from_slice(&pack_hint(&h));
        return sig;
    }
}

fn mldsa65_verify_mu(
    pk: &[u8; MLDSA65_PK_BYTES],
    mu: &[u8; 64],
    sig: &[u8; MLDSA65_SIG_BYTES],
) -> bool {
    let rho: [u8; 32] = pk[0..32].try_into().unwrap();
    let mut t1_hat = [[0i64; MLDSA_N]; MLDSA_K];
    for i in 0..MLDSA_K {
        let t1_i = simple_bit_unpack(10, &pk[32 + i * 320..32 + (i + 1) * 320])
            .map(|c| (c << MLDSA_D).rem_euclid(MLDSA_Q));
        t1_hat[i] = ntt(t1_i);
    }
    let c_tilde = &sig[0..MLDSA_CTILDE_BYTES];
    let mut soff = MLDSA_CTILDE_BYTES;
    let mut z_hat = [[0i64; MLDSA_N]; MLDSA_L];
    for j in 0..MLDSA_L {
        let z_j = bit_unpack_20(&sig[soff..soff + 640]);
        if poly_inf_norm(&z_j) >= MLDSA_GAMMA1 - MLDSA_BETA {
            return false;
        }
        z_hat[j] = ntt(z_j);
        soff += 640;
    }
    let Some(h) = unpack_hint(&sig[soff..MLDSA65_SIG_BYTES]) else {
        return false;
    };
    let c_hat = ntt(sample_in_ball(c_tilde));
    let mut w1_packed = Vec::with_capacity(MLDSA_K * 128);
    for i in 0..MLDSA_K {
        let mut az = [0i64; MLDSA_N];
        for j in 0..MLDSA_L {
            let a_ij = sample_ntt_a(&rho, j as u8, i as u8);
            az = poly_add(&az, &poly_mul_ntt(&a_ij, &z_hat[j]));
        }
        let ct1 = poly_mul_ntt(&c_hat, &t1_hat[i]);
        let w_approx = inv_ntt(poly_sub(&az, &ct1));
        let mut w1_i = [0i64; MLDSA_N];
        for idx in 0..MLDSA_N {
            w1_i[idx] = use_hint(h[i][idx], w_approx[idx]);
        }
        w1_packed.extend_from_slice(&simple_bit_pack(4, &w1_i));
    }
    let mut c_in = Vec::with_capacity(64 + w1_packed.len());
    c_in.extend_from_slice(mu);
    c_in.extend_from_slice(&w1_packed);
    let c_tilde_prime = shake256_bytes(&c_in, MLDSA_CTILDE_BYTES);
    constant_time_eq(c_tilde, &c_tilde_prime)
}


// ============================================================================
// Post-Quantum JWT (`alg: ML-DSA-65`) & Signed API Request Receipts
// ============================================================================

pub fn pq_keypair_from_seed(seed: &str) -> ([u8; MLDSA65_PK_BYTES], [u8; MLDSA65_SK_BYTES]) {
    let xi = sha3_256_bytes(seed.as_bytes());
    mldsa65_keygen_internal(&xi)
}

pub fn pq_jwt_mint(claims_json: &str, seed: &str, ttl_secs: u64) -> Result<String, String> {
    let trimmed = claims_json.trim();
    if !trimmed.starts_with('{') || !trimmed.ends_with('}') {
        return Err("PQ-JWT claims must be a JSON object".into());
    }
    if seed.trim().is_empty() {
        return Err("PQ-JWT seed must not be empty".into());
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
    let (_pk, sk) = pq_keypair_from_seed(seed);
    let hdr_b64 = base64url_encode(b"{\"alg\":\"ML-DSA-65\",\"typ\":\"JWT\"}");
    let pay_b64 = base64url_encode(payload.as_bytes());
    let signing_input = format!("{hdr_b64}.{pay_b64}");
    let rnd = sha3_256_bytes(format!("korpost-pq-rnd|{}", now_unix_secs()).as_bytes());
    let sig = mldsa65_sign_ctx(&sk, signing_input.as_bytes(), b"korpost-pq-jwt", &rnd)?;
    Ok(format!("{signing_input}.{}", base64url_encode(&sig)))
}

fn extract_u64_claim(json: &str, key: &str) -> Option<u64> {
    let pat = format!("\"{key}\"");
    let pos = json.find(&pat)?;
    let rest = &json[pos + pat.len()..];
    let colon = rest.find(':')?;
    let after = rest[colon + 1..].trim_start();
    let digits: String = after.chars().take_while(|c| c.is_ascii_digit()).collect();
    digits.parse().ok()
}

pub fn pq_jwt_verify(token: &str, seed: Option<&str>, pk_hex: Option<&str>, now_secs: u64) -> Result<String, String> {
    let clean = token.trim().strip_prefix("Bearer ").unwrap_or(token.trim());
    let mut parts = clean.split('.');
    let h = parts.next().ok_or("missing PQ-JWT header")?;
    let p = parts.next().ok_or("missing PQ-JWT payload")?;
    let s = parts.next().ok_or("missing PQ-JWT sig")?;
    if parts.next().is_some() {
        return Err("invalid PQ-JWT format".into());
    }
    let hdr = String::from_utf8(base64url_decode(h)?).map_err(|_| "bad header UTF-8".to_string())?;
    if !hdr.contains("\"ML-DSA-65\"") {
        return Err("JWT alg is not ML-DSA-65".into());
    }
    let payload = String::from_utf8(base64url_decode(p)?).map_err(|_| "bad payload UTF-8".to_string())?;
    let sig_vec = base64url_decode(s)?;
    if sig_vec.len() != MLDSA65_SIG_BYTES {
        return Err(format!("invalid ML-DSA-65 signature len {}", sig_vec.len()));
    }
    let mut sig = [0u8; MLDSA65_SIG_BYTES];
    sig.copy_from_slice(&sig_vec);

    let pk: [u8; MLDSA65_PK_BYTES] = if let Some(hx) = pk_hex {
        let b = hex_decode(hx)?;
        b.try_into().map_err(|_| "invalid ML-DSA-65 pk_hex length".to_string())?
    } else if let Some(sd) = seed {
        pq_keypair_from_seed(sd).0
    } else {
        return Err("provide --seed or --pk-hex to verify PQ-JWT".into());
    };
    let signing_input = format!("{h}.{p}");
    if !mldsa65_verify_ctx(&pk, signing_input.as_bytes(), b"korpost-pq-jwt", &sig) {
        return Err("FIPS 204 ML-DSA-65 JWT signature verification failed".into());
    }
    if let Some(exp) = extract_u64_claim(&payload, "exp") {
        if now_secs >= exp {
            return Err(format!("PQ-JWT expired at {exp} (now={now_secs})"));
        }
    }
    Ok(payload)
}

pub fn pq_receipt_issue(seed: &str, method: &str, url: &str, status: u16, body: &str) -> Result<String, String> {
    if seed.trim().is_empty() {
        return Err("PQ receipt seed must not be empty".into());
    }
    let (pk, sk) = pq_keypair_from_seed(seed);
    let body_hash = hex_encode(&sha256(body.as_bytes()));
    let ts = now_unix_secs();
    let msg = format!("{}|{}|{}|{}|{}", method.trim().to_ascii_uppercase(), url.trim(), status, body_hash, ts);
    let rnd = sha3_256_bytes(format!("korpost-rcpt|{ts}").as_bytes());
    let sig = mldsa65_sign_ctx(&sk, msg.as_bytes(), b"korpost-receipt", &rnd)?;
    let msg_b64 = base64url_encode(msg.as_bytes());
    let sig_b64 = base64url_encode(&sig);
    let pk_hex = hex_encode(&pk);
    Ok(format!(
        "{{\"alg\":\"ML-DSA-65\",\"ts\":{ts},\"msg_b64\":\"{msg_b64}\",\"sig_b64\":\"{sig_b64}\",\"pk_hex\":\"{pk_hex}\"}}"
    ))
}

fn json_str_val(json: &str, key: &str) -> Option<String> {
    let pat = format!("\"{key}\":\"");
    let pos = json.find(&pat)?;
    let rest = &json[pos + pat.len()..];
    let end = rest.find('"')?;
    Some(rest[..end].to_string())
}

pub fn pq_receipt_verify(receipt_json: &str) -> Result<String, String> {
    let msg_b64 = json_str_val(receipt_json, "msg_b64").ok_or("missing msg_b64")?;
    let sig_b64 = json_str_val(receipt_json, "sig_b64").ok_or("missing sig_b64")?;
    let pk_hex = json_str_val(receipt_json, "pk_hex").ok_or("missing pk_hex")?;
    let msg = base64url_decode(&msg_b64)?;
    let sig_vec = base64url_decode(&sig_b64)?;
    let pk_vec = hex_decode(&pk_hex)?;
    let pk: [u8; MLDSA65_PK_BYTES] = pk_vec.try_into().map_err(|_| "bad pk len".to_string())?;
    let sig: [u8; MLDSA65_SIG_BYTES] = sig_vec.try_into().map_err(|_| "bad sig len".to_string())?;
    if !mldsa65_verify_ctx(&pk, &msg, b"korpost-receipt", &sig) {
        return Err("FIPS 204 ML-DSA-65 receipt verification FAILED".into());
    }
    String::from_utf8(msg).map_err(|_| "receipt payload not UTF-8".into())
}
