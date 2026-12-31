//! Клиент ADB к самому телевизору (127.0.0.1:5555).
//!
//! На многих прошивках MStar служба отладки слушает сетевой порт. Подключившись
//! к ней изнутри, LockFlow-TV получает права командной строки (пользователь
//! shell) без root: тихая установка APK, системные настройки, снимки экрана
//! любых приложений. При первом подключении ТВ показывает системный запрос
//! «Разрешить отладку?», его подтверждают пультом.
//!
//! Протокол: заголовок 24 байта (команда, arg0, arg1, длина, контрольная
//! сумма, magic), авторизация RSA-2048 по токену (PKCS#1 v1.5 + SHA-1).

use num_bigint_dig::BigUint;
use rsa::pkcs8::{DecodePrivateKey, EncodePrivateKey};
use rsa::traits::PublicKeyParts;
use rsa::{Pkcs1v15Sign, RsaPrivateKey};
use std::io::{self, Read, Write};
use std::net::{SocketAddr, TcpStream};
use std::path::Path;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Condvar, Mutex};
use std::time::{Duration, Instant};

const CNXN: u32 = 0x4e58_4e43;
const AUTH: u32 = 0x4854_5541;
const OPEN: u32 = 0x4e45_504f;
const OKAY: u32 = 0x5941_4b4f;
const CLSE: u32 = 0x4553_4c43;
const WRTE: u32 = 0x4554_5257;
const STLS: u32 = 0x534c_5453;
const VERSION: u32 = 0x0100_0000;
const VERSION_SKIP_CHECKSUM: u32 = 0x0100_0001;
const STLS_VERSION: u32 = 0x0100_0000;
const MAX_DATA: u32 = 4096;
const AUTH_TOKEN: u32 = 1;
const AUTH_SIGNATURE: u32 = 2;
const AUTH_RSAPUBLICKEY: u32 = 3;
pub const PORT: u16 = 5555;

#[derive(Debug, PartialEq)]
pub enum AdbError {
    /// Порт закрыт — сетевая отладка на этой прошивке выключена.
    Closed,
    /// Пользователь не подтвердил запрос на ТВ (или нажал «Отмена»).
    NotAllowed,
    /// Порт открыт, но служба отладки молчит (os error 11) — зависла.
    Stuck,
    Io(String),
}

impl std::fmt::Display for AdbError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            AdbError::Closed => f.write_str("Сетевая отладка (ADB) на телевизоре выключена"),
            AdbError::NotAllowed => f.write_str("Запрос на телевизоре не подтверждён"),
            AdbError::Stuck => f.write_str(
                "Служба отладки телевизора зависла. Выключите телевизор из розетки на 30 секунд, включите и попробуйте снова",
            ),
            AdbError::Io(e) => write!(f, "Ошибка связи с ADB: {e}"),
        }
    }
}

impl From<io::Error> for AdbError {
    fn from(e: io::Error) -> Self {
        match e.kind() {
            io::ErrorKind::WouldBlock | io::ErrorKind::TimedOut => AdbError::Stuck,
            _ => AdbError::Io(e.to_string()),
        }
    }
}

struct Message {
    command: u32,
    arg0: u32,
    arg1: u32,
    data: Vec<u8>,
}

fn encode(command: u32, arg0: u32, arg1: u32, data: &[u8]) -> Vec<u8> {
    let checksum: u32 = data.iter().map(|b| *b as u32).sum();
    let mut out = Vec::with_capacity(24 + data.len());
    for v in [command, arg0, arg1, data.len() as u32, checksum, command ^ 0xffff_ffff] {
        out.extend_from_slice(&v.to_le_bytes());
    }
    out.extend_from_slice(data);
    out
}

fn read_message<R: Read>(s: &mut R) -> io::Result<Message> {
    let mut h = [0u8; 24];
    s.read_exact(&mut h)?;
    let (command, arg0, arg1, len) = parse_header(&h)?;
    let mut data = vec![0u8; len];
    s.read_exact(&mut data)?;
    Ok(Message { command, arg0, arg1, data })
}

