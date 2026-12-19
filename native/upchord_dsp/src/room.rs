//! Decentralized Listen Room cryptography & Nostr NIP-01 ephemeral protocol core.
//!
//! Architecture:
//! - Room code is normalized (alphanumeric uppercase) and domain-separated via SHA-256 into:
//!   1. `room_tag` (16-byte hex `#t` tag for public Nostr relay routing; relays never see the room code)
//!   2. `enc_key` (32-byte RFC 8439 ChaCha20 key)
//!   3. `mac_key` (32-byte HMAC-SHA256 authentication key, Encrypt-then-MAC)
//! - Wire envelopes are signed as NIP-01 ephemeral events (kind `24242`) using BIP-340 Schnorr
//!   signatures over secp256k1 (`k256`).
//! - Sync math compensates for network transit + clock skew so 2-5 listeners stay locked to the host.

use k256::ecdh::diffie_hellman;
use k256::schnorr::signature::hazmat::{PrehashSigner, PrehashVerifier};
use k256::schnorr::{Signature, SigningKey, VerifyingKey};
use k256::{PublicKey, SecretKey};
use sha2::{Digest, Sha256};

pub const ROOM_EVENT_KIND: u32 = 24242;
pub const SOCIAL_EVENT_KIND: u32 = 4424;
const SOCIAL_TAG: &str = "upchord-social-v1";
const WIRE_VERSION: u8 = 1;
const NONCE_LEN: usize = 12;
const MAC_LEN: usize = 32;

struct RoomMaterial {
    tag_hex: String,
    enc_key: [u8; 32],
    mac_key: [u8; 32],
}

pub fn normalize_room_code(code: &str) -> String {
    code.chars()
        .filter(|c| c.is_ascii_alphanumeric())
        .map(|c| c.to_ascii_uppercase())
        .collect()
}

fn sha256_bytes(parts: &[&[u8]]) -> [u8; 32] {
    let mut hasher = Sha256::new();
    for p in parts {
        hasher.update(p);
    }
    let out = hasher.finalize();
    let mut arr = [0u8; 32];
    arr.copy_from_slice(out.as_slice());
    arr
}

fn derive_room_material(room_code: &str) -> Option<RoomMaterial> {
    let norm = normalize_room_code(room_code);
    if norm.len() < 4 {
        return None;
    }
    let tag_full = sha256_bytes(&[b"upchord-room-v1:tag:", norm.as_bytes()]);
    let enc_key = sha256_bytes(&[b"upchord-room-v1:enc:", norm.as_bytes()]);
    let mac_key = sha256_bytes(&[b"upchord-room-v1:mac:", norm.as_bytes()]);
    Some(RoomMaterial {
        tag_hex: to_hex(&tag_full[..16]),
        enc_key,
        mac_key,
    })
}

pub fn room_tag(room_code: &str) -> Option<String> {
    derive_room_material(room_code).map(|m| m.tag_hex)
}

pub fn public_key_hex(priv_hex: &str) -> Option<String> {
    let priv_bytes = from_hex(priv_hex)?;
    if priv_bytes.len() != 32 {
        return None;
    }
    let sk = SigningKey::from_bytes(priv_bytes.as_slice()).ok()?;
    let vk_bytes = sk.verifying_key().to_bytes();
    Some(to_hex(vk_bytes.as_slice()))
}

// =========================================================================
// RFC 8439 ChaCha20 + HMAC-SHA256 (Encrypt-then-MAC)
// =========================================================================

#[inline]
fn quarter_round(state: &mut [u32; 16], a: usize, b: usize, c: usize, d: usize) {
    state[a] = state[a].wrapping_add(state[b]);
    state[d] ^= state[a];
    state[d] = state[d].rotate_left(16);

    state[c] = state[c].wrapping_add(state[d]);
    state[b] ^= state[c];
    state[b] = state[b].rotate_left(12);

    state[a] = state[a].wrapping_add(state[b]);
    state[d] ^= state[a];
    state[d] = state[d].rotate_left(8);

    state[c] = state[c].wrapping_add(state[d]);
    state[b] ^= state[c];
    state[b] = state[b].rotate_left(7);
}

