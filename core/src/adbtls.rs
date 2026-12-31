//! Беспроводная отладка Android 11+: сопряжение по шестизначному коду и
//! TLS-подключение к adbd. Порт протокола AOSP (packages/modules/adb:
//! pairing_auth, pairing_connection) и SPAKE2 из BoringSSL (spake25519) —
//! совместимость нужна байт в байт.

use curve25519_dalek::constants::ED25519_BASEPOINT_POINT;
use curve25519_dalek::edwards::{CompressedEdwardsY, EdwardsPoint};
use curve25519_dalek::scalar::Scalar;
use curve25519_dalek::traits::Identity;
use ring::{aead, digest, hkdf};
use rsa::pkcs8::EncodePrivateKey;
use rsa::RsaPrivateKey;
use rustls::client::danger::{HandshakeSignatureValid, ServerCertVerified, ServerCertVerifier};
use rustls::crypto::CryptoProvider;
use rustls::pki_types::{CertificateDer, PrivateKeyDer, PrivatePkcs8KeyDer, ServerName, UnixTime};
use rustls::{ClientConfig, DigitallySignedStruct, SignatureScheme};
use std::io::{Read, Write};
use std::net::{SocketAddr, TcpStream};
use std::sync::Arc;
use std::time::Duration;

/// Точки M и N протокола SPAKE2 (BoringSSL, spake25519).
const POINT_M: [u8; 32] = hex32("5ada7e4bf6ddd9adb6626d32131c6b5c51a1e347a3478f53cfcf441b88eed12e");
const POINT_N: [u8; 32] = hex32("10e3df0ae37d8e7a99b5fe74b44672103dbddcbd06af680d71329a11693bc778");
/// Порядок подгруппы Ed25519 (l), little-endian.
const ORDER: [u8; 32] = hex32("edd3f55c1a631258d69cf7a2def9de140000000000000000000000000000001000");

pub const CLIENT_NAME: &[u8] = b"adb pair client\0";
pub const SERVER_NAME: &[u8] = b"adb pair server\0";
const EXPORTER_LABEL: &[u8] = b"adb-label\0";
const HKDF_INFO: &[u8] = b"adb pairing_auth aes-128-gcm key";
const PEER_INFO_SIZE: usize = 8192;
const SPAKE2_MSG: u8 = 0;
const PEER_INFO: u8 = 1;

const fn hex32(s: &str) -> [u8; 32] {
    let b = s.as_bytes();
    let mut out = [0u8; 32];
    let mut i = 0;
    while i < 32 {
        out[i] = (nibble(b[2 * i]) << 4) | nibble(b[2 * i + 1]);
        i += 1;
    }
    out
}

const fn nibble(c: u8) -> u8 {
    match c {
        b'0'..=b'9' => c - b'0',
        b'a'..=b'f' => c - b'a' + 10,
        _ => panic!("не hex"),
    }
}

/// a += b для 256-битных чисел little-endian.
fn add256(a: &mut [u8; 32], b: &[u8; 32]) {
    let mut carry = 0u16;
    for i in 0..32 {
        let v = a[i] as u16 + b[i] as u16 + carry;
        a[i] = v as u8;
        carry = v >> 8;
    }
}

/// n *= 8 (BoringSSL left_shift_3).
fn shl3(n: &mut [u8; 32]) {
    let mut carry = 0u8;
    for b in n.iter_mut() {
        let next = *b >> 5;
        *b = (*b << 3) | carry;
        carry = next;
    }
}

/// Умножение точки на целое число (не по модулю l!): точки M и N, как и
/// принятые от собеседника, могут содержать компоненту малого порядка.
fn mul_int(p: &EdwardsPoint, k: &[u8; 32]) -> EdwardsPoint {
    let mut acc = EdwardsPoint::identity();
    for i in (0..256).rev() {
        acc = acc + acc;
        if (k[i / 8] >> (i % 8)) & 1 == 1 {
            acc += p;
        }
    }
    acc
}

fn point(bytes: &[u8; 32]) -> EdwardsPoint {
    CompressedEdwardsY(*bytes).decompress().expect("константа SPAKE2 — точка кривой")
}