fn parse_header(h: &[u8]) -> io::Result<(u32, u32, u32, usize)> {
    let word = |i: usize| u32::from_le_bytes([h[i], h[i + 1], h[i + 2], h[i + 3]]);
    let (command, arg0, arg1, len, magic) = (word(0), word(4), word(8), word(12), word(20));
    if magic != command ^ 0xffff_ffff || len > 1024 * 1024 {
        return Err(io::Error::new(io::ErrorKind::InvalidData, "повреждённое сообщение ADB"));
    }
    Ok((command, arg0, arg1, len as usize))
}

/// Достать из буфера одно целое сообщение (поток читается кусками с тайм-аутом).
fn take_message(buf: &mut Vec<u8>) -> io::Result<Option<Message>> {
    if buf.len() < 24 {
        return Ok(None);
    }
    let (command, arg0, arg1, len) = parse_header(&buf[..24])?;
    if buf.len() < 24 + len {
        return Ok(None);
    }
    let data = buf[24..24 + len].to_vec();
    buf.drain(..24 + len);
    Ok(Some(Message { command, arg0, arg1, data }))
}

/// Канал до adbd: обычный TCP (порт 5555) или TLS — беспроводная отладка Android 11+.
pub enum Transport {
    Plain(TcpStream),
    Tls(Box<rustls::StreamOwned<rustls::ClientConnection, TcpStream>>),
}

impl Transport {
    fn socket(&self) -> &TcpStream {
        match self {
            Transport::Plain(s) => s,
            Transport::Tls(t) => &t.sock,
        }
    }

    fn set_read_timeout(&self, d: Option<Duration>) -> io::Result<()> {
        self.socket().set_read_timeout(d)
    }
}

impl Read for Transport {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        match self {
            Transport::Plain(s) => s.read(buf),
            Transport::Tls(t) => t.read(buf),
        }
    }
}

impl Write for Transport {
    fn write(&mut self, buf: &[u8]) -> io::Result<usize> {
        match self {
            Transport::Plain(s) => s.write(buf),
            Transport::Tls(t) => t.write(buf),
        }
    }

    fn flush(&mut self) -> io::Result<()> {
        match self {
            Transport::Plain(s) => s.flush(),
            Transport::Tls(t) => t.flush(),
        }
    }
}

/// Куда подключаться: классический порт 5555 или TLS-порт беспроводной отладки.
#[derive(Clone, Copy, Debug, PartialEq)]
pub enum Endpoint {
    Tcp(u16),
    Tls(u16),
}

/// Открытый ключ в формате adbd: структура RSAPublicKey (Montgomery-параметры), base64.
pub fn android_public_key(key: &RsaPrivateKey, name: &str) -> String {
    let n = key.n();
    let words = 64usize;
    let mut n_bytes = n.to_bytes_le();
    n_bytes.resize(words * 4, 0);
    let n0 = u32::from_le_bytes([n_bytes[0], n_bytes[1], n_bytes[2], n_bytes[3]]);
    // Обратный к n0 по модулю 2^32 (метод Ньютона), со знаком минус
    let mut inv: u32 = n0;
    for _ in 0..5 {
        inv = inv.wrapping_mul(2u32.wrapping_sub(n0.wrapping_mul(inv)));
    }
    let n0inv = inv.wrapping_neg();
    let rr: BigUint = (BigUint::from(1u32) << (words * 32 * 2)) % n;
    let mut rr_bytes = rr.to_bytes_le();
    rr_bytes.resize(words * 4, 0);
    let e = key.e().to_bytes_le();
    let mut e_word = [0u8; 4];
    for (i, b) in e.iter().take(4).enumerate() {
        e_word[i] = *b;
    }

    let mut raw = Vec::with_capacity(4 + 4 + words * 8 + 4);
    raw.extend_from_slice(&(words as u32).to_le_bytes());
    raw.extend_from_slice(&n0inv.to_le_bytes());
    raw.extend_from_slice(&n_bytes);
    raw.extend_from_slice(&rr_bytes);
    raw.extend_from_slice(&e_word);
    format!("{} {name}", crate::ws::base64(&raw))
}

/// Ключ хранится в настройках приложения; генерация RSA-2048 на ТВ занимает секунды.
pub fn load_or_create_key(path: &Path) -> Result<RsaPrivateKey, String> {
    if let Ok(der) = std::fs::read(path) {
        if let Ok(k) = RsaPrivateKey::from_pkcs8_der(&der) {
            return Ok(k);
        }
    }
    let key = RsaPrivateKey::new(&mut rand_core::OsRng, 2048).map_err(|e| e.to_string())?;
    let der = key.to_pkcs8_der().map_err(|e| e.to_string())?;
    std::fs::write(path, der.as_bytes()).map_err(|e| e.to_string())?;
    Ok(key)
}