fn chacha20_block(key: &[u8; 32], counter: u32, nonce: &[u8; 12]) -> [u8; 64] {
    let mut state = [0u32; 16];
    state[0] = 0x6170_7865;
    state[1] = 0x3320_646e;
    state[2] = 0x7962_2d32;
    state[3] = 0x6b20_6574;
    for i in 0..8 {
        state[4 + i] = u32::from_le_bytes([
            key[i * 4],
            key[i * 4 + 1],
            key[i * 4 + 2],
            key[i * 4 + 3],
        ]);
    }
    state[12] = counter;
    state[13] = u32::from_le_bytes([nonce[0], nonce[1], nonce[2], nonce[3]]);
    state[14] = u32::from_le_bytes([nonce[4], nonce[5], nonce[6], nonce[7]]);
    state[15] = u32::from_le_bytes([nonce[8], nonce[9], nonce[10], nonce[11]]);

    let mut working = state;
    for _ in 0..10 {
        quarter_round(&mut working, 0, 4, 8, 12);
        quarter_round(&mut working, 1, 5, 9, 13);
        quarter_round(&mut working, 2, 6, 10, 14);
        quarter_round(&mut working, 3, 7, 11, 15);
        quarter_round(&mut working, 0, 5, 10, 15);
        quarter_round(&mut working, 1, 6, 11, 12);
        quarter_round(&mut working, 2, 7, 8, 13);
        quarter_round(&mut working, 3, 4, 9, 14);
    }

    let mut out = [0u8; 64];
    for i in 0..16 {
        let word = working[i].wrapping_add(state[i]).to_le_bytes();
        out[i * 4..i * 4 + 4].copy_from_slice(&word);
    }
    out
}

fn chacha20_xor(key: &[u8; 32], nonce: &[u8; 12], data: &mut [u8]) {
    let mut counter: u32 = 1;
    for chunk in data.chunks_mut(64) {
        let block = chacha20_block(key, counter, nonce);
        for (dst, src) in chunk.iter_mut().zip(block.iter()) {
            *dst ^= *src;
        }
        counter = counter.wrapping_add(1);
    }
}

fn hmac_sha256(key: &[u8; 32], parts: &[&[u8]]) -> [u8; 32] {
    let mut ipad = [0x36u8; 64];
    let mut opad = [0x5cu8; 64];
    for i in 0..32 {
        ipad[i] ^= key[i];
        opad[i] ^= key[i];
    }
    let mut inner = Sha256::new();
    inner.update(&ipad);
    for p in parts {
        inner.update(p);
    }
    let inner_digest = inner.finalize();

    let mut outer = Sha256::new();
    outer.update(&opad);
    outer.update(inner_digest.as_slice());
    let out = outer.finalize();
    let mut arr = [0u8; 32];
    arr.copy_from_slice(out.as_slice());
    arr
}

fn ct_eq(a: &[u8], b: &[u8]) -> bool {
    if a.len() != b.len() {
        return false;
    }
    let mut diff = 0u8;
    for (&x, &y) in a.iter().zip(b.iter()) {
        diff |= x ^ y;
    }
    diff == 0
}

pub fn encrypt_payload(room_code: &str, plaintext: &str, nonce: &[u8]) -> Option<String> {
    if nonce.len() != NONCE_LEN {
        return None;
    }
    let mat = derive_room_material(room_code)?;
    let mut nonce_arr = [0u8; NONCE_LEN];
    nonce_arr.copy_from_slice(nonce);

    let mut ct = plaintext.as_bytes().to_vec();
    chacha20_xor(&mat.enc_key, &nonce_arr, &mut ct);

    let ver = [WIRE_VERSION];
    let mac = hmac_sha256(&mat.mac_key, &[&ver, &nonce_arr, &ct]);

    let mut packet = Vec::with_capacity(1 + NONCE_LEN + ct.len() + MAC_LEN);
    packet.push(WIRE_VERSION);
    packet.extend_from_slice(&nonce_arr);
    packet.extend_from_slice(&ct);
    packet.extend_from_slice(&mac);
    Some(base64_encode(&packet))
}