fn sha512(parts: &[&[u8]]) -> [u8; 64] {
    let mut ctx = digest::Context::new(&digest::SHA512);
    for p in parts {
        ctx.update(p);
    }
    let mut out = [0u8; 64];
    out.copy_from_slice(ctx.finish().as_ref());
    out
}

#[derive(Clone, Copy, PartialEq)]
pub enum Role {
    Alice,
    Bob,
}

pub struct Spake2 {
    role: Role,
    my_name: Vec<u8>,
    their_name: Vec<u8>,
    private_key: [u8; 32],
    password_scalar: [u8; 32],
    password_hash: [u8; 64],
    pub msg: [u8; 32],
}

impl Spake2 {
    pub fn new(role: Role, my_name: &[u8], their_name: &[u8], password: &[u8], random: &[u8; 64]) -> Spake2 {
        // Закрытый ключ кратен кофактору (8) — так обнуляется малая компонента точки собеседника
        let mut private_key = Scalar::from_bytes_mod_order_wide(random).to_bytes();
        shl3(&mut private_key);
        let p = mul_int(&ED25519_BASEPOINT_POINT, &private_key);

        let password_hash = sha512(&[password]);
        let mut pw = Scalar::from_bytes_mod_order_wide(&password_hash).to_bytes();
        // «Исправление» BoringSSL: прибавляем l, 2l, 4l, чтобы число стало кратно 8
        let mut order = ORDER;
        for bit in [1u8, 2, 4] {
            if pw[0] & bit == bit {
                add256(&mut pw, &order);
            }
            let o = order;
            add256(&mut order, &o);
        }
        let mask = mul_int(&point(if role == Role::Alice { &POINT_M } else { &POINT_N }), &pw);
        let msg = (p + mask).compress().to_bytes();
        Spake2 {
            role,
            my_name: my_name.to_vec(),
            their_name: their_name.to_vec(),
            private_key,
            password_scalar: pw,
            password_hash,
            msg,
        }
    }

    /// Общий ключ (64 байта) из сообщения собеседника.
    pub fn finish(&self, their_msg: &[u8]) -> Result<[u8; 64], String> {
        let their: [u8; 32] = their_msg.try_into().map_err(|_| "сообщение SPAKE2 не 32 байта")?;
        let q = CompressedEdwardsY(their).decompress().ok_or("точка собеседника не на кривой")?;
        let peers_mask = mul_int(&point(if self.role == Role::Alice { &POINT_N } else { &POINT_M }), &self.password_scalar);
        let dh = mul_int(&(q - peers_mask), &self.private_key).compress().to_bytes();
        let len = |d: &[u8]| (d.len() as u64).to_le_bytes();
        let (first_name, second_name, first_msg, second_msg): (&[u8], &[u8], &[u8], &[u8]) = match self.role {
            Role::Alice => (&self.my_name, &self.their_name, &self.msg, &their),
            Role::Bob => (&self.their_name, &self.my_name, &their, &self.msg),
        };
        Ok(sha512(&[
            &len(first_name), first_name,
            &len(second_name), second_name,
            &len(first_msg), first_msg,
            &len(second_msg), second_msg,
            &len(&dh), &dh,
            &len(&self.password_hash), &self.password_hash,
        ]))
    }
}

/// AES-128-GCM со счётчиками-нонсами, ключ — HKDF-SHA256 от ключа SPAKE2.
pub struct Cipher {
    key: aead::LessSafeKey,
    enc_seq: u64,
    dec_seq: u64,
}

impl Cipher {
    pub fn new(spake_key: &[u8; 64]) -> Cipher {
        struct Len16;
        impl hkdf::KeyType for Len16 {
            fn len(&self) -> usize {
                16
            }
        }
        let prk = hkdf::Salt::new(hkdf::HKDF_SHA256, &[]).extract(spake_key);
        let mut key = [0u8; 16];
        prk.expand(&[HKDF_INFO], Len16).and_then(|okm| okm.fill(&mut key)).expect("HKDF: 16 байт");
        let key = aead::LessSafeKey::new(aead::UnboundKey::new(&aead::AES_128_GCM, &key).expect("ключ AES-128"));
        Cipher { key, enc_seq: 0, dec_seq: 0 }
    }

