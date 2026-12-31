//! HTTPS для веб-пульта. Браузер разрешает захват экрана только на защищённых
//! страницах, поэтому телевизор выпускает собственный корневой сертификат (его
//! можно установить на ПК, чтобы не было предупреждения) и подписывает им
//! сертификат для своего текущего IP. Расшифрованный трафик проксируется на
//! обычный HTTP-сервер — маршруты и авторизация общие.

use crate::security;
use crate::util::{self, log};
use rcgen::{
    date_time_ymd, BasicConstraints, Certificate, CertificateParams, DistinguishedName, DnType,
    ExtendedKeyUsagePurpose, IsCa, KeyPair, KeyUsagePurpose, SanType, SerialNumber,
};
use rustls::crypto::ring as provider;
use rustls::pki_types::{CertificateDer, PrivateKeyDer, PrivatePkcs8KeyDer};
use rustls::server::{ClientHello, ResolvesServerCert};
use rustls::sign::CertifiedKey;
use rustls::{ServerConfig, ServerConnection, StreamOwned};
use std::collections::HashMap;
use std::io::{self, Read, Write};
use std::net::{IpAddr, Ipv4Addr, TcpListener, TcpStream, UdpSocket};
use std::path::Path;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, LazyLock, Mutex, RwLock};
use std::time::{Duration, Instant};

struct Authority {
    cert: Certificate,
    key: KeyPair,
    pem: String,
}

impl Authority {
    /// Корневой сертификат хранится как ключ + имя; при каждом запуске он
    /// воссоздаётся с теми же параметрами, поэтому установленный на ПК
    /// экземпляр остаётся действительным.
    fn load_or_create(dir: &Path) -> Result<Authority, String> {
        let key_path = dir.join("tls-ca.key");
        let name_path = dir.join("tls-ca.name");
        let pem_path = dir.join("tls-ca.crt");
        let (key, name) = match (std::fs::read_to_string(&key_path), std::fs::read_to_string(&name_path)) {
            (Ok(k), Ok(n)) => (KeyPair::from_pem(&k).map_err(|e| e.to_string())?, n),
            _ => {
                let key = KeyPair::generate().map_err(|e| e.to_string())?;
                let name = format!("LockFlow-TV {}", util::random_hex(3));
                std::fs::write(&key_path, key.serialize_pem()).map_err(|e| e.to_string())?;
                std::fs::write(&name_path, &name).map_err(|e| e.to_string())?;
                let _ = std::fs::remove_file(&pem_path);
                (key, name)
            }
        };
        let mut params = CertificateParams::default();
        let mut dn = DistinguishedName::new();
        dn.push(DnType::CommonName, name.trim());
        dn.push(DnType::OrganizationName, "LockFlow-TV");
        params.distinguished_name = dn;
        params.is_ca = IsCa::Ca(BasicConstraints::Constrained(0));
        params.key_usages = vec![KeyUsagePurpose::KeyCertSign, KeyUsagePurpose::CrlSign, KeyUsagePurpose::DigitalSignature];
        params.not_before = date_time_ymd(2024, 1, 1);
        params.not_after = date_time_ymd(2049, 12, 31);
        params.serial_number = Some(SerialNumber::from(vec![1]));
        let cert = params.self_signed(&key).map_err(|e| e.to_string())?;
        // Отдаём на скачивание всегда один и тот же файл
        let pem = match std::fs::read_to_string(&pem_path) {
            Ok(p) => p,
            Err(_) => {
                let p = cert.pem();
                let _ = std::fs::write(&pem_path, &p);
                p
            }
        };
        Ok(Authority { cert, key, pem })
    }

    fn issue(&self, ip: Option<Ipv4Addr>) -> Result<Arc<CertifiedKey>, String> {
        let mut params = CertificateParams::new(vec!["localhost".to_string()]).map_err(|e| e.to_string())?;
        params.subject_alt_names.push(SanType::IpAddress(IpAddr::V4(Ipv4Addr::LOCALHOST)));
        if let Some(ip) = ip {
            params.subject_alt_names.push(SanType::IpAddress(IpAddr::V4(ip)));
        }
        let mut dn = DistinguishedName::new();
        dn.push(DnType::CommonName, ip.map_or("localhost".to_string(), |ip| ip.to_string()));
        params.distinguished_name = dn;
        params.extended_key_usages = vec![ExtendedKeyUsagePurpose::ServerAuth];
        params.key_usages = vec![KeyUsagePurpose::DigitalSignature];
        params.use_authority_key_identifier_extension = true;
        params.not_before = date_time_ymd(2024, 1, 1);
        params.not_after = date_time_ymd(2049, 12, 31);
        params.serial_number = Some(SerialNumber::from(util::random_hex(8).into_bytes()));
        let key = KeyPair::generate().map_err(|e| e.to_string())?;
        let cert = params.signed_by(&key, &self.cert, &self.key).map_err(|e| e.to_string())?;
        let key_der = PrivateKeyDer::Pkcs8(PrivatePkcs8KeyDer::from(key.serialize_der()));
        let signing = provider::sign::any_supported_type(&key_der).map_err(|e| e.to_string())?;
        let chain = vec![cert.der().clone(), CertificateDer::from(self.cert.der().to_vec())];
        Ok(Arc::new(CertifiedKey::new(chain, signing)))
    }
}

