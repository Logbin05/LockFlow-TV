//! Расширенный доступ через ADB самого телевизора: то, что обычному
//! приложению на Android 4.4 недоступно, выполняется командами shell.
//! Из веба приходят только заранее известные действия — произвольные
//! команды не принимаются.

use crate::adb::{self, AdbError, Connection, Endpoint};
use crate::adbtls;
use crate::server::Core;
use crate::util::log;
use serde_json::{json, Value};
use std::sync::{Mutex, MutexGuard};
use std::time::{Duration, Instant};

fn lock<T>(m: &Mutex<T>) -> MutexGuard<'_, T> {
    m.lock().unwrap_or_else(|e| e.into_inner())
}

const ACCESSIBILITY_SERVICE: &str = "com.local.tvlauncher.RemoteAccessibilityService";

/// Значение глобальной настройки → состояние для веба.
fn animations_mode(scale: &str) -> &'static str {
    match scale.trim().parse::<f32>() {
        Ok(v) if v == 0.0 => "off",
        Ok(v) if v < 0.9 => "fast",
        _ => "normal",
    }
}

impl Core {
    pub(crate) fn adb_key(&self) -> Result<rsa::RsaPrivateKey, String> {
        let mut cached = self.adb_key.lock().unwrap_or_else(|e| e.into_inner());
        if let Some(k) = cached.as_ref() {
            return Ok(k.clone());
        }
        let key = adb::load_or_create_key(&self.files_dir.join("adb-key.der"))?;
        *cached = Some(key.clone());
        Ok(key)
    }

    fn adb_trusted(&self) -> bool {
        self.config.lock().unwrap_or_else(|e| e.into_inner()).adb_trusted
    }

    fn adb_tls_config(&self) -> Result<std::sync::Arc<rustls::ClientConfig>, String> {
        let mut cached = self.adb_tls.lock().unwrap_or_else(|e| e.into_inner());
        if let Some(c) = cached.as_ref() {
            return Ok(c.clone());
        }
        let cfg = adbtls::client_config(&self.adb_key()?)?;
        *cached = Some(cfg.clone());
        Ok(cfg)
    }

    /// Порты служб ADB, которые Android объявляет в сети (беспроводная отладка).
    fn adb_service_ports(&self, method: &str) -> Vec<u16> {
        self.platform
            .call(method, json!({}))
            .ok()
            .and_then(|v| v["ports"].as_array().cloned())
            .unwrap_or_default()
            .iter()
            .filter_map(|p| p.as_u64().and_then(|p| u16::try_from(p).ok()))
            .collect()
    }

    /// Где слушает adbd: классический порт 5555 или TLS-порт беспроводной
    /// отладки Android 11+ (он случайный — находим через NSD и запоминаем).
    pub(crate) fn adb_endpoint(&self) -> Option<Endpoint> {
        if adb::port_open() {
            return Some(Endpoint::Tcp(adb::PORT));
        }
        let mut cached = self.adb_tls_port.lock().unwrap_or_else(|e| e.into_inner());
        if let Some(p) = *cached {
            if adb::port_open_at(p) {
                return Some(Endpoint::Tls(p));
            }
        }
        let found = self.adb_service_ports("adbTlsPorts").into_iter().find(|p| adb::port_open_at(*p));
        *cached = found;
        found.map(Endpoint::Tls)
    }

    fn adb_connect(&self, ep: Endpoint, allow_prompt: bool, wait: Duration, prompt: &dyn Fn()) -> Result<Connection, AdbError> {
        let key = self.adb_key().map_err(AdbError::Io)?;
        let tls = match ep {
            Endpoint::Tls(_) => Some(self.adb_tls_config().map_err(AdbError::Io)?),
            Endpoint::Tcp(_) => None,
        };
        Connection::open_at(ep, &key, tls, allow_prompt, wait, prompt)
    }

    /// Подключение без запроса на экране — только если ТВ уже доверяет ключу.
    pub(crate) fn adb_quiet(&self) -> Option<Connection> {
        if !self.adb_trusted() {
            return None;
        }
        if lock(&self.adb_stuck_until).map_or(false, |t| Instant::now() < t) {
            return None;
        }
        let ep = self.adb_endpoint()?;
        match self.adb_connect(ep, false, Duration::from_secs(3), &|| {}) {
            Ok(c) => Some(c),
            Err(AdbError::Stuck) => {
                log("служба отладки не отвечает — минуту работаем без неё");
                *lock(&self.adb_stuck_until) = Some(Instant::now() + Duration::from_secs(60));
                None
            }
            Err(_) => None,
        }
    }

