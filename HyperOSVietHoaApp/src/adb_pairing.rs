use std::net::{IpAddr, SocketAddr, TcpStream};
use std::path::Path;
use std::time::Duration;

use aes_gcm::aead::{Aead as _, KeyInit as _};
use aes_gcm::{Aes128Gcm, Nonce};
use curve25519_dalek::constants::ED25519_BASEPOINT_POINT;
use curve25519_dalek::edwards::{CompressedEdwardsY, EdwardsPoint};
use curve25519_dalek::scalar::Scalar;
use hkdf::Hkdf;
use rand::RngCore as _;
use rand::rngs::OsRng;
use rustls::pki_types::ServerName;
use rustls::{ClientConnection, StreamOwned};
use sha2::{Digest as _, Sha256, Sha512};

use crate::adb_crypto::{build_rustls_client_config, ensure_identity};

const M_BYTES: [u8; 32] = [
    0x5a, 0xda, 0x7e, 0x4b, 0xf6, 0xdd, 0xd9, 0xad, 0xb6, 0x62, 0x6d, 0x32, 0x13, 0x1c, 0x6b,
    0x5c, 0x51, 0xa1, 0xe3, 0x47, 0xa3, 0x47, 0x8f, 0x53, 0xcf, 0xcf, 0x44, 0x1b, 0x88, 0xee,
    0xd1, 0x2e,
];
const N_BYTES: [u8; 32] = [
    0x10, 0xe3, 0xdf, 0x0a, 0xe3, 0x7d, 0x8e, 0x7a, 0x99, 0xb5, 0xfe, 0x74, 0xb4, 0x46, 0x72,
    0x10, 0x3d, 0xbd, 0xdc, 0xbd, 0x06, 0xaf, 0x68, 0x0d, 0x71, 0x32, 0x9a, 0x11, 0x69, 0x3b,
    0xc7, 0x78,
];

// AOSP pairing_auth.cpp uses sizeof(kClientName) / sizeof(kServerName), including trailing NUL.
const CLIENT_NAME: &[u8] = b"adb pair client\0";
const SERVER_NAME: &[u8] = b"adb pair server\0";
// AOSP tls_connection.cpp uses sizeof(kExportedKeyLabel), including trailing NUL.
const EXPORTED_KEY_LABEL: &[u8] = b"adb-label\0";
const EXPORTED_KEY_LEN: usize = 64;
// AOSP aes_128_gcm.cpp uses sizeof(info) - 1 (no trailing NUL).
const HKDF_INFO: &[u8] = b"adb pairing_auth aes-128-gcm key";

const HEADER_VERSION: u8 = 1;
const PACKET_SPAKE2_MSG: u8 = 0;
const PACKET_PEER_INFO: u8 = 1;
const PEER_INFO_SIZE: usize = 8192;
const PEER_INFO_TYPE_RSA_PUBKEY: u8 = 0;
const MAX_PAYLOAD_SIZE: usize = PEER_INFO_SIZE * 2;
const PAIR_TIMEOUT: Duration = Duration::from_secs(10);

#[derive(Clone, Copy, PartialEq, Eq)]
enum SpakeRole {
    Alice,
    #[cfg(test)]
    Bob,
}

struct Spake2Ctx {
    role: SpakeRole,
    my_name: &'static [u8],
    their_name: &'static [u8],
    ephemeral_scalar: Scalar,
    password_hash: [u8; 64],
    password_scalar_div8: Scalar,
    my_msg: [u8; 32],
}

fn decode_point(bytes: &[u8; 32]) -> Result<EdwardsPoint, String> {
    CompressedEdwardsY(*bytes)
        .decompress()
        .ok_or_else(|| "Điểm Ed25519 không hợp lệ".to_owned())
}

fn update_len_prefixed(hasher: &mut Sha512, data: &[u8]) {
    hasher.update((data.len() as u64).to_le_bytes());
    hasher.update(data);
}