pub fn decrypt_payload(room_code: &str, b64_ciphertext: &str) -> Option<String> {
    let mat = derive_room_material(room_code)?;
    let packet = base64_decode(b64_ciphertext)?;
    if packet.len() < 1 + NONCE_LEN + MAC_LEN {
        return None;
    }
    if packet[0] != WIRE_VERSION {
        return None;
    }
    let nonce_slice = &packet[1..1 + NONCE_LEN];
    let mac_start = packet.len() - MAC_LEN;
    let ct_slice = &packet[1 + NONCE_LEN..mac_start];
    let mac_slice = &packet[mac_start..];

    let expected_mac = hmac_sha256(&mat.mac_key, &[&packet[0..1], nonce_slice, ct_slice]);
    if !ct_eq(mac_slice, &expected_mac) {
        return None;
    }

    let mut nonce_arr = [0u8; NONCE_LEN];
    nonce_arr.copy_from_slice(nonce_slice);
    let mut pt = ct_slice.to_vec();
    chacha20_xor(&mat.enc_key, &nonce_arr, &mut pt);
    String::from_utf8(pt).ok()
}

// =========================================================================
// Nostr NIP-01 Ephemeral Event Signing & Verification
// =========================================================================

pub fn build_signed_event(
    priv_hex: &str,
    room_code: &str,
    plaintext: &str,
    created_at_sec: i64,
    nonce: &[u8],
) -> Option<String> {
    let priv_bytes = from_hex(priv_hex)?;
    if priv_bytes.len() != 32 {
        return None;
    }
    let sk = SigningKey::from_bytes(priv_bytes.as_slice()).ok()?;
    let pubkey_hex = to_hex(sk.verifying_key().to_bytes().as_slice());

    let mat = derive_room_material(room_code)?;
    let encrypted = encrypt_payload(room_code, plaintext, nonce)?;
    let escaped_content = json_escape(&encrypted);

    let commitment = format!(
        "[0,\"{}\",{},{},[[\"t\",\"{}\"]],\"{}\"]",
        pubkey_hex, created_at_sec, ROOM_EVENT_KIND, mat.tag_hex, escaped_content
    );
    let id_bytes = sha256_bytes(&[commitment.as_bytes()]);
    let id_hex = to_hex(&id_bytes);

    let sig: Signature = sk.sign_prehash(&id_bytes).ok()?;
    let sig_hex = to_hex(&sig.to_bytes());

    let frame = format!(
        "[\"EVENT\",{{\"id\":\"{}\",\"pubkey\":\"{}\",\"created_at\":{},\"kind\":{},\"tags\":[[\"t\",\"{}\"]],\"content\":\"{}\",\"sig\":\"{}\"}}]",
        id_hex, pubkey_hex, created_at_sec, ROOM_EVENT_KIND, mat.tag_hex, escaped_content, sig_hex
    );
    Some(frame)
}

/// Verifies NIP-01 id, BIP-340 Schnorr signature, and decrypts room payload.
/// Returns `"<pubkey>\t<created_at>\t<plaintext>"` on success.
pub fn verify_and_decrypt_event(room_code: &str, event_json: &str) -> Option<String> {
    let mat = derive_room_material(room_code)?;
    let id_hex = extract_json_string(event_json, "id")?;
    let pubkey_hex = extract_json_string(event_json, "pubkey")?;
    let content = extract_json_string(event_json, "content")?;
    let sig_hex = extract_json_string(event_json, "sig")?;
    let created_at = extract_json_i64(event_json, "created_at")?;
    let kind = extract_json_i64(event_json, "kind")?;

    if kind != ROOM_EVENT_KIND as i64 {
        return None;
    }

    let escaped_content = json_escape(&content);
    let commitment = format!(
        "[0,\"{}\",{},{},[[\"t\",\"{}\"]],\"{}\"]",
        pubkey_hex, created_at, ROOM_EVENT_KIND, mat.tag_hex, escaped_content
    );
    let expected_id = sha256_bytes(&[commitment.as_bytes()]);
    let id_bytes = from_hex(&id_hex)?;
    if !ct_eq(&id_bytes, &expected_id) {
        return None;
    }

    let pubkey_bytes = from_hex(&pubkey_hex)?;
    let sig_bytes = from_hex(&sig_hex)?;
    if pubkey_bytes.len() != 32 || sig_bytes.len() != 64 {
        return None;
    }
    let vk = VerifyingKey::from_bytes(pubkey_bytes.as_slice()).ok()?;
    let sig = Signature::try_from(sig_bytes.as_slice()).ok()?;
    vk.verify_prehash(&expected_id, &sig).ok()?;

    let plaintext = decrypt_payload(room_code, &content)?;
    Some(format!("{}\t{}\t{}", pubkey_hex, created_at, plaintext))
}