pub fn port_open() -> bool {
    port_open_at(PORT)
}

pub fn port_open_at(port: u16) -> bool {
    let addr = SocketAddr::from(([127, 0, 0, 1], port));
    TcpStream::connect_timeout(&addr, Duration::from_millis(400)).is_ok()
}

pub struct Connection {
    stream: Transport,
    max_data: usize,
    next_id: u32,
}

impl Connection {
    /// Подключение к порту 5555 с авторизацией. `on_prompt` вызывается, когда ТВ
    /// показал запрос «Разрешить отладку?» и ждёт нажатия на пульте.
    /// Без `allow_prompt` неизвестный ключ не отправляется — запрос на ТВ не появится.
    pub fn open(key: &RsaPrivateKey, allow_prompt: bool, auth_wait: Duration, on_prompt: &dyn Fn()) -> Result<Connection, AdbError> {
        Self::open_at(Endpoint::Tcp(PORT), key, None, allow_prompt, auth_wait, on_prompt)
    }

    /// Подключение к любому порту. Для TLS (Android 11+) ключ должен быть
    /// заранее сопряжён кодом, а `tls` — содержать сертификат с этим ключом.
    pub fn open_at(
        endpoint: Endpoint,
        key: &RsaPrivateKey,
        tls: Option<Arc<rustls::ClientConfig>>,
        allow_prompt: bool,
        auth_wait: Duration,
        on_prompt: &dyn Fn(),
    ) -> Result<Connection, AdbError> {
        let (port, version) = match endpoint {
            Endpoint::Tcp(p) => (p, VERSION),
            Endpoint::Tls(p) => (p, VERSION_SKIP_CHECKSUM),
        };
        let addr = SocketAddr::from(([127, 0, 0, 1], port));
        let tcp = TcpStream::connect_timeout(&addr, Duration::from_millis(800)).map_err(|_| AdbError::Closed)?;
        tcp.set_read_timeout(Some(Duration::from_secs(10)))?;
        let _ = tcp.set_nodelay(true);
        let mut stream = Transport::Plain(tcp);
        stream.write_all(&encode(CNXN, version, MAX_DATA, b"host::\0"))?;

        let mut sent_signature = false;
        let mut sent_key = false;
        let started = Instant::now();
        loop {
            let m = read_message(&mut stream).map_err(|e| {
                if sent_key && matches!(e.kind(), io::ErrorKind::WouldBlock | io::ErrorKind::TimedOut) {
                    AdbError::NotAllowed
                } else {
                    AdbError::from(e)
                }
            })?;
            match m.command {
                CNXN => {
                    let max_data = (m.arg1 as usize).clamp(1024, 256 * 1024);
                    return Ok(Connection { stream, max_data, next_id: 1 });
                }
                STLS => {
                    // Беспроводная отладка: дальше всё идёт внутри TLS, ключ проверяется по сертификату
                    let cfg = tls.clone().ok_or_else(|| AdbError::Io("ТВ требует TLS".into()))?;
                    stream.write_all(&encode(STLS, STLS_VERSION, 0, &[]))?;
                    let Transport::Plain(tcp) = stream else {
                        return Err(AdbError::Io("повторный запрос TLS".into()));
                    };
                    stream = Transport::Tls(Box::new(tls_handshake(cfg, tcp)?));
                }
                AUTH if m.arg0 == AUTH_TOKEN => {
                    if !sent_signature {
                        // Подписываем токен: если ключ уже разрешён, ТВ сразу пустит
                        let sig = key
                            .sign(Pkcs1v15Sign::new::<sha1::Sha1>(), &m.data)
                            .map_err(|e| AdbError::Io(e.to_string()))?;
                        stream.write_all(&encode(AUTH, AUTH_SIGNATURE, 0, &sig))?;
                        sent_signature = true;
                    } else if !sent_key && allow_prompt {
                        // Ключ неизвестен — отправляем открытый ключ, ТВ покажет запрос
                        let mut pubkey = android_public_key(key, "lockflow@tv").into_bytes();
                        pubkey.push(0);
                        stream.write_all(&encode(AUTH, AUTH_RSAPUBLICKEY, 0, &pubkey))?;
                        sent_key = true;
                        on_prompt();
                        stream.set_read_timeout(Some(auth_wait))?;
                    } else {
                        return Err(AdbError::NotAllowed);
                    }
                }
                _ => {}
            }
            if started.elapsed() > auth_wait + Duration::from_secs(15) {
                return Err(AdbError::NotAllowed);
            }
        }
    }

