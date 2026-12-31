//! Безопасность веб-пульта: подключиться могут только устройства, которые
//! владелец сам добавил.
//!
//! - Новое устройство подключается только при открытом «окне подключения»
//!   (открывается на ТВ или с доверенного устройства, 3 минуты, одно устройство).
//!   Пока устройств нет совсем — окно открыто, иначе первое не подключить.
//! - Код из 6 цифр показывается только на экране ТВ, 3 попытки на код;
//!   после трёх «сгоревших» кодов подряд подключение закрывается на 10 минут.
//! - В настройках хранится только SHA-256 токена устройства.
//! - Запросы принимаются только из локальной сети и только по адресу ТВ
//!   (защита от проброса порта, чужих сайтов и DNS rebinding).

use serde::{Deserialize, Serialize};
use std::net::IpAddr;
use std::time::{Duration, Instant};

pub const WINDOW: Duration = Duration::from_secs(180);
pub const CODE_TTL: Duration = Duration::from_secs(120);
pub const CODE_DIGITS: usize = 6;
pub const ATTEMPTS_PER_CODE: u32 = 3;
pub const LOCKOUT_AFTER_BURNED: usize = 3;
pub const BURN_WINDOW: Duration = Duration::from_secs(600);
pub const LOCKOUT: Duration = Duration::from_secs(600);
/// Не чаще одного нового кода за этот интервал (повторный запрос показывает тот же код).
const CODE_REFRESH: Duration = Duration::from_secs(15);
pub const MAX_EVENTS: usize = 60;

pub fn hash_token(token: &str) -> String {
    let d = ring::digest::digest(&ring::digest::SHA256, token.as_bytes());
    d.as_ref().iter().map(|b| format!("{b:02x}")).collect()
}

/// Частные, loopback и link-local адреса — то, что бывает в домашней сети.
pub fn is_local(ip: IpAddr) -> bool {
    match ip {
        IpAddr::V4(v) => v.is_private() || v.is_loopback() || v.is_link_local(),
        IpAddr::V6(v) => {
            if let Some(m) = v.to_ipv4_mapped() {
                return is_local(IpAddr::V4(m));
            }
            let s = v.segments()[0];
            v.is_loopback() || (s & 0xfe00) == 0xfc00 || (s & 0xffc0) == 0xfe80
        }
    }
}

/// Заголовок Host: только IP-адрес, localhost или имя *.local. Чужое доменное
/// имя означает, что страницу открыли через DNS rebinding.
pub fn host_allowed(host: &str) -> bool {
    let host = host.trim();
    let name = if let Some(rest) = host.strip_prefix('[') {
        match rest.split_once(']') {
            Some((inner, _)) => inner,
            None => return false,
        }
    } else {
        host.rsplit_once(':').map_or(host, |(h, port)| {
            if port.chars().all(|c| c.is_ascii_digit()) { h } else { host }
        })
    };
    if name.parse::<IpAddr>().is_ok() {
        return true;
    }
    let lower = name.to_ascii_lowercase();
    lower == "localhost" || (lower.ends_with(".local") && lower.len() > 6)
}

/// Origin (если браузер его прислал) должен указывать на тот же адрес, что и Host.
pub fn origin_allowed(origin: Option<&str>, host: &str) -> bool {
    match origin {
        None => true,
        Some(o) => {
            let rest = o.strip_prefix("http://").or_else(|| o.strip_prefix("https://"));
            rest.map_or(false, |r| r.trim_end_matches('/').eq_ignore_ascii_case(host.trim()))
        }
    }
}

#[derive(Serialize, Deserialize, Clone, Debug, Default)]
#[serde(default)]
pub struct Event {
    pub at: u64,
    pub kind: String,
    pub ip: String,
    pub detail: String,
}

#[derive(Debug, PartialEq)]
pub enum StartError {
    Closed,
    Locked(u64),
}

#[derive(Debug, PartialEq)]
pub enum FinishError {
    NoCode,
    Locked(u64),
    Wrong { left: u32 },
    /// Код исчерпан; true — после этого включилась блокировка.
    Burned { locked: bool },
}