    fn nonce(seq: u64) -> aead::Nonce {
        let mut n = [0u8; 12];
        n[..8].copy_from_slice(&seq.to_le_bytes());
        aead::Nonce::assume_unique_for_key(n)
    }

    pub fn encrypt(&mut self, data: &[u8]) -> Vec<u8> {
        let mut buf = data.to_vec();
        self.key
            .seal_in_place_append_tag(Self::nonce(self.enc_seq), aead::Aad::empty(), &mut buf)
            .expect("AES-GCM");
        self.enc_seq += 1;
        buf
    }

    pub fn decrypt(&mut self, data: &[u8]) -> Option<Vec<u8>> {
        let mut buf = data.to_vec();
        let plain = self.key.open_in_place(Self::nonce(self.dec_seq), aead::Aad::empty(), &mut buf).ok()?.to_vec();
        self.dec_seq += 1;
        Some(plain)
    }
}

pub fn write_packet<W: Write>(w: &mut W, kind: u8, payload: &[u8]) -> std::io::Result<()> {
    let mut out = vec![1u8, kind];
    out.extend_from_slice(&(payload.len() as u32).to_be_bytes());
    out.extend_from_slice(payload);
    w.write_all(&out)?;
    w.flush()
}

pub fn read_packet<R: Read>(r: &mut R, kind: u8) -> Result<Vec<u8>, String> {
    let mut h = [0u8; 6];
    r.read_exact(&mut h).map_err(|_| "ТВ разорвал соединение".to_string())?;
    let len = u32::from_be_bytes([h[2], h[3], h[4], h[5]]) as usize;
    if h[0] != 1 || h[1] != kind || len == 0 || len > PEER_INFO_SIZE * 2 {
        return Err("непонятный ответ ТВ при сопряжении".into());
    }
    let mut data = vec![0u8; len];
    r.read_exact(&mut data).map_err(|e| e.to_string())?;
    Ok(data)
}

/// PeerInfo: тип (0 — открытый ключ RSA, 1 — GUID устройства) и строка с нулём.
pub fn peer_info(kind: u8, text: &str) -> Vec<u8> {
    let mut info = vec![0u8; PEER_INFO_SIZE];
    info[0] = kind;
    let n = text.len().min(PEER_INFO_SIZE - 2);
    info[1..1 + n].copy_from_slice(&text.as_bytes()[..n]);
    info
}

/// Сопряжение: ТВ запоминает наш ключ, дальше подключаемся по TLS без запросов.
/// Возвращает идентификатор устройства, который сообщил ТВ.
pub fn pair(port: u16, code: &str, key: &RsaPrivateKey, cfg: Arc<ClientConfig>) -> Result<String, String> {
    if code.len() != 6 || !code.bytes().all(|b| b.is_ascii_digit()) {
        return Err("Код сопряжения — 6 цифр".into());
    }
    let addr = SocketAddr::from(([127, 0, 0, 1], port));
    let mut tcp = TcpStream::connect_timeout(&addr, Duration::from_secs(2))
        .map_err(|_| "Окно «Подключение по коду» на ТВ закрыто или порт неверный".to_string())?;
    tcp.set_read_timeout(Some(Duration::from_secs(15))).map_err(|e| e.to_string())?;
    let name = ServerName::IpAddress(std::net::Ipv4Addr::LOCALHOST.into());
    let mut conn = rustls::ClientConnection::new(cfg, name).map_err(|e| e.to_string())?;
    while conn.is_handshaking() {
        conn.complete_io(&mut tcp).map_err(|e| format!("TLS: {e}"))?;
    }
    // Пароль = код + материал TLS-сессии: перехватить сопряжение нельзя
    let mut exported = [0u8; 64];
    conn.export_keying_material(&mut exported, EXPORTER_LABEL, None).map_err(|e| e.to_string())?;
    let mut password = code.as_bytes().to_vec();
    password.extend_from_slice(&exported);
    let mut tls = rustls::StreamOwned::new(conn, tcp);

    let mut random = [0u8; 64];
    getrandom(&mut random)?;
    let spake = Spake2::new(Role::Alice, CLIENT_NAME, SERVER_NAME, &password, &random);
    write_packet(&mut tls, SPAKE2_MSG, &spake.msg).map_err(|e| e.to_string())?;
    let theirs = read_packet(&mut tls, SPAKE2_MSG)?;
    let mut cipher = Cipher::new(&spake.finish(&theirs)?);

    let ours = peer_info(0, &crate::adb::android_public_key(key, "lockflow@tv"));
    write_packet(&mut tls, PEER_INFO, &cipher.encrypt(&ours)).map_err(|e| e.to_string())?;
    // Неверный код: ТВ не расшифрует наш пакет и закроет соединение
    let reply = read_packet(&mut tls, PEER_INFO).map_err(|_| "Код не подошёл — проверьте цифры на экране ТВ".to_string())?;
    let info = cipher.decrypt(&reply).ok_or("Код не подошёл — проверьте цифры на экране ТВ")?;
    let guid = info.get(1..).unwrap_or_default();
    let end = guid.iter().position(|b| *b == 0).unwrap_or(guid.len());
    Ok(String::from_utf8_lossy(&guid[..end]).into_owned())
}

