use std::fs;
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex, OnceLock};

use base64::Engine as _;
use base64::engine::general_purpose::STANDARD as BASE64_STANDARD;
use num_bigint_dig::BigUint;
use pkcs8::{DecodePrivateKey as _, EncodePrivateKey as _};
use rand::rngs::OsRng;
use rcgen::{
    BasicConstraints, CertificateParams, DnType, IsCa, KeyPair, KeyUsagePurpose,
};
use rsa::traits::PublicKeyParts as _;
use rsa::{Pkcs1v15Sign, RsaPrivateKey, RsaPublicKey};
use rustls::client::danger::{HandshakeSignatureValid, ServerCertVerified, ServerCertVerifier};
use rustls::crypto::{CryptoProvider, verify_tls12_signature, verify_tls13_signature};
use rustls::pki_types::{CertificateDer, PrivateKeyDer, PrivatePkcs8KeyDer, ServerName, UnixTime};
use rustls::{ClientConfig, DigitallySignedStruct, Error as TlsError, SignatureScheme};
use sha1::Sha1;

const PKCS8_FILE: &str = "adbkey.pk8";
const CERT_FILE: &str = "adbkey.cert.der";
const ANDROID_PUBKEY_MODULUS_SIZE: usize = 256;
const ANDROID_PUBKEY_MODULUS_WORDS: u32 = (ANDROID_PUBKEY_MODULUS_SIZE / 4) as u32;
pub const ANDROID_PUBKEY_ENCODED_SIZE: usize = 4 + 4 + ANDROID_PUBKEY_MODULUS_SIZE * 2 + 4;
const ADB_KEY_IDENTITY: &str = "hypervh@android";
const ADB_TOKEN_SIZE: usize = 20;

#[derive(Clone)]
pub struct AdbIdentity {
    pub priv_key: RsaPrivateKey,
    pub pkcs8_der: Vec<u8>,
    pub cert_der: Vec<u8>,
    pub adb_pubkey_str: String,
}

pub struct CachedAdbCrypto {
    pub identity: AdbIdentity,
    pub tls_config: Arc<ClientConfig>,
}

struct CachedCryptoEntry {
    key_dir: PathBuf,
    crypto: Arc<CachedAdbCrypto>,
}

static CRYPTO_CACHE: OnceLock<Mutex<Option<CachedCryptoEntry>>> = OnceLock::new();

pub fn ensure_cached_crypto(key_dir: &Path) -> Result<Arc<CachedAdbCrypto>, String> {
    let cache = CRYPTO_CACHE.get_or_init(|| Mutex::new(None));
    {
        let guard = cache
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner);
        if let Some(entry) = guard.as_ref()
            && entry.key_dir == key_dir
        {
            return Ok(Arc::clone(&entry.crypto));
        }
    }
    let identity = ensure_identity(key_dir)?;
    let tls_config = build_rustls_client_config(&identity)?;
    let crypto = Arc::new(CachedAdbCrypto {
        identity,
        tls_config,
    });
    let mut guard = cache
        .lock()
        .unwrap_or_else(std::sync::PoisonError::into_inner);
    *guard = Some(CachedCryptoEntry {
        key_dir: key_dir.to_path_buf(),
        crypto: Arc::clone(&crypto),
    });
    Ok(crypto)
}

#[derive(Debug)]
struct AcceptAnyServerCert {
    provider: Arc<CryptoProvider>,
}