/// Выдаёт сертификат для текущего IP и перевыпускает его, если IP сменился (DHCP).
struct Resolver {
    authority: Authority,
    state: RwLock<(Option<Ipv4Addr>, Arc<CertifiedKey>)>,
    checked: Mutex<Instant>,
}

impl std::fmt::Debug for Resolver {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str("Resolver")
    }
}

impl ResolvesServerCert for Resolver {
    fn resolve(&self, _hello: ClientHello<'_>) -> Option<Arc<CertifiedKey>> {
        let stale = {
            let mut checked = self.checked.lock().unwrap_or_else(|e| e.into_inner());
            let stale = checked.elapsed() > Duration::from_secs(20);
            if stale {
                *checked = Instant::now();
            }
            stale
        };
        if stale {
            let ip = local_ip();
            let current_ip = self.state.read().unwrap_or_else(|e| e.into_inner()).0;
            if ip != current_ip {
                match self.authority.issue(ip) {
                    Ok(cert) => *self.state.write().unwrap_or_else(|e| e.into_inner()) = (ip, cert),
                    Err(e) => log(&format!("не удалось перевыпустить сертификат: {e}")),
                }
            }
        }
        Some(self.state.read().unwrap_or_else(|e| e.into_inner()).1.clone())
    }
}

/// Локальный IPv4: «подключаем» UDP-сокет к внешнему адресу — пакеты не уходят,
/// но система выбирает интерфейс и адрес, через который пошёл бы трафик.
/// Если выхода в интернет нет, пробуем адреса из типичных домашних подсетей.
pub fn local_ip() -> Option<Ipv4Addr> {
    ["8.8.8.8:80", "192.168.0.1:80", "10.0.0.1:80", "172.16.0.1:80"]
        .iter()
        .find_map(|target| {
            let sock = UdpSocket::bind("0.0.0.0:0").ok()?;
            sock.connect(target).ok()?;
            match sock.local_addr().ok()?.ip() {
                IpAddr::V4(ip) if !ip.is_unspecified() && !ip.is_loopback() => Some(ip),
                _ => None,
            }
        })
}

/// Для HTTP-сервера все HTTPS-клиенты приходят с 127.0.0.1. Чтобы знать
/// настоящий адрес (журнал, проверка сети), запоминаем, с какого локального
/// порта прокси подключился к серверу и для какого клиента.
static CLIENTS: LazyLock<Mutex<HashMap<u16, IpAddr>>> = LazyLock::new(|| Mutex::new(HashMap::new()));

pub fn client_for_port(port: u16) -> Option<IpAddr> {
    CLIENTS.lock().unwrap_or_else(|e| e.into_inner()).get(&port).copied()
}

pub struct Tls {
    pub port: u16,
    pub ca_pem: String,
}

pub fn start(files_dir: &Path, http_port: u16) -> Result<Tls, String> {
    let authority = Authority::load_or_create(files_dir)?;
    let ca_pem = authority.pem.clone();
    let ip = local_ip();
    let first = authority.issue(ip)?;
    let resolver = Resolver {
        authority,
        state: RwLock::new((ip, first)),
        checked: Mutex::new(Instant::now()),
    };
    // ring помечен устаревшим из-за отсутствия постквантовых алгоритмов, но
    // альтернатива (aws-lc-rs) не собирается под ARMv7 Android 4.4
    #[allow(deprecated)]
    let crypto = provider::default_provider();
    let config = ServerConfig::builder_with_provider(Arc::new(crypto))
        .with_safe_default_protocol_versions()
        .map_err(|e| e.to_string())?
        .with_no_client_auth()
        .with_cert_resolver(Arc::new(resolver));
    let config = Arc::new(config);

    let mut last_err = String::from("нет свободного порта");
    for port in 8443..8460 {
        let listener = match TcpListener::bind(("0.0.0.0", port)) {
            Ok(l) => l,
            Err(e) => {
                last_err = e.to_string();
                continue;
            }
        };
        let config = Arc::clone(&config);
        std::thread::Builder::new()
            .name("tv-https".into())
            .spawn(move || {
                for tcp in listener.incoming().flatten() {
                    let config = Arc::clone(&config);
                    let _ = std::thread::Builder::new()
                        .name("tv-tls".into())
                        .spawn(move || proxy(tcp, config, http_port));
                }
            })
            .map_err(|e| e.to_string())?;
        log(&format!("HTTPS слушает порт {port}"));
        return Ok(Tls { port, ca_pem });
    }
    Err(last_err)
}