/// Computes target listener playback position (ms) compensating for transit & clock offset.
pub fn compute_sync_position(
    host_pos_ms: i64,
    is_playing: bool,
    host_sent_ms: i64,
    local_now_ms: i64,
    clock_offset_ms: i64,
) -> i64 {
    let base = host_pos_ms.max(0);
    if !is_playing {
        return base;
    }
    let elapsed = (local_now_ms - host_sent_ms - clock_offset_ms).clamp(-2_000, 15_000);
    (base + elapsed).max(0)
}

// =========================================================================
// Minimal Hex, Base64 & JSON Helpers (Zero External Crates)
// =========================================================================

fn to_hex(bytes: &[u8]) -> String {
    const LUT: &[u8; 16] = b"0123456789abcdef";
    let mut out = String::with_capacity(bytes.len() * 2);
    for &b in bytes {
        out.push(LUT[(b >> 4) as usize] as char);
        out.push(LUT[(b & 0x0f) as usize] as char);
    }
    out
}

fn from_hex(s: &str) -> Option<Vec<u8>> {
    let bytes = s.as_bytes();
    if bytes.len() % 2 != 0 {
        return None;
    }
    let mut out = Vec::with_capacity(bytes.len() / 2);
    for pair in bytes.chunks_exact(2) {
        let hi = hex_nibble(pair[0])?;
        let lo = hex_nibble(pair[1])?;
        out.push((hi << 4) | lo);
    }
    Some(out)
}

fn hex_nibble(b: u8) -> Option<u8> {
    match b {
        b'0'..=b'9' => Some(b - b'0'),
        b'a'..=b'f' => Some(b - b'a' + 10),
        b'A'..=b'F' => Some(b - b'A' + 10),
        _ => None,
    }
}

fn base64_encode(input: &[u8]) -> String {
    const TABLE: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    let mut out = String::with_capacity(((input.len() + 2) / 3) * 4);
    let mut i = 0;
    while i < input.len() {
        let b0 = input[i] as u32;
        let b1 = if i + 1 < input.len() { input[i + 1] as u32 } else { 0 };
        let b2 = if i + 2 < input.len() { input[i + 2] as u32 } else { 0 };
        let triple = (b0 << 16) | (b1 << 8) | b2;
        out.push(TABLE[((triple >> 18) & 0x3f) as usize] as char);
        out.push(TABLE[((triple >> 12) & 0x3f) as usize] as char);
        if i + 1 < input.len() {
            out.push(TABLE[((triple >> 6) & 0x3f) as usize] as char);
        } else {
            out.push('=');
        }
        if i + 2 < input.len() {
            out.push(TABLE[(triple & 0x3f) as usize] as char);
        } else {
            out.push('=');
        }
        i += 3;
    }
    out
}

fn base64_decode(input: &str) -> Option<Vec<u8>> {
    let bytes: Vec<u8> = input
        .bytes()
        .filter(|b| !b.is_ascii_whitespace())
        .collect();
    if bytes.len() % 4 != 0 {
        return None;
    }
    let mut out = Vec::with_capacity((bytes.len() / 4) * 3);
    for chunk in bytes.chunks_exact(4) {
        let v0 = b64_val(chunk[0])?;
        let v1 = b64_val(chunk[1])?;
        out.push((v0 << 2) | (v1 >> 4));
        if chunk[2] != b'=' {
            let v2 = b64_val(chunk[2])?;
            out.push((v1 << 4) | (v2 >> 2));
            if chunk[3] != b'=' {
                let v3 = b64_val(chunk[3])?;
                out.push((v2 << 6) | v3);
            }
        }
    }
    Some(out)
}

fn b64_val(b: u8) -> Option<u8> {
    match b {
        b'A'..=b'Z' => Some(b - b'A'),
        b'a'..=b'z' => Some(b - b'a' + 26),
        b'0'..=b'9' => Some(b - b'0' + 52),
        b'+' => Some(62),
        b'/' => Some(63),
        _ => None,
    }
}

fn json_escape(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    for ch in s.chars() {
        match ch {
            '"' => out.push_str("\\\""),
            '\\' => out.push_str("\\\\"),
            '\n' => out.push_str("\\n"),
            '\r' => out.push_str("\\r"),
            '\t' => out.push_str("\\t"),
            c => out.push(c),
        }
    }
    out
}