    /// Выполнить команду shell и вернуть вывод (stdout и stderr вместе).
    pub fn shell(&mut self, command: &str) -> Result<String, AdbError> {
        self.stream.set_read_timeout(Some(Duration::from_secs(120)))?;
        let local = self.next_id;
        self.next_id += 1;
        let mut dest = format!("shell:{command}").into_bytes();
        dest.push(0);
        self.stream.write_all(&encode(OPEN, local, 0, &dest))?;
        let mut out = Vec::new();
        let mut remote = 0u32;
        loop {
            let m = read_message(&mut self.stream)?;
            if m.arg1 != local {
                continue;
            }
            match m.command {
                OKAY => remote = m.arg0,
                WRTE => {
                    remote = m.arg0;
                    out.extend_from_slice(&m.data);
                    self.stream.write_all(&encode(OKAY, local, remote, &[]))?;
                }
                CLSE => {
                    let _ = self.stream.write_all(&encode(CLSE, local, remote, &[]));
                    break;
                }
                _ => {}
            }
        }
        // shell: в старых adbd работает через PTY — переводы строк приходят как \r\n
        Ok(String::from_utf8_lossy(&out).replace("\r\n", "\n"))
    }

    /// Запустить команду и оставить поток открытым (для stdin процесса).
    pub fn open_stream(self, command: &str) -> Result<Stream, AdbError> {
        self.open_service(&format!("shell:{command}"), 8192)
    }

    /// Скопировать файл на ТВ от имени shell — как `adb push` (протокол sync).
    /// Нужен для установки: файлы в каталоге приложения shell может не прочитать.
    pub fn push(self, data: &[u8], remote: &str, mode: u32) -> Result<(), AdbError> {
        let s = self.open_service("sync:", 8192)?;
        let spec = format!("{remote},{mode}");
        s.write(&sync_request(b"SEND", spec.as_bytes()))?;
        for chunk in data.chunks(64 * 1024) {
            s.write(&sync_request(b"DATA", chunk))?;
        }
        let mtime = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map_or(0, |d| d.as_secs() as u32);
        let mut done = b"DONE".to_vec();
        done.extend_from_slice(&mtime.to_le_bytes());
        s.write(&done)?;
        match s.wait_any(&["OKAY", "FAIL"], Duration::from_secs(60)) {
            Some(0) => Ok(()),
            Some(_) => {
                let out = s.output();
                let reason = out.split("FAIL").nth(1).map(|r| r.get(4..).unwrap_or(r).trim().to_string()).unwrap_or_default();
                Err(AdbError::Io(format!("копирование не удалось: {reason}")))
            }
            None => Err(AdbError::Io("ТВ не подтвердил копирование".into())),
        }
    }

    /// Прочитать файл с ТВ от имени shell — как `adb pull`. Нужен для снимков
    /// экрана: на новых Android приложение не может читать файлы shell на /sdcard.
    pub fn pull(self, remote: &str) -> Result<Vec<u8>, AdbError> {
        let s = self.open_service("sync:", 64 * 1024 * 1024)?;
        s.write(&sync_request(b"RECV", remote.as_bytes()))?;
        s.wait_parse(Duration::from_secs(60), parse_recv)
            .ok_or_else(|| AdbError::Io("ТВ не прислал файл".into()))?
            .map_err(AdbError::Io)
    }