fn getrandom(buf: &mut [u8]) -> Result<(), String> {
    use rand_core::RngCore;
    rand_core::OsRng.try_fill_bytes(buf).map_err(|e| e.to_string())
}

/// TLS 1.3 с нашим сертификатом (по нему adbd узнаёт сопряжённый ключ).
/// Сертификат ТВ не проверяем — так же делает adb: доверие держится на ключе.
#[allow(deprecated)]
pub fn client_config(key: &RsaPrivateKey) -> Result<Arc<ClientConfig>, String> {
    let der = key.to_pkcs8_der().map_err(|e| e.to_string())?;
    let pkcs8 = PrivatePkcs8KeyDer::from(der.as_bytes().to_vec());
    let kp = rcgen::KeyPair::from_pkcs8_der_and_sign_algo(&pkcs8, &rcgen::PKCS_RSA_SHA256).map_err(|e| e.to_string())?;
    let mut params = rcgen::CertificateParams::new(Vec::<String>::new()).map_err(|e| e.to_string())?;
    params.distinguished_name.push(rcgen::DnType::CommonName, "LockFlow-TV");
    let cert = params.self_signed(&kp).map_err(|e| e.to_string())?;
    let provider = Arc::new(rustls::crypto::ring::default_provider());
    let cfg = ClientConfig::builder_with_provider(provider.clone())
        .with_protocol_versions(&[&rustls::version::TLS13])
        .map_err(|e| e.to_string())?
        .dangerous()
        .with_custom_certificate_verifier(Arc::new(AnyServer(provider)))
        .with_client_auth_cert(vec![cert.der().clone()], PrivateKeyDer::Pkcs8(pkcs8))
        .map_err(|e| e.to_string())?;
    Ok(Arc::new(cfg))
}

#[derive(Debug)]
struct AnyServer(Arc<CryptoProvider>);