fn find_json_value_start<'a>(json: &'a str, key: &str) -> Option<&'a str> {
    let needle = format!("\"{}\"", key);
    let mut rest = json;
    while let Some(pos) = rest.find(&needle) {
        let after = &rest[pos + needle.len()..];
        let trimmed = after.trim_start();
        if let Some(val) = trimmed.strip_prefix(':') {
            return Some(val.trim_start());
        }
        rest = after;
    }
    None
}

fn extract_json_string(json: &str, key: &str) -> Option<String> {
    let val = find_json_value_start(json, key)?;
    let mut chars = val.chars();
    if chars.next()? != '"' {
        return None;
    }
    let mut out = String::new();
    let mut escaped = false;
    for ch in chars {
        if escaped {
            match ch {
                '"' => out.push('"'),
                '\\' => out.push('\\'),
                '/' => out.push('/'),
                'n' => out.push('\n'),
                'r' => out.push('\r'),
                't' => out.push('\t'),
                other => out.push(other),
            }
            escaped = false;
        } else if ch == '\\' {
            escaped = true;
        } else if ch == '"' {
            return Some(out);
        } else {
            out.push(ch);
        }
    }
    None
}

fn extract_json_i64(json: &str, key: &str) -> Option<i64> {
    let val = find_json_value_start(json, key)?;
    let end = val
        .find(|c: char| !c.is_ascii_digit() && c != '-')
        .unwrap_or(val.len());
    val[..end].parse::<i64>().ok()
}


// =========================================================================
// Serverless Social Layer (ECDH + ChaCha20/HMAC-SHA256 + Nostr Kind 4424)
// =========================================================================

fn derive_social_keys(priv_bytes: &[u8], peer_xonly_pub: &[u8]) -> Option<([u8; 32], [u8; 32])> {
    if priv_bytes.len() != 32 || peer_xonly_pub.len() != 32 {
        return None;
    }
    let secret = SecretKey::from_slice(priv_bytes).ok()?;
    let mut sec1 = [0u8; 33];
    sec1[0] = 0x02;
    sec1[1..].copy_from_slice(peer_xonly_pub);
    let peer_pk = PublicKey::from_sec1_bytes(&sec1).ok()?;
    let shared = diffie_hellman(secret.to_nonzero_scalar(), peer_pk.as_affine());
    let shared_slice = shared.raw_secret_bytes().as_slice();
    let enc_key = sha256_bytes(&[b"upchord-social-v1:enc:", shared_slice]);
    let mac_key = sha256_bytes(&[b"upchord-social-v1:mac:", shared_slice]);
    Some((enc_key, mac_key))
}

fn encrypt_with_keys(enc_key: &[u8; 32], mac_key: &[u8; 32], plaintext: &str, nonce: &[u8]) -> Option<String> {
    if nonce.len() != NONCE_LEN {
        return None;
    }
    let mut nonce_arr = [0u8; NONCE_LEN];
    nonce_arr.copy_from_slice(nonce);

    let mut ct = plaintext.as_bytes().to_vec();
    chacha20_xor(enc_key, &nonce_arr, &mut ct);

    let ver = [WIRE_VERSION];
    let mac = hmac_sha256(mac_key, &[&ver, &nonce_arr, &ct]);

    let mut packet = Vec::with_capacity(1 + NONCE_LEN + ct.len() + MAC_LEN);
    packet.push(WIRE_VERSION);
    packet.extend_from_slice(&nonce_arr);
    packet.extend_from_slice(&ct);
    packet.extend_from_slice(&mac);
    Some(base64_encode(&packet))
}

fn decrypt_with_keys(enc_key: &[u8; 32], mac_key: &[u8; 32], b64_ciphertext: &str) -> Option<String> {
    let packet = base64_decode(b64_ciphertext)?;
    if packet.len() < 1 + NONCE_LEN + MAC_LEN || packet[0] != WIRE_VERSION {
        return None;
    }
    let nonce_slice = &packet[1..1 + NONCE_LEN];
    let mac_start = packet.len() - MAC_LEN;
    let ct_slice = &packet[1 + NONCE_LEN..mac_start];
    let mac_slice = &packet[mac_start..];

    let expected_mac = hmac_sha256(mac_key, &[&packet[0..1], nonce_slice, ct_slice]);
    if !ct_eq(mac_slice, &expected_mac) {
        return None;
    }

    let mut nonce_arr = [0u8; NONCE_LEN];
    nonce_arr.copy_from_slice(nonce_slice);
    let mut pt = ct_slice.to_vec();
    chacha20_xor(enc_key, &nonce_arr, &mut pt);
    String::from_utf8(pt).ok()
}