impl ServerCertVerifier for AcceptAnyServerCert {
    fn verify_server_cert(
        &self,
        _end_entity: &CertificateDer<'_>,
        _intermediates: &[CertificateDer<'_>],
        _server_name: &ServerName<'_>,
        _ocsp_response: &[u8],
        _now: UnixTime,
    ) -> Result<ServerCertVerified, TlsError> {
        // Matches AOSP TlsConnection SetCertVerifyCallback returning 1:
        // pairing uses SPAKE2 bound to exported TLS keying material,
        // and adbd TLS uses self-signed certificates.
        Ok(ServerCertVerified::assertion())
    }

    fn verify_tls12_signature(
        &self,
        message: &[u8],
        cert: &CertificateDer<'_>,
        dss: &DigitallySignedStruct,
    ) -> Result<HandshakeSignatureValid, TlsError> {
        verify_tls12_signature(
            message,
            cert,
            dss,
            &self.provider.signature_verification_algorithms,
        )
    }

    fn verify_tls13_signature(
        &self,
        message: &[u8],
        cert: &CertificateDer<'_>,
        dss: &DigitallySignedStruct,
    ) -> Result<HandshakeSignatureValid, TlsError> {
        verify_tls13_signature(
            message,
            cert,
            dss,
            &self.provider.signature_verification_algorithms,
        )
    }

    fn supported_verify_schemes(&self) -> Vec<SignatureScheme> {
        self.provider
            .signature_verification_algorithms
            .supported_schemes()
    }
}

fn write_atomic_private(path: &Path, bytes: &[u8]) -> Result<(), String> {
    let tmp = path.with_extension("tmp");
    fs::write(&tmp, bytes).map_err(|e| format!("Không ghi được khóa ADB: {e}"))?;
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt as _;
        let _ = fs::set_permissions(&tmp, fs::Permissions::from_mode(0o600));
    }
    fs::rename(&tmp, path).map_err(|e| format!("Không lưu được khóa ADB: {e}"))
}

fn generate_self_signed_cert_der(pkcs8_der: &[u8]) -> Result<Vec<u8>, String> {
    let key_der = PrivatePkcs8KeyDer::from(pkcs8_der);
    let key_pair = KeyPair::from_pkcs8_der_and_sign_algo(&key_der, &rcgen::PKCS_RSA_SHA256)
        .map_err(|e| format!("Lỗi nạp khóa riêng tạo chứng chỉ: {e}"))?;
    let mut params = CertificateParams::default();
    params.is_ca = IsCa::Ca(BasicConstraints::Unconstrained);
    params.key_usages = vec![
        KeyUsagePurpose::KeyCertSign,
        KeyUsagePurpose::CrlSign,
        KeyUsagePurpose::DigitalSignature,
    ];
    params
        .distinguished_name
        .push(DnType::CountryName, "US");
    params
        .distinguished_name
        .push(DnType::OrganizationName, "Android");
    params.distinguished_name.push(DnType::CommonName, "Adb");
    params.not_before = rcgen::date_time_ymd(2024, 1, 1);
    params.not_after = rcgen::date_time_ymd(2036, 1, 1);
    let cert = params
        .self_signed(&key_pair)
        .map_err(|e| format!("Lỗi tạo chứng chỉ X.509 ADB: {e}"))?;
    Ok(cert.der().to_vec())
}

pub fn ensure_identity(key_dir: &Path) -> Result<AdbIdentity, String> {
    fs::create_dir_all(key_dir).map_err(|e| format!("Không tạo được thư mục khóa ADB: {e}"))?;
    let pk8_path = key_dir.join(PKCS8_FILE);
    let cert_path = key_dir.join(CERT_FILE);

    if pk8_path.is_file()
        && cert_path.is_file()
        && let (Ok(pkcs8_der), Ok(cert_der)) = (fs::read(&pk8_path), fs::read(&cert_path))
        && let Ok(priv_key) = RsaPrivateKey::from_pkcs8_der(&pkcs8_der)
        && !cert_der.is_empty()
    {
        let pub_key = RsaPublicKey::from(&priv_key);
        let adb_pubkey_str = adb_pubkey_string(&pub_key)?;
        return Ok(AdbIdentity {
            priv_key,
            pkcs8_der,
            cert_der,
            adb_pubkey_str,
        });
    }

    let priv_key = RsaPrivateKey::new(&mut OsRng, 2048)
        .map_err(|e| format!("Lỗi tạo khóa RSA-2048 ADB: {e}"))?;
    let pkcs8_der = priv_key
        .to_pkcs8_der()
        .map_err(|e| format!("Lỗi mã hóa PKCS#8 ADB: {e}"))?
        .as_bytes()
        .to_vec();
    let cert_der = generate_self_signed_cert_der(&pkcs8_der)?;

    write_atomic_private(&pk8_path, &pkcs8_der)?;
    write_atomic_private(&cert_path, &cert_der)?;

    let pub_key = RsaPublicKey::from(&priv_key);
    let adb_pubkey_str = adb_pubkey_string(&pub_key)?;
    Ok(AdbIdentity {
        priv_key,
        pkcs8_der,
        cert_der,
        adb_pubkey_str,
    })
}