impl Spake2Ctx {
    fn new(
        role: SpakeRole,
        my_name: &'static [u8],
        their_name: &'static [u8],
        password: &[u8],
    ) -> Result<Self, String> {
        let mut rand_bytes = [0u8; 64];
        OsRng.fill_bytes(&mut rand_bytes);
        let ephemeral_scalar = Scalar::from_bytes_mod_order_wide(&rand_bytes);

        let digest = Sha512::digest(password);
        let mut password_hash = [0u8; 64];
        password_hash.copy_from_slice(&digest);
        let s = Scalar::from_bytes_mod_order_wide(&password_hash);
        // Multiply M/N by cofactor 8 and scale by s * 8^-1 mod l to match BoringSSL's
        // prime-order mask without small-order torsion leakage.
        let password_scalar_div8 = s * Scalar::from(8u8).invert();

        let p = (ED25519_BASEPOINT_POINT * ephemeral_scalar).mul_by_cofactor();
        let my_base = match role {
            SpakeRole::Alice => decode_point(&M_BYTES)?,
            #[cfg(test)]
            SpakeRole::Bob => decode_point(&N_BYTES)?,
        };
        let mask = my_base.mul_by_cofactor() * password_scalar_div8;
        let my_msg = (p + mask).compress().to_bytes();

        Ok(Self {
            role,
            my_name,
            their_name,
            ephemeral_scalar,
            password_hash,
            password_scalar_div8,
            my_msg,
        })
    }

    fn process_msg(&self, their_msg: &[u8]) -> Result<[u8; 64], String> {
        if their_msg.len() != 32 {
            return Err("Thông điệp SPAKE2 không đúng độ dài".to_owned());
        }
        let mut raw = [0u8; 32];
        raw.copy_from_slice(their_msg);
        let q_star = CompressedEdwardsY(raw)
            .decompress()
            .ok_or_else(|| "Khóa SPAKE2 từ thiết bị không hợp lệ".to_owned())?;
        let peer_base = match self.role {
            SpakeRole::Alice => decode_point(&N_BYTES)?,
            #[cfg(test)]
            SpakeRole::Bob => decode_point(&M_BYTES)?,
        };
        let peers_mask = peer_base.mul_by_cofactor() * self.password_scalar_div8;
        let dh_shared = ((q_star - peers_mask).mul_by_cofactor() * self.ephemeral_scalar)
            .compress()
            .to_bytes();

        let mut hasher = Sha512::new();
        if self.role == SpakeRole::Alice {
            update_len_prefixed(&mut hasher, self.my_name);
            update_len_prefixed(&mut hasher, self.their_name);
            update_len_prefixed(&mut hasher, &self.my_msg);
            update_len_prefixed(&mut hasher, their_msg);
        } else {
            update_len_prefixed(&mut hasher, self.their_name);
            update_len_prefixed(&mut hasher, self.my_name);
            update_len_prefixed(&mut hasher, their_msg);
            update_len_prefixed(&mut hasher, &self.my_msg);
        }
        update_len_prefixed(&mut hasher, &dh_shared);
        update_len_prefixed(&mut hasher, &self.password_hash);

        let digest = hasher.finalize();
        let mut key = [0u8; 64];
        key.copy_from_slice(&digest);
        Ok(key)
    }
}

fn derive_aes_cipher(key_material: &[u8; 64]) -> Result<Aes128Gcm, String> {
    let hk = Hkdf::<Sha256>::new(None, key_material);
    let mut aes_key = [0u8; 16];
    hk.expand(HKDF_INFO, &mut aes_key)
        .map_err(|_| "Không tạo được khóa mã hóa AES-128-GCM".to_owned())?;
    Aes128Gcm::new_from_slice(&aes_key).map_err(|_| "Khóa AES-128-GCM không hợp lệ".to_owned())
}

fn write_pairing_packet<W: std::io::Write>(
    stream: &mut W,
    pkt_type: u8,
    payload: &[u8],
) -> Result<(), String> {
    let mut header = [0u8; 6];
    header[0] = HEADER_VERSION;
    header[1] = pkt_type;
    header[2..6].copy_from_slice(&(payload.len() as u32).to_be_bytes());
    stream
        .write_all(&header)
        .map_err(|e| format!("Lỗi gửi header ghép nối: {e}"))?;
    stream
        .write_all(payload)
        .map_err(|e| format!("Lỗi gửi dữ liệu ghép nối: {e}"))?;
    stream
        .flush()
        .map_err(|e| format!("Lỗi xả bộ đệm ghép nối: {e}"))
}