/// Builds a signed & ECDH-encrypted Nostr NIP-01 social event (kind 4424) for a specific peer.
pub fn build_social_event(
    priv_hex: &str,
    recipient_pub_hex: &str,
    plaintext: &str,
    created_at_sec: i64,
    nonce: &[u8],
) -> Option<String> {
    let priv_bytes = from_hex(priv_hex)?;
    let recipient_bytes = from_hex(recipient_pub_hex)?;
    if priv_bytes.len() != 32 || recipient_bytes.len() != 32 {
        return None;
    }
    let sk = SigningKey::from_bytes(priv_bytes.as_slice()).ok()?;
    let pubkey_hex = to_hex(sk.verifying_key().to_bytes().as_slice());
    let recipient_lower = to_hex(&recipient_bytes);

    let (enc_key, mac_key) = derive_social_keys(&priv_bytes, &recipient_bytes)?;
    let encrypted = encrypt_with_keys(&enc_key, &mac_key, plaintext, nonce)?;
    let escaped_content = json_escape(&encrypted);

    let commitment = format!(
        "[0,\"{}\",{},{},[[\"p\",\"{}\"],[\"t\",\"{}\"]],\"{}\"]",
        pubkey_hex, created_at_sec, SOCIAL_EVENT_KIND, recipient_lower, SOCIAL_TAG, escaped_content
    );
    let id_bytes = sha256_bytes(&[commitment.as_bytes()]);
    let id_hex = to_hex(&id_bytes);

    let sig: Signature = sk.sign_prehash(&id_bytes).ok()?;
    let sig_hex = to_hex(&sig.to_bytes());

    let frame = format!(
        "[\"EVENT\",{{\"id\":\"{}\",\"pubkey\":\"{}\",\"created_at\":{},\"kind\":{},\"tags\":[[\"p\",\"{}\"],[\"t\",\"{}\"]],\"content\":\"{}\",\"sig\":\"{}\"}}]",
        id_hex, pubkey_hex, created_at_sec, SOCIAL_EVENT_KIND, recipient_lower, SOCIAL_TAG, escaped_content, sig_hex
    );
    Some(frame)
}

/// Verifies BIP-340 Schnorr signature & decrypts an incoming kind 4424 social event addressed to `priv_hex`.
/// Returns `"<sender_pubkey>\t<created_at>\t<plaintext>"` on success.
pub fn verify_and_decrypt_social_event(priv_hex: &str, event_json: &str) -> Option<String> {
    let priv_bytes = from_hex(priv_hex)?;
    if priv_bytes.len() != 32 {
        return None;
    }
    let my_sk = SigningKey::from_bytes(priv_bytes.as_slice()).ok()?;
    let my_pub_hex = to_hex(my_sk.verifying_key().to_bytes().as_slice());

    let id_hex = extract_json_string(event_json, "id")?;
    let sender_pub_hex = extract_json_string(event_json, "pubkey")?;
    let content = extract_json_string(event_json, "content")?;
    let sig_hex = extract_json_string(event_json, "sig")?;
    let created_at = extract_json_i64(event_json, "created_at")?;
    let kind = extract_json_i64(event_json, "kind")?;

    if kind != SOCIAL_EVENT_KIND as i64 {
        return None;
    }

    let escaped_content = json_escape(&content);
    let commitment = format!(
        "[0,\"{}\",{},{},[[\"p\",\"{}\"],[\"t\",\"{}\"]],\"{}\"]",
        sender_pub_hex, created_at, SOCIAL_EVENT_KIND, my_pub_hex, SOCIAL_TAG, escaped_content
    );
    let expected_id = sha256_bytes(&[commitment.as_bytes()]);
    let id_bytes = from_hex(&id_hex)?;
    if !ct_eq(&id_bytes, &expected_id) {
        return None;
    }

    let sender_bytes = from_hex(&sender_pub_hex)?;
    let sig_bytes = from_hex(&sig_hex)?;
    if sender_bytes.len() != 32 || sig_bytes.len() != 64 {
        return None;
    }
    let vk = VerifyingKey::from_bytes(sender_bytes.as_slice()).ok()?;
    let sig = Signature::try_from(sig_bytes.as_slice()).ok()?;
    vk.verify_prehash(&expected_id, &sig).ok()?;

    let (enc_key, mac_key) = derive_social_keys(&priv_bytes, &sender_bytes)?;
    let plaintext = decrypt_with_keys(&enc_key, &mac_key, &content)?;
    Some(format!("{}\t{}\t{}", sender_pub_hex, created_at, plaintext))
}

