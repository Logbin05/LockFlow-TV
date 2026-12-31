use crate::imaging;
use crate::security::{self, Event};
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use std::path::Path;

pub const ACCENTS: &[(&str, &str)] = &[
    ("#0A84FF", "Синий"),
    ("#BF5AF2", "Фиолетовый"),
    ("#FF375F", "Розовый"),
    ("#FF9F0A", "Оранжевый"),
    ("#30D158", "Зелёный"),
    ("#64D2FF", "Голубой"),
];

pub fn accents_json() -> Value {
    Value::Array(ACCENTS.iter().map(|(c, n)| json!({"color": c, "name": n})).collect())
}

#[derive(Serialize, Deserialize, Clone, Debug, Default)]
#[serde(default)]
pub struct Device {
    pub id: String,
    pub name: String,
    /// SHA-256 токена; сам токен есть только в cookie браузера.
    pub token_hash: String,
    /// Токен открытым текстом из старых версий — при загрузке заменяется хешем.
    #[serde(skip_serializing_if = "String::is_empty")]
    pub token: String,
    pub created: u64,
    pub last_seen: u64,
    pub last_ip: String,
}

#[derive(Serialize, Deserialize, Clone, Debug)]
#[serde(default)]
pub struct Config {
    pub tv_name: String,
    pub wallpaper: String,
    pub wallpaper_rev: u64,
    pub accent: String,
    pub columns: u32,
    pub labels: String,
    pub clock_24h: bool,
    pub top_shelf: bool,
    pub favorites: Vec<String>,
    pub order: Vec<String>,
    pub hidden: Vec<String>,
    pub favorites_seeded: bool,
    pub devices: Vec<Device>,
    pub security_log: Vec<Event>,
    /// ТВ хотя бы раз разрешил LockFlow-TV отладку (ADB) — можно подключаться без запроса.
    pub adb_trusted: bool,
    /// Фильтр экрана (аналог «Ночной подсветки» и «Сверхтёмного режима»).
    pub filter_enabled: bool,
    pub filter_warmth: u32,
    pub filter_dim: u32,
    pub filter_schedule: bool,
    pub filter_from: String,
    pub filter_to: String,
}

impl Default for Config {
    fn default() -> Self {
        Config {
            tv_name: "Телевизор".into(),
            wallpaper: "aurora".into(),
            wallpaper_rev: 0,
            accent: ACCENTS[0].0.into(),
            columns: 5,
            labels: "focus".into(),
            clock_24h: true,
            top_shelf: true,
            favorites: Vec::new(),
            order: Vec::new(),
            hidden: Vec::new(),
            favorites_seeded: false,
            devices: Vec::new(),
            security_log: Vec::new(),
            adb_trusted: false,
            filter_enabled: false,
            filter_warmth: 50,
            filter_dim: 0,
            filter_schedule: false,
            filter_from: "22:00".into(),
            filter_to: "07:00".into(),
        }
    }
}

impl Config {
    /// Загружает настройки; второй результат — нужно ли сразу пересохранить
    /// (в старом файле были открытые токены).
    pub fn load(path: &Path) -> (Config, bool) {
        let mut cfg: Config = std::fs::read_to_string(path)
            .ok()
            .and_then(|s| serde_json::from_str(&s).ok())
            .unwrap_or_default();
        let migrated = cfg.migrate();
        (cfg, migrated)
    }

    fn migrate(&mut self) -> bool {
        let mut changed = false;
        for d in self.devices.iter_mut() {
            if !d.token.is_empty() {
                d.token_hash = security::hash_token(&d.token);
                d.token.clear();
                changed = true;
            }
        }
        changed
    }

    pub fn log_event(&mut self, kind: &str, ip: &str, detail: &str) {
        self.security_log.push(Event {
            at: crate::util::now_ms(),
            kind: kind.into(),
            ip: ip.into(),
            detail: detail.into(),
        });
        let excess = self.security_log.len().saturating_sub(security::MAX_EVENTS);
        self.security_log.drain(..excess);
    }

    /// Атомарная запись: сначала во временный файл, потом rename.
    pub fn save(&self, path: &Path) -> std::io::Result<()> {
        let tmp = path.with_extension("tmp");
        std::fs::write(&tmp, serde_json::to_vec_pretty(self)?)?;
        std::fs::rename(tmp, path)
    }

    /// Настройки без токенов устройств — для веб-интерфейса и экрана ТВ.
    pub fn public(&self) -> Value {
        json!({
            "tv_name": self.tv_name,
            "wallpaper": self.wallpaper,
            "wallpaper_rev": self.wallpaper_rev,
            "accent": self.accent,
            "columns": self.columns,
            "labels": self.labels,
            "clock_24h": self.clock_24h,
            "top_shelf": self.top_shelf,
            "adb_trusted": self.adb_trusted,
            "filter_enabled": self.filter_enabled,
            "filter_warmth": self.filter_warmth,
            "filter_dim": self.filter_dim,
            "filter_schedule": self.filter_schedule,
            "filter_from": self.filter_from,
            "filter_to": self.filter_to,
        })
    }