    fn sdk(&self) -> i64 {
        self.platform.call("getInfo", json!({})).ok().and_then(|v| v["sdk"].as_i64()).unwrap_or(19)
    }

    pub(crate) fn adb_status(&self) -> Value {
        let ep = self.adb_endpoint();
        let trusted = self.adb_trusted();
        let (mut connected, mut root) = (false, Value::Null);
        if ep.is_some() && trusted {
            if let Some(mut c) = self.adb_quiet() {
                connected = true;
                if let Ok(id) = c.shell("id") {
                    root = json!(id.contains("uid=0("));
                }
            }
        }
        let wireless = self.platform.call("adbWifi", json!({})).unwrap_or(Value::Null);
        json!({
            "port_open": ep.is_some(),
            "mode": match ep { Some(Endpoint::Tcp(_)) => json!("tcp"), Some(Endpoint::Tls(_)) => json!("tls"), None => Value::Null },
            "trusted": trusted,
            "connected": connected,
            "root": root,
            "sdk": self.sdk(),
            "wireless": wireless["enabled"],
        })
    }

    /// Первое подключение. Порт 5555: ТВ показывает «Разрешить отладку?», ждём
    /// нажатия пультом. Беспроводная отладка (Android 11+): нужен код — adb_pair.
    pub(crate) fn adb_enable(&self) -> Result<Value, String> {
        let Some(ep) = self.adb_endpoint() else {
            if self.sdk() >= 30 {
                return Err("Включите на ТВ «Для разработчиков → Беспроводная отладка» (или «Отладка по сети»), \
                            затем подключите LockFlow-TV по коду сопряжения"
                    .into());
            }
            return Err(AdbError::Closed.to_string());
        };
        let conn = match ep {
            Endpoint::Tcp(_) => {
                self.notify("toast", json!({
                    "text": "Подготовка расширенного доступа",
                    "detail": "Сейчас появится запрос — подтвердите его пультом",
                }));
                let prompt = || {
                    self.notify("toast", json!({
                        "text": "Подтвердите на экране",
                        "detail": "Отметьте «Всегда разрешать с этого компьютера» и нажмите OK",
                    }));
                };
                *lock(&self.adb_stuck_until) = None;
                let mut r = self.adb_connect(ep, true, Duration::from_secs(90), &prompt);
                // Зависла — перезапускаем её системным переключателем «Отладка» (если разрешено)
                if matches!(r, Err(AdbError::Stuck)) && self.platform.call("restartAdb", json!({})).is_ok() {
                    for _ in 0..10 {
                        std::thread::sleep(Duration::from_secs(1));
                        if adb::port_open() {
                            break;
                        }
                    }
                    r = self.adb_connect(ep, true, Duration::from_secs(90), &prompt);
                }
                r.map_err(|e| match e {
                    AdbError::Closed => AdbError::Stuck.to_string(),
                    e => e.to_string(),
                })?
            }
            Endpoint::Tls(_) => self.adb_connect(ep, false, Duration::from_secs(5), &|| {}).map_err(|e| match e {
                AdbError::NotAllowed => "Нужно сопряжение: на ТВ откройте «Беспроводная отладка → Подключить устройство с помощью кода» и введите код ниже".to_string(),
                e => e.to_string(),
            })?,
        };
        self.adb_granted(conn)
    }

    /// Сопряжение с беспроводной отладкой Android 11+ по коду с экрана ТВ.
    pub(crate) fn adb_pair(&self, code: &str, port: Option<u16>) -> Result<Value, String> {
        let candidates = match port {
            Some(p) => vec![p],
            None => self.adb_service_ports("adbPairPorts"),
        };
        let port = candidates.into_iter().find(|p| adb::port_open_at(*p)).ok_or(
            "Не найдено окно сопряжения. На ТВ: «Для разработчиков → Беспроводная отладка → \
             Подключить устройство с помощью кода» — и не закрывайте его",
        )?;
        let key = self.adb_key()?;
        let device = adbtls::pair(port, code, &key, self.adb_tls_config()?)?;
        log(&format!("сопряжение с беспроводной отладкой: {device}"));
        // После сопряжения adbd объявляет порт подключения не сразу
        *self.adb_tls_port.lock().unwrap_or_else(|e| e.into_inner()) = None;
        let mut ep = None;
        for _ in 0..6 {
            ep = self.adb_endpoint();
            if ep.is_some() {
                break;
            }
            std::thread::sleep(Duration::from_secs(1));
        }
        let ep = ep.ok_or("Сопряжение прошло, но порт беспроводной отладки не найден — попробуйте «Включить» ещё раз")?;
        let conn = self.adb_connect(ep, false, Duration::from_secs(5), &|| {}).map_err(|e| e.to_string())?;
        self.adb_granted(conn)
    }