/// Двунаправленная перекачка между TLS-клиентом и локальным HTTP-сервером.
/// TLS-поток нельзя читать и писать из разных потоков одновременно, поэтому
/// он под мьютексом, а чтение идёт с коротким таймаутом, чтобы не блокировать запись.
/// Мьютекс в std не честный: читающий поток успевал бы перезахватить его
/// после каждого таймаута, поэтому запись поднимает флаг и получает приоритет.
fn proxy(tcp: TcpStream, config: Arc<ServerConfig>, http_port: u16) {
    let Ok(peer) = tcp.peer_addr() else { return };
    if !security::is_local(peer.ip()) {
        return; // извне домашней сети даже не начинаем TLS
    }
    let _ = tcp.set_nodelay(true);
    if tcp.set_read_timeout(Some(Duration::from_millis(8))).is_err() {
        return;
    }
    let Ok(conn) = ServerConnection::new(config) else { return };
    let Ok(mut backend) = TcpStream::connect(("127.0.0.1", http_port)) else { return };
    let _ = backend.set_nodelay(true);
    let Ok(mut backend_reader) = backend.try_clone() else { return };
    let local_port = backend.local_addr().map(|a| a.port()).unwrap_or(0);
    CLIENTS.lock().unwrap_or_else(|e| e.into_inner()).insert(local_port, peer.ip());

    let tls = Arc::new(Mutex::new(StreamOwned::new(conn, tcp)));
    let done = Arc::new(AtomicBool::new(false));
    let want_write = Arc::new(AtomicBool::new(false));

    let tls_writer = Arc::clone(&tls);
    let done_writer = Arc::clone(&done);
    let want_write_w = Arc::clone(&want_write);
    let downstream = std::thread::spawn(move || {
        let mut buf = vec![0u8; 64 * 1024];
        loop {
            match backend_reader.read(&mut buf) {
                Ok(0) | Err(_) => break,
                Ok(n) => {
                    want_write_w.store(true, Ordering::SeqCst);
                    let mut s = tls_writer.lock().unwrap_or_else(|e| e.into_inner());
                    want_write_w.store(false, Ordering::SeqCst);
                    if write_all_retry(&mut *s, &buf[..n]).is_err() {
                        break;
                    }
                }
            }
        }
        done_writer.store(true, Ordering::SeqCst);
        let mut s = tls_writer.lock().unwrap_or_else(|e| e.into_inner());
        s.conn.send_close_notify();
        let _ = s.flush();
    });

    let mut buf = vec![0u8; 64 * 1024];
    while !done.load(Ordering::SeqCst) {
        while want_write.load(Ordering::SeqCst) {
            std::thread::yield_now();
        }
        let read = {
            let mut s = tls.lock().unwrap_or_else(|e| e.into_inner());
            s.read(&mut buf)
        };
        match read {
            Ok(0) => break,
            Ok(n) => {
                if backend.write_all(&buf[..n]).is_err() {
                    break;
                }
            }
            Err(e) if matches!(e.kind(), io::ErrorKind::WouldBlock | io::ErrorKind::TimedOut | io::ErrorKind::Interrupted) => {}
            Err(_) => break,
        }
    }
    let _ = backend.shutdown(std::net::Shutdown::Both);
    let _ = downstream.join();
    CLIENTS.lock().unwrap_or_else(|e| e.into_inner()).remove(&local_port);
}

/// write_all, переживающий таймауты сокета (они настроены ради чтения).
fn write_all_retry<W: Write>(w: &mut W, mut data: &[u8]) -> io::Result<()> {
    let started = Instant::now();
    while !data.is_empty() {
        match w.write(data) {
            Ok(0) => return Err(io::ErrorKind::WriteZero.into()),
            Ok(n) => data = &data[n..],
            Err(e) if matches!(e.kind(), io::ErrorKind::WouldBlock | io::ErrorKind::TimedOut | io::ErrorKind::Interrupted) => {
                if started.elapsed() > Duration::from_secs(10) {
                    return Err(e);
                }
            }
            Err(e) => return Err(e),
        }
    }
    loop {
        match w.flush() {
            Ok(()) => return Ok(()),
            Err(e) if matches!(e.kind(), io::ErrorKind::WouldBlock | io::ErrorKind::TimedOut | io::ErrorKind::Interrupted) => {
                if started.elapsed() > Duration::from_secs(10) {
                    return Err(e);
                }
            }
            Err(e) => return Err(e),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn authority_is_stable_across_restarts() {
        let dir = std::env::temp_dir().join(format!("lockflow-tls-{}", util::random_hex(4)));
        std::fs::create_dir_all(&dir).unwrap();
        let a = Authority::load_or_create(&dir).unwrap();
        let b = Authority::load_or_create(&dir).unwrap();
        assert_eq!(a.pem, b.pem);
        assert_eq!(a.key.public_key_der(), b.key.public_key_der());
        assert!(a.issue(Some(Ipv4Addr::new(192, 168, 1, 5))).is_ok());
        let _ = std::fs::remove_dir_all(dir);
    }
}