    fn open_service(mut self, service: &str, keep: usize) -> Result<Stream, AdbError> {
        let local = self.next_id;
        let mut dest = service.as_bytes().to_vec();
        dest.push(0);
        self.stream.write_all(&encode(OPEN, local, 0, &dest))?;
        self.stream.set_read_timeout(Some(Duration::from_secs(10)))?;
        let remote = loop {
            let m = read_message(&mut self.stream)?;
            match m.command {
                OKAY if m.arg1 == local => break m.arg0,
                CLSE if m.arg1 == local => return Err(AdbError::Io("команда не запустилась".into())),
                _ => {}
            }
        };
        // Читаем короткими порциями: в паузах между ними успевают пройти наши записи
        self.stream.set_read_timeout(Some(Duration::from_millis(15)))?;
        let io = Arc::new(Io { transport: Mutex::new(self.stream), writer_waiting: AtomicBool::new(false) });
        let state = Arc::new((Mutex::new(StreamState { acked: true, keep, ..Default::default() }), Condvar::new()));
        let (o, st) = (io.clone(), state.clone());
        std::thread::spawn(move || Stream::pump(o, st, local));
        Ok(Stream { io, local, remote, state, max_data: self.max_data })
    }
}

fn sync_request(id: &[u8; 4], payload: &[u8]) -> Vec<u8> {
    let mut m = id.to_vec();
    m.extend_from_slice(&(payload.len() as u32).to_le_bytes());
    m.extend_from_slice(payload);
    m
}

/// Ответ sync RECV: блоки DATA, в конце DONE (или FAIL с причиной).
fn parse_recv(buf: &[u8]) -> Option<Result<Vec<u8>, String>> {
    let mut out = Vec::new();
    let mut i = 0;
    while buf.len() >= i + 8 {
        let id = &buf[i..i + 4];
        let len = u32::from_le_bytes([buf[i + 4], buf[i + 5], buf[i + 6], buf[i + 7]]) as usize;
        match id {
            b"DONE" => return Some(Ok(out)),
            b"DATA" | b"FAIL" => {
                if buf.len() < i + 8 + len {
                    return None;
                }
                let body = &buf[i + 8..i + 8 + len];
                if id == b"FAIL" {
                    return Some(Err(String::from_utf8_lossy(body).into_owned()));
                }
                out.extend_from_slice(body);
                i += 8 + len;
            }
            _ => return Some(Err("непонятный ответ sync".into())),
        }
    }
    None
}

fn tls_handshake(cfg: Arc<rustls::ClientConfig>, mut tcp: TcpStream) -> Result<rustls::StreamOwned<rustls::ClientConnection, TcpStream>, AdbError> {
    let name = rustls::pki_types::ServerName::IpAddress(std::net::Ipv4Addr::LOCALHOST.into());
    let mut conn = rustls::ClientConnection::new(cfg, name).map_err(|e| AdbError::Io(e.to_string()))?;
    while conn.is_handshaking() {
        conn.complete_io(&mut tcp).map_err(|e| {
            // ТВ рвёт рукопожатие, если не знает наш ключ — значит, нужно сопряжение кодом
            if e.kind() == io::ErrorKind::InvalidData || e.kind() == io::ErrorKind::ConnectionReset || e.kind() == io::ErrorKind::UnexpectedEof {
                AdbError::NotAllowed
            } else {
                AdbError::from(e)
            }
        })?;
    }
    Ok(rustls::StreamOwned::new(conn, tcp))
}

struct Io {
    transport: Mutex<Transport>,
    /// Писатель ждёт — читающий поток уступает ему очередь.
    writer_waiting: AtomicBool,
}

impl Io {
    fn write(&self, data: &[u8]) -> io::Result<()> {
        self.writer_waiting.store(true, Ordering::SeqCst);
        let mut t = self.transport.lock().unwrap_or_else(|e| e.into_inner());
        self.writer_waiting.store(false, Ordering::SeqCst);
        t.write_all(data)?;
        t.flush()
    }
}

/// Долгоживущий процесс shell: пишем ему в stdin, вывод копится в буфере.
/// Закрытие потока (или падение LockFlow-TV) завершает процесс на ТВ.
pub struct Stream {
    io: Arc<Io>,
    local: u32,
    remote: u32,
    state: Arc<(Mutex<StreamState>, Condvar)>,
    max_data: usize,
}

#[derive(Default)]
struct StreamState {
    acked: bool,
    closed: bool,
    output: Vec<u8>,
    /// Сколько последних байт вывода хранить.
    keep: usize,
}