struct Code {
    value: String,
    expires: Instant,
    attempts: u32,
}

#[derive(Default)]
pub struct Pairing {
    window_until: Option<Instant>,
    code: Option<Code>,
    burned: Vec<Instant>,
    lockout_until: Option<Instant>,
}

impl Pairing {
    pub fn locked_for(&self, now: Instant) -> Option<u64> {
        self.lockout_until
            .filter(|t| *t > now)
            .map(|t| t.saturating_duration_since(now).as_secs().max(1))
    }

    pub fn is_open(&self, now: Instant, no_devices: bool) -> bool {
        self.locked_for(now).is_none() && (no_devices || self.window_until.map_or(false, |t| t > now))
    }

    pub fn window_left(&self, now: Instant) -> u64 {
        self.window_until.map_or(0, |t| t.saturating_duration_since(now).as_secs())
    }

    pub fn open(&mut self, now: Instant) -> Result<u64, StartError> {
        if let Some(s) = self.locked_for(now) {
            return Err(StartError::Locked(s));
        }
        self.window_until = Some(now + WINDOW);
        Ok(WINDOW.as_secs())
    }

    pub fn close(&mut self) {
        self.window_until = None;
        self.code = None;
    }

    /// Выдаёт код (или повторяет действующий) — его покажет телевизор.
    pub fn start(&mut self, now: Instant, no_devices: bool, random: impl FnOnce() -> String) -> Result<(String, u64), StartError> {
        if let Some(s) = self.locked_for(now) {
            return Err(StartError::Locked(s));
        }
        if !self.is_open(now, no_devices) {
            return Err(StartError::Closed);
        }
        // Повторное нажатие «Показать код» не перебирает коды, а показывает тот же
        let reuse = matches!(&self.code, Some(c) if c.expires > now + CODE_REFRESH);
        if !reuse {
            self.code = Some(Code { value: random(), expires: now + CODE_TTL, attempts: 0 });
        }
        let code = self.code.as_ref().expect("код только что создан");
        // Окно не должно закрыться, пока действует выданный код
        if !no_devices {
            let until = self.window_until.unwrap_or(now).max(code.expires);
            self.window_until = Some(until);
        }
        Ok((code.value.clone(), code.expires.saturating_duration_since(now).as_secs()))
    }

    pub fn finish(&mut self, now: Instant, entered: &str) -> Result<(), FinishError> {
        if let Some(s) = self.locked_for(now) {
            return Err(FinishError::Locked(s));
        }
        let code = match self.code.as_mut() {
            Some(c) if c.expires > now => c,
            _ => {
                self.code = None;
                return Err(FinishError::NoCode);
            }
        };
        code.attempts += 1;
        if code.value == entered.trim() {
            // Одно окно — одно устройство
            self.close();
            self.burned.clear();
            return Ok(());
        }
        if code.attempts < ATTEMPTS_PER_CODE {
            return Err(FinishError::Wrong { left: ATTEMPTS_PER_CODE - code.attempts });
        }
        self.code = None;
        self.burned.retain(|t| now.saturating_duration_since(*t) < BURN_WINDOW);
        self.burned.push(now);
        let locked = self.burned.len() >= LOCKOUT_AFTER_BURNED;
        if locked {
            self.lockout_until = Some(now + LOCKOUT);
            self.burned.clear();
            self.window_until = None;
        }
        Err(FinishError::Burned { locked })
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::net::{Ipv4Addr, Ipv6Addr};

    fn code(n: &str) -> impl FnOnce() -> String + '_ {
        move || n.to_string()
    }

    #[test]
    fn local_networks_only() {
        assert!(is_local(IpAddr::V4(Ipv4Addr::new(192, 168, 1, 7))));
        assert!(is_local(IpAddr::V4(Ipv4Addr::new(10, 0, 0, 2))));
        assert!(is_local(IpAddr::V4(Ipv4Addr::LOCALHOST)));
        assert!(!is_local(IpAddr::V4(Ipv4Addr::new(8, 8, 8, 8))));
        assert!(!is_local(IpAddr::V4(Ipv4Addr::new(100, 64, 0, 1))));
        assert!(is_local(IpAddr::V6("fe80::1".parse::<Ipv6Addr>().unwrap())));
        assert!(is_local(IpAddr::V6("::ffff:192.168.0.5".parse::<Ipv6Addr>().unwrap())));
        assert!(!is_local(IpAddr::V6("2001:db8::1".parse::<Ipv6Addr>().unwrap())));
    }