    /// ТВ впустил наш ключ: запоминаем и выдаём себе нужные разрешения.
    fn adb_granted(&self, mut conn: Connection) -> Result<Value, String> {
        {
            let mut cfg = self.config.lock().unwrap_or_else(|e| e.into_inner());
            cfg.adb_trusted = true;
            cfg.log_event("adb", "", "LockFlow-TV получил расширенный доступ (ADB)");
            self.save_config(&cfg);
        }
        self.enable_service(&mut conn);
        drop(conn);
        self.notify("toast", json!({ "text": "Расширенный доступ включён", "detail": "" }));
        self.input_warmup();
        Ok(self.adb_status())
    }

    /// После обновления LockFlow-TV Android выключает его службу специальных
    /// возможностей. При старте тихо включаем обратно (если ТВ уже доверяет ключу).
    pub(crate) fn adb_ensure_service(&self) -> Value {
        match self.adb_quiet() {
            Some(mut c) => {
                self.enable_service(&mut c);
                json!({ "ok": true })
            }
            None => json!({ "ok": false }),
        }
    }

    fn enable_service(&self, conn: &mut Connection) {
        let package = self.package_name();
        // Служба «Веб-пульт LockFlow-TV» — стрелки и ввод текста во всех приложениях
        if adb::shell_safe(&package) {
            let ours = format!("{package}/{ACCESSIBILITY_SERVICE}");
            let current = conn.shell("settings get secure enabled_accessibility_services").unwrap_or_default();
            let current = current.trim();
            if !current.split(':').any(|s| s == ours) {
                let list = if current.is_empty() || current == "null" { ours.clone() } else { format!("{current}:{ours}") };
                if list.split(':').all(adb::shell_safe) {
                    let _ = conn.shell(&format!("settings put secure enabled_accessibility_services {list}"));
                }
            }
            let _ = conn.shell("settings put secure accessibility_enabled 1");
            let _ = conn.shell(&format!("pm grant {package} android.permission.WRITE_SECURE_SETTINGS"));
            // Android 6+: окна поверх приложений, системные настройки, установка APK,
            // «что сейчас на экране» и Bluetooth — особые разрешения, выдаём их сразу
            if self.sdk() >= 23 {
                let grants = [
                    format!("appops set {package} SYSTEM_ALERT_WINDOW allow"),
                    format!("appops set {package} WRITE_SETTINGS allow"),
                    format!("appops set {package} GET_USAGE_STATS allow"),
                    format!("appops set {package} REQUEST_INSTALL_PACKAGES allow"),
                    format!("appops set {package} ACCESS_RESTRICTED_SETTINGS allow"),
                    format!("pm grant {package} android.permission.BLUETOOTH_CONNECT"),
                    format!("pm grant {package} android.permission.POST_NOTIFICATIONS"),
                ];
                let _ = conn.shell(&(grants.join(" 2>/dev/null; ") + " 2>/dev/null"));
            }
        }
    }

    fn package_name(&self) -> String {
        self.platform
            .call("getInfo", json!({}))
            .ok()
            .and_then(|v| v["package"].as_str().map(str::to_string))
            .unwrap_or_else(|| "com.local.tvhome".into())
    }

    /// Читать системные флаги может любое приложение — Java отдаёт их сразу,
    /// без медленного `settings get` (на 4.4 это ~1 с на каждый вызов).
    pub(crate) fn adb_settings(&self) -> Result<Value, String> {
        let f = self.platform.call("systemFlags", json!({}))?;
        let anim = f["window_animation_scale"].as_str().unwrap_or("1").to_string();
        Ok(json!({
            "animations": animations_mode(&anim),
            "stay_awake": f["stay_on_while_plugged_in"].as_i64().unwrap_or(0) != 0,
            "unknown_sources": f["install_non_market_apps"].as_bool().unwrap_or(false),
            "developer": f["development_settings_enabled"].as_bool().unwrap_or(false),
        }))
    }

