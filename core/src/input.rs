//! Ввод без специальных возможностей. Через ADB самого ТВ запускается
//! `InputServer` (класс из нашего же APK) с правами shell: он вводит нажатия
//! клавиш и касания прямо в систему — как настоящие клавиатура и сенсор.
//! Команды идут ему в stdin по открытому потоку ADB, поэтому другие
//! приложения на ТВ подключиться к нему не могут.

use crate::adb::Stream;
use crate::server::Core;
use crate::util::log;
use serde_json::json;
use std::time::Duration;

/// Клавиши веб-пульта, которые вводятся как настоящие (коды Android KeyEvent).
pub(crate) fn keycode(key: &str) -> Option<u32> {
    Some(match key {
        "up" => 19,
        "down" => 20,
        "left" => 21,
        "right" => 22,
        "ok" => 23,
        "back" => 4,
        "menu" => 82,
        _ => return None,
    })
}

/// Путь к APK можно подставить в команду: только простые символы (на Android 11+
/// путь вида /data/app/~~Ab12==/com.local.tvhome-Cd34==/base.apk). В команде он
/// ещё и в одинарных кавычках.
fn apk_safe(s: &str) -> bool {
    s.starts_with('/') && s.ends_with(".apk") && s.chars().all(|c| c.is_ascii_alphanumeric() || "._-/=~".contains(c))
}

impl Core {
    fn input_spawn(&self) -> Result<Stream, String> {
        let conn = self.adb_quiet().ok_or("Расширенный доступ не включён")?;
        let info = self.platform.call("getInfo", json!({}))?;
        let apk = info["apk"].as_str().unwrap_or_default();
        if !apk_safe(apk) {
            return Err("Не удалось найти APK LockFlow-TV".into());
        }
        let stream = conn
            .open_stream(&format!("CLASSPATH='{apk}' exec app_process /system/bin com.local.tvlauncher.InputServer"))
            .map_err(|e| e.to_string())?;
        // Запуск Dalvik на слабом ТВ занимает 1–3 с
        if !stream.wait_for("LOCKFLOW-INPUT-READY", Duration::from_secs(10)) {
            let out = stream.output();
            log(&format!("InputServer не запустился: {out}"));
            return Err("Не удалось запустить ввод через расширенный доступ".into());
        }
        log("InputServer запущен");
        Ok(stream)
    }

    /// Отправить команду процессу ввода (при необходимости запустив его).
    fn input_send(&self, line: &str) -> Result<(), String> {
        let mut guard = self.input.lock().unwrap_or_else(|e| e.into_inner());
        for attempt in 0..2 {
            if guard.as_ref().map_or(true, Stream::is_closed) {
                *guard = None;
                *guard = Some(self.input_spawn()?);
            }
            let stream = guard.as_ref().expect("запущен выше");
            match stream.write(format!("{line}\n").as_bytes()) {
                Ok(()) => return Ok(()),
                Err(e) if attempt == 0 => {
                    log(&format!("InputServer: {e}, перезапуск"));
                    *guard = None;
                }
                Err(e) => return Err(e.to_string()),
            }
        }
        Err("ввод недоступен".into())
    }

    /// Запустить заранее, чтобы первое нажатие с пульта не ждало старта.
    pub(crate) fn input_warmup(&self) {
        if !self.config.lock().unwrap_or_else(|e| e.into_inner()).adb_trusted {
            return;
        }
        // Остаток прошлого обновления: процесс перезапустился раньше, чем удалил файл
        if let Some(mut c) = self.adb_quiet() {
            let _ = c.shell("rm -f /data/local/tmp/lockflow-install.apk");
        }
        if let Err(e) = self.input_send("ping") {
            log(&format!("InputServer: {e}"));
        }
    }

    /// Настоящее нажатие клавиши. None — клавиша не из таблицы или нет доступа.
    pub(crate) fn input_key(&self, key: &str) -> Option<Result<(), String>> {
        let code = keycode(key)?;
        if !self.config.lock().unwrap_or_else(|e| e.into_inner()).adb_trusted {
            return None;
        }
        Some(self.input_send(&format!("key {code}")))
    }

    pub(crate) fn input_tap(&self, x: i64, y: i64) -> Result<(), String> {
        self.input_send(&format!("tap {x} {y}"))
    }

    pub(crate) fn input_swipe(&self, x: i64, y: i64, x2: i64, y2: i64, ms: i64) -> Result<(), String> {
        self.input_send(&format!("swipe {x} {y} {x2} {y2} {ms}"))
    }

    /// Вставка текста из буфера обмена (Ctrl+V), с заменой — сначала Ctrl+A.
    pub(crate) fn input_paste(&self, replace: bool) -> Result<(), String> {
        self.input_send(if replace { "paste 1" } else { "paste 0" })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn apk_paths() {
        assert!(apk_safe("/data/app/com.local.tvhome-1.apk"));
        assert!(apk_safe("/data/app/com.local.tvhome-47dHJqt8cjNqfVjdnRQkUg==/base.apk"));
        assert!(apk_safe("/data/app/~~a1_vFIDF_DbN0XQt0xrekw==/com.local.tvhome-kfxs5DxiBpNJExDOoCxKow==/base.apk"));
        assert!(!apk_safe("/data/app/x'y.apk"));
        assert!(!apk_safe("/data/app/x.apk; reboot"));
        assert!(!apk_safe("/data/app/$(id).apk"));
        assert!(!apk_safe("relative.apk"));
    }

    #[test]
    fn only_navigation_keys_are_injected() {
        assert_eq!(keycode("ok"), Some(23));
        assert_eq!(keycode("volup"), None);
        assert_eq!(keycode("home"), None);
    }
}