impl ServerCertVerifier for AnyServer {
    fn verify_server_cert(
        &self,
        _end_entity: &CertificateDer<'_>,
        _intermediates: &[CertificateDer<'_>],
        _server_name: &ServerName<'_>,
        _ocsp: &[u8],
        _now: UnixTime,
    ) -> Result<ServerCertVerified, rustls::Error> {
        Ok(ServerCertVerified::assertion())
    }

    fn verify_tls12_signature(
        &self,
        message: &[u8],
        cert: &CertificateDer<'_>,
        dss: &DigitallySignedStruct,
    ) -> Result<HandshakeSignatureValid, rustls::Error> {
        rustls::crypto::verify_tls12_signature(message, cert, dss, &self.0.signature_verification_algorithms)
    }

    fn verify_tls13_signature(
        &self,
        message: &[u8],
        cert: &CertificateDer<'_>,
        dss: &DigitallySignedStruct,
    ) -> Result<HandshakeSignatureValid, rustls::Error> {
        rustls::crypto::verify_tls13_signature(message, cert, dss, &self.0.signature_verification_algorithms)
    }

    fn supported_verify_schemes(&self) -> Vec<SignatureScheme> {
        self.0.signature_verification_algorithms.supported_schemes()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn constants_are_curve_points() {
        point(&POINT_M);
        point(&POINT_N);
        // l·B = 0: порядок записан верно
        assert_eq!(mul_int(&ED25519_BASEPOINT_POINT, &ORDER), EdwardsPoint::identity());
    }

    #[test]
    fn both_sides_agree_only_with_same_password() {
        let a = Spake2::new(Role::Alice, CLIENT_NAME, SERVER_NAME, b"123456", &[7u8; 64]);
        let b = Spake2::new(Role::Bob, SERVER_NAME, CLIENT_NAME, b"123456", &[9u8; 64]);
        assert_eq!(a.finish(&b.msg).unwrap(), b.finish(&a.msg).unwrap());
        let wrong = Spake2::new(Role::Bob, SERVER_NAME, CLIENT_NAME, b"654321", &[9u8; 64]);
        assert_ne!(a.finish(&wrong.msg).unwrap(), wrong.finish(&a.msg).unwrap());
    }

    #[test]
    fn cipher_roundtrip_with_counters() {
        let k = [3u8; 64];
        let (mut a, mut b) = (Cipher::new(&k), Cipher::new(&k));
        for msg in [b"first".as_slice(), b"second"] {
            let ct = a.encrypt(msg);
            assert_eq!(ct.len(), msg.len() + 16);
            assert_eq!(b.decrypt(&ct).unwrap(), msg);
        }
    }

    /// Проверка совместимости с настоящим `adb pair` (BoringSSL): мы — сторона ТВ.
    /// cargo test pair_with_official_adb -- --ignored (нужен adb в PATH или $ADB)
    #[test]
    #[ignore]
    #[allow(deprecated)]
    fn pair_with_official_adb() {
        let adb = std::env::var("ADB").unwrap_or_else(|_| "adb".into());
        let listener = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();
        let child = std::thread::spawn(move || {
            std::process::Command::new(adb).args(["pair", &format!("127.0.0.1:{port}"), "482913"]).output().unwrap()
        });
        let (mut tcp, _) = listener.accept().unwrap();
        let kp = rcgen::KeyPair::generate().unwrap();
        let cert = rcgen::CertificateParams::new(vec!["tv".to_string()]).unwrap().self_signed(&kp).unwrap();
        let provider = Arc::new(rustls::crypto::ring::default_provider());
        let cfg = rustls::ServerConfig::builder_with_provider(provider)
            .with_protocol_versions(&[&rustls::version::TLS13])
            .unwrap()
            .with_no_client_auth()
            .with_single_cert(vec![cert.der().clone()], PrivateKeyDer::Pkcs8(kp.serialize_der().into()))
            .unwrap();
        let mut conn = rustls::ServerConnection::new(Arc::new(cfg)).unwrap();
        while conn.is_handshaking() {
            conn.complete_io(&mut tcp).unwrap();
        }
        let mut exported = [0u8; 64];
        conn.export_keying_material(&mut exported, EXPORTER_LABEL, None).unwrap();
        let mut password = b"482913".to_vec();
        password.extend_from_slice(&exported);
        let mut tls = rustls::StreamOwned::new(conn, tcp);
        let bob = Spake2::new(Role::Bob, SERVER_NAME, CLIENT_NAME, &password, &[42u8; 64]);
        write_packet(&mut tls, SPAKE2_MSG, &bob.msg).unwrap();
        let theirs = read_packet(&mut tls, SPAKE2_MSG).unwrap();
        let mut cipher = Cipher::new(&bob.finish(&theirs).unwrap());
        let info = read_packet(&mut tls, PEER_INFO).unwrap();
        let plain = cipher.decrypt(&info).expect("расшифровали PeerInfo от adb — ключи совпали");
        assert_eq!(plain[0], 0, "adb прислал открытый ключ RSA");
        write_packet(&mut tls, PEER_INFO, &cipher.encrypt(&peer_info(1, "lockflow-test"))).unwrap();
        let out = child.join().unwrap();
        let text = String::from_utf8_lossy(&out.stdout).to_string() + &String::from_utf8_lossy(&out.stderr);
        println!("adb: {text}");
        assert!(text.contains("Successfully paired"), "{text}");
    }
}