impl Stream {
    /// Читает сообщения adbd: подтверждения наших записей и вывод процесса.
    fn pump(io: Arc<Io>, state: Arc<(Mutex<StreamState>, Condvar)>, local: u32) {
        let (lock, cv) = &*state;
        let mut buf = Vec::new();
        let mut chunk = vec![0u8; 16 * 1024];
        'outer: loop {
            if io.writer_waiting.load(Ordering::SeqCst) {
                std::thread::sleep(Duration::from_millis(1));
            }
            let n = {
                let mut t = io.transport.lock().unwrap_or_else(|e| e.into_inner());
                match t.read(&mut chunk) {
                    Ok(0) => break,
                    Ok(n) => n,
                    Err(e) if matches!(e.kind(), io::ErrorKind::WouldBlock | io::ErrorKind::TimedOut | io::ErrorKind::Interrupted) => 0,
                    Err(_) => break,
                }
            };
            if n == 0 {
                continue;
            }
            buf.extend_from_slice(&chunk[..n]);
            loop {
                let m = match take_message(&mut buf) {
                    Ok(Some(m)) => m,
                    Ok(None) => break,
                    Err(_) => break 'outer,
                };
                if m.arg1 != local {
                    continue;
                }
                match m.command {
                    OKAY => {
                        lock.lock().unwrap_or_else(|e| e.into_inner()).acked = true;
                        cv.notify_all();
                    }
                    WRTE => {
                        {
                            let mut s = lock.lock().unwrap_or_else(|e| e.into_inner());
                            s.output.extend_from_slice(&m.data);
                            let excess = s.output.len().saturating_sub(s.keep);
                            s.output.drain(..excess);
                        }
                        cv.notify_all();
                        if io.write(&encode(OKAY, local, m.arg0, &[])).is_err() {
                            break 'outer;
                        }
                    }
                    CLSE => break 'outer,
                    _ => {}
                }
            }
        }
        lock.lock().unwrap_or_else(|e| e.into_inner()).closed = true;
        cv.notify_all();
    }

    pub fn is_closed(&self) -> bool {
        self.state.0.lock().unwrap_or_else(|e| e.into_inner()).closed
    }

    /// Записать в stdin и дождаться подтверждения adbd (протокол требует
    /// подтверждения каждого пакета перед следующим).
    pub fn write(&self, data: &[u8]) -> Result<(), AdbError> {
        let (lock, cv) = &*self.state;
        for chunk in data.chunks(self.max_data.min(MAX_DATA as usize)) {
            let mut s = lock.lock().unwrap_or_else(|e| e.into_inner());
            let deadline = Instant::now() + Duration::from_secs(3);
            while !s.acked && !s.closed {
                let left = deadline.saturating_duration_since(Instant::now());
                if left.is_zero() {
                    return Err(AdbError::Io("ТВ не отвечает".into()));
                }
                s = cv.wait_timeout(s, left).unwrap_or_else(|e| e.into_inner()).0;
            }
            if s.closed {
                return Err(AdbError::Io("процесс завершился".into()));
            }
            s.acked = false;
            drop(s);
            self.io.write(&encode(WRTE, self.local, self.remote, chunk))?;
        }
        Ok(())
    }

    /// Дождаться строки в выводе процесса (например, «готов»).
    pub fn wait_for(&self, needle: &str, timeout: Duration) -> bool {
        self.wait_any(&[needle], timeout).is_some()
    }

    /// Какая из строк первой появилась в выводе (None — не дождались).
    pub fn wait_any(&self, needles: &[&str], timeout: Duration) -> Option<usize> {
        self.wait_parse(timeout, |out| {
            let text = String::from_utf8_lossy(out);
            needles.iter().position(|n| text.contains(n))
        })
    }

    /// Ждать, пока `parse` не распознает вывод (или поток не закроется).
    fn wait_parse<T>(&self, timeout: Duration, parse: impl Fn(&[u8]) -> Option<T>) -> Option<T> {
        let (lock, cv) = &*self.state;
        let deadline = Instant::now() + timeout;
        let mut s = lock.lock().unwrap_or_else(|e| e.into_inner());
        loop {
            if let Some(v) = parse(&s.output) {
                return Some(v);
            }
            let left = deadline.saturating_duration_since(Instant::now());
            if s.closed || left.is_zero() {
                return None;
            }
            s = cv.wait_timeout(s, left).unwrap_or_else(|e| e.into_inner()).0;
        }
    }

    /// Последний вывод процесса — для сообщений об ошибке.
    pub fn output(&self) -> String {
        String::from_utf8_lossy(&self.state.0.lock().unwrap_or_else(|e| e.into_inner()).output).replace("\r\n", "\n")
    }
}