    #[test]
    fn host_and_origin_checks() {
        assert!(host_allowed("192.168.1.5:8080"));
        assert!(host_allowed("localhost:8443"));
        assert!(host_allowed("[fe80::1]:8080"));
        assert!(host_allowed("tv.local"));
        assert!(!host_allowed("evil.example.com:8080"));
        assert!(!host_allowed(".local"));
        assert!(origin_allowed(None, "192.168.1.5:8080"));
        assert!(origin_allowed(Some("http://192.168.1.5:8080"), "192.168.1.5:8080"));
        assert!(origin_allowed(Some("https://192.168.1.5:8443"), "192.168.1.5:8443"));
        assert!(!origin_allowed(Some("https://evil.example.com"), "192.168.1.5:8080"));
        assert!(!origin_allowed(Some("null"), "192.168.1.5:8080"));
    }

    #[test]
    fn tokens_are_hashed() {
        let h = hash_token("abc");
        assert_eq!(h, "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
    }

    #[test]
    fn closed_window_blocks_new_devices() {
        let now = Instant::now();
        let mut p = Pairing::default();
        // Первое устройство можно подключить без окна
        assert!(p.start(now, true, code("111111")).is_ok());
        let mut p = Pairing::default();
        assert_eq!(p.start(now, false, code("111111")), Err(StartError::Closed));
        p.open(now).unwrap();
        assert_eq!(p.start(now, false, code("222222")).unwrap().0, "222222");
        // окно закрывается по таймеру
        let later = now + WINDOW + CODE_TTL + Duration::from_secs(1);
        assert_eq!(p.start(later, false, code("333333")), Err(StartError::Closed));
    }

    #[test]
    fn one_device_per_window() {
        let now = Instant::now();
        let mut p = Pairing::default();
        p.open(now).unwrap();
        p.start(now, false, code("123456")).unwrap();
        assert_eq!(p.finish(now, "123456"), Ok(()));
        assert_eq!(p.start(now, false, code("654321")), Err(StartError::Closed));
    }

    #[test]
    fn repeated_start_reuses_code() {
        let now = Instant::now();
        let mut p = Pairing::default();
        p.open(now).unwrap();
        p.start(now, false, code("123456")).unwrap();
        let again = p.start(now + Duration::from_secs(5), false, code("999999")).unwrap();
        assert_eq!(again.0, "123456");
    }

    #[test]
    fn three_burned_codes_lock_pairing() {
        let mut now = Instant::now();
        let mut p = Pairing::default();
        p.open(now).unwrap();
        for round in 0..LOCKOUT_AFTER_BURNED {
            p.start(now, false, code("123456")).unwrap();
            assert_eq!(p.finish(now, "000000"), Err(FinishError::Wrong { left: 2 }));
            assert_eq!(p.finish(now, "000001"), Err(FinishError::Wrong { left: 1 }));
            let last = round + 1 == LOCKOUT_AFTER_BURNED;
            assert_eq!(p.finish(now, "000002"), Err(FinishError::Burned { locked: last }));
            now += Duration::from_secs(20);
        }
        assert!(matches!(p.start(now, false, code("1")), Err(StartError::Locked(_))));
        assert!(matches!(p.open(now), Err(StartError::Locked(_))));
        // блокировка действует даже для самого первого устройства
        assert!(matches!(p.start(now, true, code("1")), Err(StartError::Locked(_))));
        let after = now + LOCKOUT + Duration::from_secs(1);
        assert!(p.open(after).is_ok());
    }

    #[test]
    fn expired_code_is_rejected() {
        let now = Instant::now();
        let mut p = Pairing::default();
        p.start(now, true, code("123456")).unwrap();
        assert_eq!(p.finish(now + CODE_TTL + Duration::from_secs(1), "123456"), Err(FinishError::NoCode));
    }
}