fn compute_n0inv(n: &BigUint) -> u32 {
    let le = n.to_bytes_le();
    let mut b = [0u8; 4];
    let take = le.len().min(4);
    b[..take].copy_from_slice(&le[..take]);
    let n0_u64 = u32::from_le_bytes(b) as u64;
    // Newton's method for modular inverse of odd n0 modulo 2^32.
    let mut inv = 1u64;
    for _ in 0..5 {
        inv = inv.wrapping_mul(2u64.wrapping_sub(n0_u64.wrapping_mul(inv)));
    }
    0u32.wrapping_sub(inv as u32)
}

fn write_le_padded(dst: &mut [u8], value: &BigUint) -> Result<(), String> {
    let le = value.to_bytes_le();
    if le.len() > dst.len() {
        return Err("Kích thước khóa RSA vượt quá 2048-bit".to_owned());
    }
    dst.fill(0);
    dst[..le.len()].copy_from_slice(&le);
    Ok(())
}

pub fn encode_android_pubkey(pub_key: &RsaPublicKey) -> Result<[u8; ANDROID_PUBKEY_ENCODED_SIZE], String> {
    let n = pub_key.n();
    let e = pub_key.e();
    let n_bytes = n.to_bytes_le();
    if n_bytes.len() > ANDROID_PUBKEY_MODULUS_SIZE {
        return Err("Khóa RSA không phải 2048-bit".to_owned());
    }
    let e_le = e.to_bytes_le();
    if e_le.is_empty() || e_le.len() > 4 {
        return Err("Số mũ RSA vượt quá 32-bit".to_owned());
    }
    let mut exp_bytes = [0u8; 4];
    exp_bytes[..e_le.len()].copy_from_slice(&e_le);
    let exp_u32 = u32::from_le_bytes(exp_bytes);

    let n0inv = compute_n0inv(n);
    let r = BigUint::from(1u8) << (ANDROID_PUBKEY_MODULUS_SIZE * 8);
    let rr = (&r * &r) % n;

    let mut out = [0u8; ANDROID_PUBKEY_ENCODED_SIZE];
    out[0..4].copy_from_slice(&ANDROID_PUBKEY_MODULUS_WORDS.to_le_bytes());
    out[4..8].copy_from_slice(&n0inv.to_le_bytes());
    write_le_padded(&mut out[8..8 + ANDROID_PUBKEY_MODULUS_SIZE], n)?;
    write_le_padded(
        &mut out[8 + ANDROID_PUBKEY_MODULUS_SIZE..8 + ANDROID_PUBKEY_MODULUS_SIZE * 2],
        &rr,
    )?;
    out[8 + ANDROID_PUBKEY_MODULUS_SIZE * 2..ANDROID_PUBKEY_ENCODED_SIZE]
        .copy_from_slice(&exp_u32.to_le_bytes());
    Ok(out)
}

pub fn adb_pubkey_string(pub_key: &RsaPublicKey) -> Result<String, String> {
    let raw = encode_android_pubkey(pub_key)?;
    Ok(format!("{} {ADB_KEY_IDENTITY}", BASE64_STANDARD.encode(raw)))
}