#[cfg(test)]
mod tests {
    use super::*;

    const TEST_PRIV: &str = "1111111111111111111111111111111111111111111111111111111111111111";

    #[test]
    fn room_encryption_roundtrips_and_rejects_wrong_code_or_tamper() {
        let nonce = [7u8; NONCE_LEN];
        let payload = "{\"type\":\"state\",\"videoId\":\"dQw4w9WgXcQ\",\"positionMs\":42100}";
        let enc = encrypt_payload("UPCHORD-4829", payload, &nonce).expect("encrypt");
        let dec = decrypt_payload("upchord 4829", &enc).expect("decrypt normalized code");
        assert_eq!(dec, payload);
        assert!(decrypt_payload("UPCHORD-9999", &enc).is_none());

        let mut raw = base64_decode(&enc).expect("b64");
        raw[15] ^= 0x01;
        let tampered = base64_encode(&raw);
        assert!(decrypt_payload("UPCHORD-4829", &tampered).is_none());
    }

    #[test]
    fn nostr_event_signs_verifies_and_decrypts() {
        let nonce = [3u8; NONCE_LEN];
        let payload = "{\"type\":\"state\",\"videoId\":\"abc123\",\"isPlaying\":true}";
        let frame = build_signed_event(TEST_PRIV, "UPCHORD-7741", payload, 1_760_000_000, &nonce)
            .expect("build signed event");
        // Extract inner event object from ["EVENT",{...}]
        let obj_start = frame.find('{').expect("obj start");
        let obj_end = frame.rfind('}').expect("obj end");
        let event_json = &frame[obj_start..=obj_end];

        let opened = verify_and_decrypt_event("UPCHORD-7741", event_json).expect("verify+decrypt");
        let parts: Vec<&str> = opened.splitn(3, '\t').collect();
        assert_eq!(parts.len(), 3);
        assert_eq!(parts[0], public_key_hex(TEST_PRIV).expect("pk"));
        assert_eq!(parts[1], "1760000000");
        assert_eq!(parts[2], payload);

        // Tampering with event JSON breaks Schnorr verification
        let tampered = event_json.replace("1760000000", "1760000001");
        assert!(verify_and_decrypt_event("UPCHORD-7741", &tampered).is_none());
    }

    #[test]
    fn sync_position_compensates_elapsed_when_playing() {
        assert_eq!(compute_sync_position(10_000, true, 100_000, 100_450, 50), 10_400);
        assert_eq!(compute_sync_position(10_000, false, 100_000, 105_000, 0), 10_000);
    }

    #[test]
    fn social_ecdh_event_roundtrips_between_two_peers() {
        let alice_priv = "1111111111111111111111111111111111111111111111111111111111111111";
        let bob_priv = "2222222222222222222222222222222222222222222222222222222222222222";
        let eve_priv = "3333333333333333333333333333333333333333333333333333333333333333";
        let alice_pub = public_key_hex(alice_priv).expect("alice pk");
        let bob_pub = public_key_hex(bob_priv).expect("bob pk");

        let nonce = [9u8; NONCE_LEN];
        let payload = "{\"type\":\"dm\",\"text\":\"Selam, odaya gel!\"}";
        let frame = build_social_event(alice_priv, &bob_pub, payload, 1_760_000_123, &nonce)
            .expect("build social event");
        let obj_start = frame.find('{').expect("obj start");
        let obj_end = frame.rfind('}').expect("obj end");
        let event_json = &frame[obj_start..=obj_end];

        let opened = verify_and_decrypt_social_event(bob_priv, event_json).expect("bob decrypts");
        let parts: Vec<&str> = opened.splitn(3, '\t').collect();
        assert_eq!(parts.len(), 3);
        assert_eq!(parts[0], alice_pub);
        assert_eq!(parts[1], "1760000123");
        assert_eq!(parts[2], payload);

        // Third party cannot decrypt or verify as recipient
        assert!(verify_and_decrypt_social_event(eve_priv, event_json).is_none());
    }
}