fn read_pairing_packet<R: std::io::Read>(
    stream: &mut R,
    expected_type: u8,
) -> Result<Vec<u8>, String> {
    let mut header = [0u8; 6];
    stream
        .read_exact(&mut header)
        .map_err(|e| format!("Lỗi đọc phản hồi ghép nối: {e}"))?;
    if header[0] != HEADER_VERSION {
        return Err(format!("Phiên bản ghép nối không hỗ trợ: {}", header[0]));
    }
    if header[1] != expected_type {
        return Err(format!(
            "Loại gói ghép nối không khớp (mong đợi {expected_type}, nhận {})",
            header[1]
        ));
    }
    let payload_len = u32::from_be_bytes([header[2], header[3], header[4], header[5]]) as usize;
    if payload_len == 0 || payload_len > MAX_PAYLOAD_SIZE {
        return Err(format!("Kích thước gói ghép nối không hợp lệ: {payload_len}"));
    }
    let mut payload = vec![0u8; payload_len];
    stream
        .read_exact(&mut payload)
        .map_err(|e| format!("Lỗi đọc nội dung gói ghép nối: {e}"))?;
    Ok(payload)
}

fn build_peer_info(adb_pubkey_str: &str) -> Result<Vec<u8>, String> {
    let key_bytes = adb_pubkey_str.as_bytes();
    if key_bytes.len() + 1 > PEER_INFO_SIZE - 1 {
        return Err("Khóa công khai ADB quá lớn".to_owned());
    }
    let mut buf = vec![0u8; PEER_INFO_SIZE];
    buf[0] = PEER_INFO_TYPE_RSA_PUBKEY;
    buf[1..1 + key_bytes.len()].copy_from_slice(key_bytes);
    Ok(buf)
}

fn encrypt_peer_info(cipher: &Aes128Gcm, plaintext: &[u8], seq: u64) -> Result<Vec<u8>, String> {
    let mut nonce_bytes = [0u8; 12];
    nonce_bytes[0..8].copy_from_slice(&seq.to_le_bytes());
    cipher
        .encrypt(Nonce::from_slice(&nonce_bytes), plaintext)
        .map_err(|_| "Lỗi mã hóa thông tin ghép nối".to_owned())
}

fn decrypt_peer_info(cipher: &Aes128Gcm, ciphertext: &[u8], seq: u64) -> Result<Vec<u8>, String> {
    let mut nonce_bytes = [0u8; 12];
    nonce_bytes[0..8].copy_from_slice(&seq.to_le_bytes());
    cipher
        .decrypt(Nonce::from_slice(&nonce_bytes), ciphertext)
        .map_err(|_| "Mã ghép nối không đúng hoặc đã hết hạn".to_owned())
}