pub fn sign_adb_token(priv_key: &RsaPrivateKey, token: &[u8]) -> Result<Vec<u8>, String> {
    if token.len() != ADB_TOKEN_SIZE {
        return Err(format!("Token xác thực ADB sai độ dài: {}", token.len()));
    }
    // adbd verifies RSA_verify(NID_sha1, token, 20, sig), which signs the raw
    // 20-byte token wrapped in the SHA-1 DigestInfo without hashing it again.
    priv_key
        .sign(Pkcs1v15Sign::new::<Sha1>(), token)
        .map_err(|e| format!("Lỗi ký token ADB: {e}"))
}

pub fn clear_cached_crypto() {
    if let Some(cache) = CRYPTO_CACHE.get() {
        let mut guard = cache
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner);
        *guard = None;
    }
}

pub fn build_rustls_client_config(identity: &AdbIdentity) -> Result<Arc<ClientConfig>, String> {
    // Android adbd local loopback TLS 1.3 works with standard ring ciphers; avoid aws-lc-rs CMake deps.
    #[allow(deprecated)]
    let provider = Arc::new(rustls::crypto::ring::default_provider());
    let verifier = Arc::new(AcceptAnyServerCert {
        provider: Arc::clone(&provider),
    });
    let cert = CertificateDer::from(identity.cert_der.clone());
    let key = PrivateKeyDer::Pkcs8(PrivatePkcs8KeyDer::from(identity.pkcs8_der.clone()));
    let mut cfg = ClientConfig::builder_with_provider(provider)
        .with_protocol_versions(&[&rustls::version::TLS13])
        .map_err(|e| format!("Lỗi cấu hình TLS 1.3: {e}"))?
        .dangerous()
        .with_custom_certificate_verifier(verifier)
        .with_client_auth_cert(vec![cert], key)
        .map_err(|e| format!("Lỗi gắn chứng chỉ client TLS: {e}"))?;
    cfg.resumption = rustls::client::Resumption::disabled();
    Ok(Arc::new(cfg))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_identity_roundtrip_pubkey_and_sign() {
        let dir = std::env::temp_dir().join(format!("hyper_vh_adb_crypto_{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);

        let id1 = ensure_identity(&dir).expect("create identity");
        let id2 = ensure_identity(&dir).expect("reload identity");
        assert_eq!(id1.adb_pubkey_str, id2.adb_pubkey_str);
        assert_eq!(id1.cert_der, id2.cert_der);

        let pub_key = RsaPublicKey::from(&id1.priv_key);
        let raw = encode_android_pubkey(&pub_key).expect("encode pubkey");
        assert_eq!(raw.len(), 524);
        assert_eq!(u32::from_le_bytes(raw[0..4].try_into().unwrap()), 64);
        assert_eq!(u32::from_le_bytes(raw[520..524].try_into().unwrap()), 65537);
        let n0inv = u32::from_le_bytes(raw[4..8].try_into().unwrap());
        let n0 = u32::from_le_bytes(raw[8..12].try_into().unwrap());
        assert_eq!(n0.wrapping_mul(n0inv), u32::MAX);

        let token = [0x42u8; ADB_TOKEN_SIZE];
        let sig = sign_adb_token(&id1.priv_key, &token).expect("sign token");
        pub_key
            .verify(Pkcs1v15Sign::new::<Sha1>(), &token, &sig)
            .expect("verify raw sha1 digestinfo sig");

        let _ = build_rustls_client_config(&id1).expect("build tls config");
        let c1 = ensure_cached_crypto(&dir).expect("cache first");
        let c2 = ensure_cached_crypto(&dir).expect("cache hit");
        assert!(Arc::ptr_eq(&c1, &c2));
        let _ = fs::remove_dir_all(&dir);
    }
}