    /// Только известные настройки и значения: команды собираются из констант.
    pub(crate) fn adb_apply(&self, patch: &Value) -> Result<Value, String> {
        let obj = patch.as_object().ok_or("Ожидался объект")?;
        let mut commands: Vec<String> = Vec::new();
        for (k, v) in obj {
            match k.as_str() {
                "animations" => {
                    let scale = match v.as_str().unwrap_or_default() {
                        "normal" => "1.0",
                        "fast" => "0.5",
                        "off" => "0",
                        _ => return Err("animations: normal, fast или off".into()),
                    };
                    for key in ["window_animation_scale", "transition_animation_scale", "animator_duration_scale"] {
                        commands.push(format!("settings put global {key} {scale}"));
                    }
                }
                "stay_awake" => {
                    let on = v.as_bool().ok_or("stay_awake: да/нет")?;
                    commands.push(format!("settings put global stay_on_while_plugged_in {}", if on { 7 } else { 0 }));
                }
                "unknown_sources" => {
                    let on = v.as_bool().ok_or("unknown_sources: да/нет")? as u8;
                    commands.push(format!("settings put global install_non_market_apps {on}"));
                    commands.push(format!("settings put secure install_non_market_apps {on}"));
                }
                "developer" => {
                    let on = v.as_bool().ok_or("developer: да/нет")? as u8;
                    commands.push(format!("settings put global development_settings_enabled {on}"));
                }
                _ => return Err(format!("Неизвестная настройка: {k}")),
            }
        }
        let mut c = self.adb_quiet().ok_or("Расширенный доступ не включён")?;
        for cmd in &commands {
            c.shell(cmd).map_err(|e| e.to_string())?;
        }
        drop(c);
        self.adb_settings()
    }

    /// Тихая установка, как `adb install`: файл копируется в /data/local/tmp
    /// (каталог shell — на прошивках 4.4 shell не всегда может читать файлы
    /// приложения), затем pm install. None — доступа нет, нужен установщик.
    pub(crate) fn adb_install(&self, path: &str) -> Option<Result<(), String>> {
        let conn = self.adb_quiet()?;
        let data = match std::fs::read(path) {
            Ok(d) => d,
            Err(e) => return Some(Err(e.to_string())),
        };
        log(&format!("тихая установка {path}, {} байт", data.len()));
        let remote = "/data/local/tmp/lockflow-install.apk";
        let target = match conn.push(&data, remote, 0o100644) {
            Ok(()) => remote,
            Err(e) => {
                // Запасной путь — прямо из каталога приложения (файл открыт для чтения всем)
                log(&format!("adb push: {e}"));
                if !adb::shell_safe(path) {
                    return Some(Err(e.to_string()));
                }
                path
            }
        };
        let mut c = self.adb_quiet()?;
        // При обновлении самого LockFlow-TV процесс завершится здесь — это и есть успех
        let out = c.shell(&format!("pm install -r {target}"));
        if target == remote {
            let _ = c.shell(&format!("rm {remote}"));
        }
        Some(match out {
            Ok(out) if out.contains("Success") => Ok(()),
            Ok(out) => {
                log(&format!("pm install: {}", out.trim()));
                Err(pm_error(&out))
            }
            Err(e) => Err(e.to_string()),
        })
    }

    /// Нажатие или прокрутка в точке экрана — для режима мыши. Только числа.
    pub(crate) fn adb_input(&self, args: &Value) -> Result<Value, String> {
        let n = |k: &str| -> Result<i64, String> {
            args[k].as_i64().filter(|v| (0..=8192).contains(v)).ok_or(format!("{k}: координата 0..8192"))
        };
        let ms = args["ms"].as_i64().filter(|v| (50..=2000).contains(v)).unwrap_or(300);
        let (fast, cmd) = match args["kind"].as_str().unwrap_or_default() {
            "tap" => {
                let (x, y) = (n("x")?, n("y")?);
                (self.input_tap(x, y), format!("input tap {x} {y}"))
            }
            "swipe" => {
                let (x, y, x2, y2) = (n("x")?, n("y")?, n("x2")?, n("y2")?);
                (self.input_swipe(x, y, x2, y2, ms), format!("input swipe {x} {y} {x2} {y2} {ms}"))
            }
            _ => return Err("kind: tap или swipe".into()),
        };
        // Процесс ввода отвечает мгновенно; запасной путь — команда input (~1 с на 4.4)
        if fast.is_ok() {
            return Ok(json!({ "ok": true }));
        }
        let mut c = self.adb_quiet().ok_or("Для нажатий в режиме мыши нужен расширенный доступ")?;
        c.shell(&cmd).map_err(|e| e.to_string())?;
        Ok(json!({ "ok": true }))
    }