pub fn pair_wireless(
    key_dir: &Path,
    host: &str,
    port: u16,
    pairing_code: &str,
) -> Result<(), String> {
    let code = pairing_code.trim();
    if code.is_empty() || code.len() != 6 || !code.bytes().all(|b| b.is_ascii_digit()) {
        return Err("Mã ghép nối phải gồm đúng 6 chữ số".to_owned());
    }

    let identity = ensure_identity(key_dir)?;
    let tls_cfg = build_rustls_client_config(&identity)?;
    let addr: SocketAddr = format!("{host}:{port}")
        .parse()
        .map_err(|e| format!("Địa chỉ ghép nối không hợp lệ: {e}"))?;

    let tcp = TcpStream::connect_timeout(&addr, PAIR_TIMEOUT)
        .map_err(|e| format!("Không kết nối được cổng ghép nối ({port}): {e}"))?;
    tcp.set_nodelay(true).ok();
    tcp.set_read_timeout(Some(PAIR_TIMEOUT)).ok();
    tcp.set_write_timeout(Some(PAIR_TIMEOUT)).ok();

    let server_ip: IpAddr = addr.ip();
    let server_name = ServerName::IpAddress(server_ip.into());
    let conn = ClientConnection::new(tls_cfg, server_name)
        .map_err(|e| format!("Lỗi khởi tạo TLS ghép nối: {e}"))?;
    let mut stream = StreamOwned::new(conn, tcp);
    while stream.conn.is_handshaking() {
        stream
            .conn
            .complete_io(&mut stream.sock)
            .map_err(|e| format!("Lỗi bắt tay bảo mật ghép nối: {e}"))?;
    }

    let exported = stream
        .conn
        .export_keying_material([0u8; EXPORTED_KEY_LEN], EXPORTED_KEY_LABEL, None)
        .map_err(|e| format!("Lỗi xuất khóa phiên TLS: {e}"))?;

    let mut pswd = Vec::with_capacity(code.len() + EXPORTED_KEY_LEN);
    pswd.extend_from_slice(code.as_bytes());
    pswd.extend_from_slice(&exported);

    let spake = Spake2Ctx::new(SpakeRole::Alice, CLIENT_NAME, SERVER_NAME, &pswd)?;
    write_pairing_packet(&mut stream, PACKET_SPAKE2_MSG, &spake.my_msg)?;
    let their_msg = read_pairing_packet(&mut stream, PACKET_SPAKE2_MSG)?;
    let key_material = spake.process_msg(&their_msg)?;
    let cipher = derive_aes_cipher(&key_material)?;

    let peer_info = build_peer_info(&identity.adb_pubkey_str)?;
    let encrypted = encrypt_peer_info(&cipher, &peer_info, 0)?;
    write_pairing_packet(&mut stream, PACKET_PEER_INFO, &encrypted)?;

    let their_encrypted = read_pairing_packet(&mut stream, PACKET_PEER_INFO)?;
    let their_plain = decrypt_peer_info(&cipher, &their_encrypted, 0)?;
    if their_plain.len() != PEER_INFO_SIZE {
        return Err(format!(
            "Kích thước thông tin thiết bị trả về không khớp ({})",
            their_plain.len()
        ));
    }

    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_spake2_and_peer_info_roundtrip() {
        let pswd = b"123456extra_exported_key_material_0123456789";
        let alice = Spake2Ctx::new(SpakeRole::Alice, CLIENT_NAME, SERVER_NAME, pswd).expect("alice");
        let bob = Spake2Ctx::new(SpakeRole::Bob, SERVER_NAME, CLIENT_NAME, pswd).expect("bob");

        let k_a = alice.process_msg(&bob.my_msg).expect("alice key");
        let k_b = bob.process_msg(&alice.my_msg).expect("bob key");
        assert_eq!(k_a, k_b);

        let c_a = derive_aes_cipher(&k_a).expect("cipher a");
        let c_b = derive_aes_cipher(&k_b).expect("cipher b");
        let info = build_peer_info("AAAA testkey@android").expect("peer info");
        assert_eq!(info.len(), PEER_INFO_SIZE);
        let enc = encrypt_peer_info(&c_a, &info, 0).expect("encrypt");
        assert_eq!(enc.len(), PEER_INFO_SIZE + 16);
        let dec = decrypt_peer_info(&c_b, &enc, 0).expect("decrypt");
        assert_eq!(dec, info);
    }

    #[test]
    fn test_spake2_rejects_wrong_password_and_corrupt_msg() {
        let alice =
            Spake2Ctx::new(SpakeRole::Alice, CLIENT_NAME, SERVER_NAME, b"111111secret").expect("a");
        let bob =
            Spake2Ctx::new(SpakeRole::Bob, SERVER_NAME, CLIENT_NAME, b"222222secret").expect("b");
        let k_a = alice.process_msg(&bob.my_msg).expect("k_a");
        let k_b = bob.process_msg(&alice.my_msg).expect("k_b");
        assert_ne!(k_a, k_b);

        let c_a = derive_aes_cipher(&k_a).expect("c_a");
        let c_b = derive_aes_cipher(&k_b).expect("c_b");
        let enc = encrypt_peer_info(&c_a, b"payload", 0).expect("enc");
        assert!(decrypt_peer_info(&c_b, &enc, 0).is_err());

        let mut bad = bob.my_msg;
        bad[0] ^= 0x01;
        if let Ok(k_bad) = alice.process_msg(&bad) {
            assert_ne!(k_bad, k_b);
        }
    }
}