impl Drop for Stream {
    fn drop(&mut self) {
        let _ = self.io.write(&encode(CLSE, self.local, self.remote, &[]));
        let t = self.io.transport.lock().unwrap_or_else(|e| e.into_inner());
        let _ = t.socket().shutdown(std::net::Shutdown::Both);
    }
}

/// Безопасная подстановка в команду shell: только «простые» символы.
pub fn shell_safe(s: &str) -> bool {
    !s.is_empty() && s.chars().all(|c| c.is_ascii_alphanumeric() || "._-/:".contains(c))
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Зависший adbd принимает подключение, но молчит: понятная ошибка вместо «os error 11».
    #[test]
    fn silent_adbd_is_reported_as_stuck() {
        let silent = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        let port = silent.local_addr().unwrap().port();
        let key = RsaPrivateKey::new(&mut rand_core::OsRng, 1024).unwrap();
        let r = Connection::open_at(Endpoint::Tcp(port), &key, None, true, Duration::from_secs(1), &|| {});
        assert_eq!(r.err(), Some(AdbError::Stuck));
    }

    #[test]
    fn message_layout() {
        let m = encode(CNXN, VERSION, MAX_DATA, b"host::\0");
        assert_eq!(m.len(), 24 + 7);
        assert_eq!(&m[0..4], b"CNXN");
        let magic = u32::from_le_bytes([m[20], m[21], m[22], m[23]]);
        assert_eq!(magic, CNXN ^ 0xffff_ffff);
        let sum = u32::from_le_bytes([m[16], m[17], m[18], m[19]]);
        assert_eq!(sum, b"host::\0".iter().map(|b| *b as u32).sum::<u32>());
    }

    #[test]
    fn public_key_format() {
        let key = RsaPrivateKey::new(&mut rand_core::OsRng, 2048).unwrap();
        let line = android_public_key(&key, "lockflow@tv");
        let (b64, name) = line.split_once(' ').unwrap();
        assert_eq!(name, "lockflow@tv");
        // 4 + 4 + 256 + 256 + 4 = 524 байта → 700 символов base64
        assert_eq!(b64.len(), 700);
    }

    #[test]
    fn n0inv_is_negative_inverse() {
        let key = RsaPrivateKey::new(&mut rand_core::OsRng, 2048).unwrap();
        let n = key.n().to_bytes_le();
        let n0 = u32::from_le_bytes([n[0], n[1], n[2], n[3]]);
        let mut inv: u32 = n0;
        for _ in 0..5 {
            inv = inv.wrapping_mul(2u32.wrapping_sub(n0.wrapping_mul(inv)));
        }
        assert_eq!(n0.wrapping_mul(inv), 1);
    }

    #[test]
    fn sync_recv_parsing() {
        let mut b = sync_request(b"DATA", b"hello ");
        assert!(parse_recv(&b).is_none());
        b.extend(sync_request(b"DATA", b"world"));
        b.extend(b"DONE\0\0\0\0");
        assert_eq!(parse_recv(&b), Some(Ok(b"hello world".to_vec())));
        assert_eq!(parse_recv(&sync_request(b"FAIL", b"no such file")), Some(Err("no such file".into())));
    }

    #[test]
    fn framing_survives_partial_reads() {
        let m = encode(WRTE, 7, 1, b"abc");
        let mut buf = m[..10].to_vec();
        assert!(take_message(&mut buf).unwrap().is_none());
        buf.extend_from_slice(&m[10..]);
        buf.extend_from_slice(&encode(OKAY, 7, 1, &[]));
        assert_eq!(take_message(&mut buf).unwrap().unwrap().data, b"abc");
        assert_eq!(take_message(&mut buf).unwrap().unwrap().command, OKAY);
        assert!(buf.is_empty());
    }

    #[test]
    fn rejects_unsafe_shell_args() {
        assert!(shell_safe("com.example.app"));
        assert!(shell_safe("/data/data/x/files/upload/a.apk"));
        assert!(!shell_safe("a; rm -rf /"));
        assert!(!shell_safe("$(id)"));
        assert!(!shell_safe("a b"));
        assert!(!shell_safe(""));
    }
}