    pub(crate) fn adb_force_stop(&self, package: &str) -> Option<Result<(), String>> {
        if !adb::shell_safe(package) {
            return None;
        }
        let mut c = self.adb_quiet()?;
        Some(c.shell(&format!("am force-stop {package}")).map(|_| ()).map_err(|e| e.to_string()))
    }

    /// Настоящий снимок экрана (любого приложения) через screencap.
    /// Вывод shell идёт через PTY и портит двоичные данные, поэтому — через файл.
    /// Файл забираем через ADB (sync): на новых Android приложение не читает файлы shell.
    pub(crate) fn adb_screenshot(&self) -> Option<Vec<u8>> {
        let mut c = self.adb_quiet()?;
        let path = "/data/local/tmp/lockflow-screen.png";
        c.shell(&format!("screencap -p {path}")).ok()?;
        let data = c.pull(path).ok();
        if let Some(mut c) = self.adb_quiet() {
            let _ = c.shell(&format!("rm {path}"));
        }
        data.filter(|d| d.starts_with(b"\x89PNG"))
    }

    /// Отчёт о сбоях: последнее исключение Java и, с расширенным доступом, записи Android
    /// о падениях LockFlow-TV (dropbox переживает перезапуск) и строки журнала о трансляции.
    pub(crate) fn crash_report(&self) -> String {
        let mut out = format!("LockFlow-TV {}\n", env!("CARGO_PKG_VERSION"));
        let info = self.platform.call("getInfo", serde_json::json!({})).unwrap_or_default();
        out += &format!("{} {}, Android {}\n", info["manufacturer"].as_str().unwrap_or("?"), info["model"].as_str().unwrap_or("?"), info["android"].as_str().unwrap_or("?"));
        let java = std::fs::read_to_string(self.files_dir.join("crash.txt")).unwrap_or_else(|_| "нет".into());
        out += &format!("\n=== Последний сбой Java ===\n{java}\n");
        for (title, file) in [("Последний сбой трансляции", "mirror-crash.txt"), ("Сбой Java в трансляции", "crash-mirror.txt")] {
            let text = std::fs::read_to_string(self.files_dir.join(file)).unwrap_or_else(|_| "нет".into());
            out += &format!("\n=== {title} ===\n{text}\n");
        }
        let package = self.package_name();
        // Одно подключение на всё: частые переподключения adbd отклоняет
        let Some(mut c) = self.adb_quiet() else {
            out += "\nРасширенный доступ недоступен — системные записи Android не получены\n";
            return out;
        };
        for tag in ["data_app_native_crash", "data_app_crash", "data_app_anr", "SYSTEM_TOMBSTONE"] {
            let text = c.shell(&format!("dumpsys dropbox --print {tag}"))
                .map_or_else(|e| format!("не удалось прочитать: {e}"), |t| own_crashes(&t, &package));
            out += &format!("\n=== {tag} ===\n{text}\n");
        }
        let text = c.shell("logcat -d -v time -t 5000")
            .map_or_else(|e| format!("не удалось прочитать: {e}"), |t| relevant_log(&t));
        out += &format!("\n=== logcat ===\n{text}\n");
        out
    }

    /// Android 10+ не даёт приложениям включать Wi-Fi, Android 13+ — Bluetooth:
    /// делаем это командой svc через расширенный доступ.
    pub(crate) fn adb_radio(&self, what: &str, on: bool) -> Result<(), String> {
        let cmd = match (what, on) {
            ("wifi", true) => "svc wifi enable",
            ("wifi", false) => "svc wifi disable",
            ("bluetooth", true) => "svc bluetooth enable 2>/dev/null || cmd bluetooth_manager enable",
            ("bluetooth", false) => "svc bluetooth disable 2>/dev/null || cmd bluetooth_manager disable",
            _ => return Err("неизвестный модуль".into()),
        };
        let name = if what == "wifi" { "Wi-Fi" } else { "Bluetooth" };
        let mut c = self
            .adb_quiet()
            .ok_or(format!("На этой версии Android {name} переключается только с расширенным доступом или в настройках ТВ"))?;
        c.shell(cmd).map_err(|e| e.to_string())?;
        Ok(())
    }
}