    pub fn apply_patch(&mut self, patch: &Value, custom_wallpaper_exists: bool) -> Result<(), String> {
        let obj = patch.as_object().ok_or("Ожидался объект с настройками")?;
        for (key, v) in obj {
            let as_bool = || v.as_bool().ok_or(format!("{key}: ожидалось да/нет"));
            let as_str = || v.as_str().ok_or(format!("{key}: ожидалась строка"));
            match key.as_str() {
                "tv_name" => {
                    let s = as_str()?.trim();
                    if s.is_empty() || s.chars().count() > 40 {
                        return Err("Название: от 1 до 40 символов".into());
                    }
                    self.tv_name = s.into();
                }
                "wallpaper" => {
                    let s = as_str()?;
                    if s == "custom" {
                        if !custom_wallpaper_exists {
                            return Err("Сначала загрузите своё фото".into());
                        }
                    } else if !imaging::PRESETS.iter().any(|p| p.id == s) {
                        return Err("Неизвестные обои".into());
                    }
                    self.wallpaper = s.into();
                }
                "accent" => {
                    let s = as_str()?;
                    let valid = s.len() == 7
                        && s.starts_with('#')
                        && s[1..].chars().all(|c| c.is_ascii_hexdigit());
                    if !valid {
                        return Err("Цвет должен быть в формате #RRGGBB".into());
                    }
                    self.accent = s.to_ascii_uppercase();
                }
                "columns" => {
                    let n = v.as_u64().ok_or("columns: ожидалось число")?;
                    if !(4..=7).contains(&n) {
                        return Err("Плиток в ряду: от 4 до 7".into());
                    }
                    self.columns = n as u32;
                }
                "labels" => {
                    let s = as_str()?;
                    if s != "focus" && s != "always" {
                        return Err("Подписи: focus или always".into());
                    }
                    self.labels = s.into();
                }
                "clock_24h" => self.clock_24h = as_bool()?,
                "filter_enabled" => self.filter_enabled = as_bool()?,
                "filter_schedule" => self.filter_schedule = as_bool()?,
                "filter_warmth" | "filter_dim" => {
                    let n = v.as_u64().ok_or(format!("{key}: ожидалось число"))?;
                    // Полное затемнение — чёрный экран без выхода, поэтому не больше 90%
                    let max = if key == "filter_dim" { 90 } else { 100 };
                    if n > max {
                        return Err(format!("{key}: от 0 до {max}"));
                    }
                    if key == "filter_dim" { self.filter_dim = n as u32 } else { self.filter_warmth = n as u32 }
                }
                "filter_from" | "filter_to" => {
                    let s = as_str()?;
                    if !valid_time(s) {
                        return Err("Время в формате ЧЧ:ММ".into());
                    }
                    if key == "filter_from" { self.filter_from = s.into() } else { self.filter_to = s.into() }
                }
                "top_shelf" => self.top_shelf = as_bool()?,
                "require_pairing" => return Err("Подключение без кода отключено ради безопасности".into()),
                _ => return Err(format!("Неизвестная настройка: {key}")),
            }
        }
        Ok(())
    }
}

fn valid_time(s: &str) -> bool {
    let Some((h, m)) = s.split_once(':') else { return false };
    h.len() == 2 && m.len() == 2
        && h.parse::<u32>().map_or(false, |h| h < 24)
        && m.parse::<u32>().map_or(false, |m| m < 60)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn patch_validates_and_applies() {
        let mut c = Config::default();
        c.apply_patch(&json!({"columns": 6, "accent": "#ff375f", "labels": "always"}), false)
            .unwrap();
        assert_eq!(c.columns, 6);
        assert_eq!(c.accent, "#FF375F");
        assert!(c.apply_patch(&json!({"columns": 9}), false).is_err());
        assert!(c.apply_patch(&json!({"wallpaper": "custom"}), false).is_err());
        assert!(c.apply_patch(&json!({"wallpaper": "ocean"}), false).is_ok());
        assert!(c.apply_patch(&json!({"nope": 1}), false).is_err());
    }

    #[test]
    fn old_config_files_still_load() {
        let c: Config = serde_json::from_str(r#"{"tv_name":"Кухня"}"#).unwrap();
        assert_eq!(c.tv_name, "Кухня");
        assert_eq!(c.columns, 5);
    }

    #[test]
    fn plaintext_tokens_are_migrated_and_open_access_is_gone() {
        let mut c: Config = serde_json::from_str(
            r#"{"require_pairing":false,"devices":[{"id":"a","name":"Mac","token":"secret"}]}"#,
        )
        .unwrap();
        assert!(c.migrate());
        assert_eq!(c.devices[0].token_hash, security::hash_token("secret"));
        let saved = serde_json::to_string(&c).unwrap();
        assert!(!saved.contains("secret") && !saved.contains("require_pairing"));
        assert!(c.apply_patch(&json!({"require_pairing": false}), false).is_err());
    }

    #[test]
    fn filter_settings_are_validated() {
        let mut c = Config::default();
        assert!(c.apply_patch(&json!({"filter_enabled": true, "filter_warmth": 70, "filter_dim": 40, "filter_from": "21:30"}), false).is_ok());
        assert_eq!((c.filter_warmth, c.filter_dim, c.filter_from.as_str()), (70, 40, "21:30"));
        assert!(c.apply_patch(&json!({"filter_dim": 100}), false).is_err());
        assert!(c.apply_patch(&json!({"filter_to": "25:00"}), false).is_err());
        assert!(c.apply_patch(&json!({"filter_to": "7:00"}), false).is_err());
    }

    #[test]
    fn security_log_is_bounded() {
        let mut c = Config::default();
        for i in 0..100 {
            c.log_event("test", "1.2.3.4", &i.to_string());
        }
        assert_eq!(c.security_log.len(), security::MAX_EVENTS);
        assert_eq!(c.security_log.last().unwrap().detail, "99");
    }
}