/// Из записей dropbox — последние три о нашем приложении (чужие сбои в отчёт не попадают).
fn own_crashes(text: &str, package: &str) -> String {
    let own: Vec<String> = text
        .split("========================================")
        .filter(|e| e.contains(package))
        .map(|e| e.trim().chars().take(12_000).collect())
        .collect();
    if own.is_empty() {
        return "нет".into();
    }
    own[own.len().saturating_sub(3)..].join("\n----\n")
}

/// Строки журнала, которые относятся к сбоям, декодеру и нехватке памяти.
fn relevant_log(text: &str) -> String {
    const MARKS: &[&str] = &[
        "AndroidRuntime", "DEBUG", "libc", "CrashLog", "MirrorPlayer", "lockflow", "tvhome", "MediaCodec", "ACodec", "OMX",
        "AudioTrack", "dalvikvm", "lowmemory", "mediaserver", "Surface",
    ];
    let lines: Vec<&str> = text.lines().filter(|l| MARKS.iter().any(|m| l.contains(m))).collect();
    lines[lines.len().saturating_sub(1500)..].join("\n")
}

/// Ответ pm install → понятная причина.
fn pm_error(out: &str) -> String {
    let code = out
        .split(|c: char| c == '[' || c == ']' || c == ':' || c.is_whitespace())
        .find(|w| w.starts_with("INSTALL_") || w.starts_with("DELETE_"))
        .unwrap_or_default();
    let reason = match code {
        "INSTALL_FAILED_INSUFFICIENT_STORAGE" => "на телевизоре не хватает места — удалите ненужные приложения или кэш",
        "INSTALL_FAILED_UPDATE_INCOMPATIBLE" | "INSTALL_PARSE_FAILED_INCONSISTENT_CERTIFICATES" | "INSTALL_FAILED_SHARED_USER_INCOMPATIBLE" =>
            "подпись не совпадает с установленной версией",
        "INSTALL_FAILED_VERSION_DOWNGRADE" => "эта версия старше установленной",
        "INSTALL_FAILED_OLDER_SDK" => "приложению нужна более новая версия Android",
        "INSTALL_FAILED_NO_MATCHING_ABIS" | "INSTALL_FAILED_CPU_ABI_INCOMPATIBLE" => "приложение собрано для другого процессора",
        "INSTALL_FAILED_INVALID_APK" | "INSTALL_PARSE_FAILED_NOT_APK" | "INSTALL_PARSE_FAILED_NO_CERTIFICATES" =>
            "файл повреждён или не подписан",
        "INSTALL_FAILED_DEXOPT" => "Android не смог подготовить код приложения (часто — мало места)",
        "INSTALL_FAILED_INVALID_URI" => "Android не смог прочитать файл",
        "INSTALL_FAILED_ALREADY_EXISTS" => "приложение уже установлено",
        _ => "",
    };
    if !reason.is_empty() {
        return format!("{reason} ({code})");
    }
    out.lines().map(str::trim).filter(|l| !l.is_empty()).last().unwrap_or("ошибка установки").to_string()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn crash_report_keeps_only_own_entries() {
        let sep = "========================================";
        let text = format!("Drop box\n{sep}\nProcess: com.bank.app\nsecret\n{sep}\nProcess: com.local.tvhome\nsignal 11\n");
        let own = own_crashes(&text, "com.local.tvhome");
        assert!(own.contains("signal 11") && !own.contains("secret"));
        assert_eq!(own_crashes("пусто", "com.local.tvhome"), "нет");
        assert_eq!(relevant_log("a\nE/AndroidRuntime: x\nb"), "E/AndroidRuntime: x");
    }

    #[test]
    fn pm_errors_are_explained() {
        assert!(pm_error("\tpkg: /data/local/tmp/x.apk\nFailure [INSTALL_FAILED_INSUFFICIENT_STORAGE]\n").contains("места"));
        assert!(pm_error("Failure [INSTALL_FAILED_UPDATE_INCOMPATIBLE: Package x signatures do not match]").contains("подпись"));
        assert_eq!(pm_error("Error: something odd\n"), "Error: something odd");
    }

    #[test]
    fn animation_modes() {
        assert_eq!(animations_mode("1.0"), "normal");
        assert_eq!(animations_mode("0.5"), "fast");
        assert_eq!(animations_mode("0"), "off");
        assert_eq!(animations_mode("garbage"), "normal");
    }
}
