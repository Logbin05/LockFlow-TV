//! HTTP-сервер веб-пульта и JSON-команды для Java-оболочки.
//!
//! Правило блокировок: мьютексы ядра никогда не удерживаются во время
//! `platform.call` — Java может в этот момент ждать главный поток, который
//! сам вызывает ядро через JNI.

use crate::config::{self, Config, Device};
use crate::imaging;
use crate::layout::{self, App};
use crate::mirror::Mirror;
use crate::platform::Platform;
use crate::util::{self, log, now_ms};
use crate::security::{self, FinishError, Pairing, StartError};
use crate::{tls, ws};
use serde_json::{json, Value};
use std::io::{Cursor, Read};
use std::net::{IpAddr, Ipv4Addr};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU16, Ordering};
use std::sync::{Arc, Mutex, MutexGuard};
use std::time::{Duration, Instant};
use tiny_http::{Header, Method, Request, Response, Server, StatusCode};

const INDEX_HTML: &str = include_str!("../web/index.html");
const VERSION: &str = env!("CARGO_PKG_VERSION");
const MAX_JSON: u64 = 256 * 1024;
const MAX_APK: u64 = 2 * 1024 * 1024 * 1024;
const MAX_IMAGE: u64 = 30 * 1024 * 1024;
const MAX_DEVICES: usize = 20;

pub const KEYS: &[&str] = &[
    "up", "down", "left", "right", "ok", "back", "home", "menu", "playpause", "next", "prev",
    "stop", "volup", "voldown", "mute",
];
const APP_ACTIONS: &[&str] = &["info", "uninstall", "stop"];

type Resp = Response<Cursor<Vec<u8>>>;

pub struct Core {
    pub(crate) platform: Box<dyn Platform>,
    pub(crate) files_dir: PathBuf,
    icons_dir: PathBuf,
    upload_dir: PathBuf,
    config_path: PathBuf,
    pub(crate) config: Mutex<Config>,
    apps: Mutex<Vec<App>>,
    pairing: Mutex<Pairing>,
    /// Когда последний раз записали в журнал запрос извне — чтобы не засорять его.
    last_block_log: Mutex<Option<Instant>>,
    port: AtomicU16,
    tls_port: AtomicU16,
    ca_pem: Mutex<String>,
    /// Загруженное и проверенное обновление, ждущее подтверждения в браузере.
    pending_update: Mutex<Option<PathBuf>>,
    pub(crate) mirror: Mirror,
    pub(crate) adb_key: Mutex<Option<rsa::RsaPrivateKey>>,
    /// Процесс ввода на ТВ (клавиши и касания без специальных возможностей).
    pub(crate) input: Mutex<Option<crate::adb::Stream>>,
    /// TLS-настройки и найденный порт беспроводной отладки (Android 11+).
    pub(crate) adb_tls: Mutex<Option<Arc<rustls::ClientConfig>>>,
    pub(crate) adb_tls_port: Mutex<Option<u16>>,
    /// Служба отладки зависла: до этого момента не пробуем, чтобы пульт не ждал её.
    pub(crate) adb_stuck_until: Mutex<Option<Instant>>,
}

fn lock<T>(m: &Mutex<T>) -> MutexGuard<'_, T> {
    m.lock().unwrap_or_else(|e| e.into_inner())
}

impl Core {
    pub fn new(platform: Box<dyn Platform>, files_dir: PathBuf, icons_dir: PathBuf, upload_dir: PathBuf) -> Arc<Core> {
        for dir in [&files_dir, &icons_dir, &upload_dir] {
            let _ = std::fs::create_dir_all(dir);
        }
        make_dir_traversable(&upload_dir);
        let config_path = files_dir.join("config.json");
        let (config, migrated) = Config::load(&config_path);
        if migrated {
            // Открытые токены из старой версии сразу заменяем хешами на диске
            if let Err(e) = config.save(&config_path) {
                log(&format!("не удалось сохранить настройки: {e}"));
            }
        }
        Arc::new(Core {
            platform,
            files_dir,
            icons_dir,
            upload_dir,
            config_path,
            config: Mutex::new(config),
            apps: Mutex::new(layout::builtin_apps()),
            pairing: Mutex::new(Pairing::default()),
            last_block_log: Mutex::new(None),
            port: AtomicU16::new(0),
            tls_port: AtomicU16::new(0),
            ca_pem: Mutex::new(String::new()),
            pending_update: Mutex::new(None),
            mirror: Mirror::default(),
            adb_key: Mutex::new(None),
            input: Mutex::new(None),
            adb_tls: Mutex::new(None),
            adb_tls_port: Mutex::new(None),
            adb_stuck_until: Mutex::new(None),
        })
    }

    pub fn port(&self) -> u16 {
        self.port.load(Ordering::SeqCst)
    }

    pub fn start_server(self: &Arc<Self>) -> Result<u16, String> {
        let mut last_err = String::from("нет свободного порта");
        for port in 8080..8100 {
            let server = match Server::http(("0.0.0.0", port)) {
                Ok(s) => s,
                Err(e) => {
                    last_err = e.to_string();
                    continue;
                }
            };
            self.port.store(port, Ordering::SeqCst);
            let core = Arc::clone(self);
            std::thread::Builder::new()
                .name("tv-http".into())
                .spawn(move || {
                    for req in server.incoming_requests() {
                        let core = Arc::clone(&core);
                        let _ = std::thread::Builder::new()
                            .name("tv-req".into())
                            .spawn(move || core.handle(req));
                    }
                })
                .map_err(|e| e.to_string())?;
            log(&format!("веб-пульт слушает порт {port}"));
            // HTTPS нужен только для трансляции экрана; без него остальное работает
            match tls::start(&self.files_dir, port) {
                Ok(t) => {
                    self.tls_port.store(t.port, Ordering::SeqCst);
                    *lock(&self.ca_pem) = t.ca_pem;
                }
                Err(e) => log(&format!("HTTPS не запустился: {e}")),
            }
            return Ok(port);
        }
        Err(last_err)
    }

    // ---------- JSON-команды для Java ----------

    pub fn command(&self, name: &str, args: &str) -> String {
        let args: Value = serde_json::from_str(args).unwrap_or(Value::Null);
        let result = match name {
            "setApps" => self.set_apps(&args).map(|_| self.layout_json()),
            "layout" => Ok(self.layout_json()),
            "layoutOp" => self.layout_op(&args).map(|_| self.layout_json()),
            "getConfig" => Ok(self.config_json()),
            "setConfig" => self.set_config(&args).map(|_| self.config_json()),
            "wallpapers" => Ok(imaging::presets_json()),
            "accents" => Ok(config::accents_json()),
            "devices" => Ok(self.devices_json("")),
            "revokeDevice" => self
                .revoke_device(args["id"].as_str().unwrap_or_default(), "ТВ")
                .map(|_| self.devices_json("")),
            "revokeAll" => {
                self.revoke_all_except("", "ТВ");
                Ok(self.devices_json(""))
            }
            "mirrorSend" => self.mirror.send(&args).map(|_| json!({"ok": true})),
            "openPairing" => self.open_pairing("ТВ", "пульт телевизора"),
            "closePairing" => {
                lock(&self.pairing).close();
                Ok(json!({"ok": true}))
            }
            "security" => Ok(self.security_json()),
            "adbStatus" => Ok(self.adb_status()),
            "adbEnable" => self.adb_enable(),
            "adbSettings" => self.adb_settings(),
            "adbApply" => self.adb_apply(&args),
            "adbInput" => self.adb_input(&args),
            "adbEnsureService" => Ok(self.adb_ensure_service()),
            "inputWarmup" => {
                self.input_warmup();
                Ok(json!({ "ok": true }))
            }
            _ => Err(format!("неизвестная команда {name}")),
        };
        match result {
            Ok(v) => v.to_string(),
            Err(e) => json!({ "error": e }).to_string(),
        }
    }

    fn adb_trusted_flag(&self) -> bool {
        lock(&self.config).adb_trusted
    }

    pub(crate) fn save_config(&self, cfg: &Config) {
        self.save(cfg);
    }

    fn save(&self, cfg: &Config) {
        if let Err(e) = cfg.save(&self.config_path) {
            log(&format!("не удалось сохранить настройки: {e}"));
        }
    }

    pub(crate) fn notify(&self, kind: &str, mut data: Value) {
        data["type"] = json!(kind);
        if let Err(e) = self.platform.call("event", data) {
            log(&format!("событие {kind} не доставлено: {e}"));
        }
    }

    fn set_apps(&self, args: &Value) -> Result<(), String> {
        let list: Vec<App> = serde_json::from_value(args.clone()).map_err(|e| e.to_string())?;
        let mut apps: Vec<App> = list
            .into_iter()
            .filter(|a| !a.id.is_empty() && !a.id.starts_with("launcher:"))
            .collect();
        apps.extend(layout::builtin_apps());
        for a in apps.iter_mut() {
            a.icon = format!("/icons/{}", util::icon_file_name(&a.id));
        }
        {
            let mut cfg = lock(&self.config);
            if layout::seed_favorites(&mut cfg, &apps) {
                self.save(&cfg);
            }
        }
        *lock(&self.apps) = apps;
        Ok(())
    }

    fn layout_json(&self) -> Value {
        let cfg = lock(&self.config).clone();
        let apps = lock(&self.apps).clone();
        serde_json::to_value(layout::arrange(&apps, &cfg)).unwrap_or(Value::Null)
    }

    fn layout_op(&self, op: &Value) -> Result<(), String> {
        let apps = lock(&self.apps).clone();
        let mut cfg = lock(&self.config);
        let mut next = cfg.clone();
        layout::apply_op(&mut next, &apps, op)?;
        *cfg = next;
        self.save(&cfg);
        Ok(())
    }

    fn wallpaper_path(&self) -> PathBuf {
        self.files_dir.join("wallpaper.img")
    }

    fn set_config(&self, patch: &Value) -> Result<(), String> {
        let custom_exists = self.wallpaper_path().exists();
        let mut cfg = lock(&self.config);
        let mut next = cfg.clone();
        next.apply_patch(patch, custom_exists)?;
        *cfg = next;
        self.save(&cfg);
        Ok(())
    }

    fn config_json(&self) -> Value {
        let mut v = lock(&self.config).public();
        v["port"] = json!(self.port());
        v["tls_port"] = json!(self.tls_port.load(Ordering::SeqCst));
        v
    }

    pub(crate) fn device_name(&self, id: &str) -> String {
        let cfg = lock(&self.config);
        cfg.devices
            .iter()
            .find(|d| d.id == id)
            .map(|d| d.name.clone())
            .unwrap_or_else(|| "Компьютер".into())
    }

    fn devices_json(&self, current: &str) -> Value {
        let cfg = lock(&self.config);
        Value::Array(
            cfg.devices
                .iter()
                .map(|d| {
                    json!({
                        "id": d.id, "name": d.name, "created": d.created,
                        "last_seen": d.last_seen, "last_ip": d.last_ip, "current": d.id == current,
                    })
                })
                .collect(),
        )
    }

    fn revoke_device(&self, id: &str, by: &str) -> Result<(), String> {
        let mut cfg = lock(&self.config);
        let Some(pos) = cfg.devices.iter().position(|d| d.id == id) else {
            return Err("Устройство не найдено".into());
        };
        let removed = cfg.devices.remove(pos);
        cfg.log_event("revoked", &removed.last_ip, &format!("«{}» отключено ({by})", removed.name));
        self.save(&cfg);
        Ok(())
    }

    /// Отключить все устройства, кроме указанного (пустой id — все).
    fn revoke_all_except(&self, keep: &str, by: &str) -> usize {
        let mut cfg = lock(&self.config);
        let before = cfg.devices.len();
        cfg.devices.retain(|d| d.id == keep);
        let removed = before - cfg.devices.len();
        cfg.log_event("revoked", "", &format!("отключено устройств: {removed} ({by})"));
        self.save(&cfg);
        drop(cfg);
        lock(&self.pairing).close();
        removed
    }

    fn open_pairing(&self, by: &str, ip: &str) -> Result<Value, String> {
        let ttl = lock(&self.pairing).open(Instant::now()).map_err(|e| match e {
            StartError::Locked(s) => format!("Подключение заблокировано ещё на {} мин. из-за неверных кодов", s.div_ceil(60)),
            StartError::Closed => "Подключение закрыто".into(),
        })?;
        {
            let mut cfg = lock(&self.config);
            cfg.log_event("window", ip, &format!("окно подключения открыто ({by})"));
            self.save(&cfg);
        }
        self.notify("pairWindow", json!({ "open": true, "ttl": ttl }));
        Ok(json!({ "ok": true, "ttl": ttl }))
    }

    fn security_json(&self) -> Value {
        let now = Instant::now();
        let no_devices = lock(&self.config).devices.is_empty();
        let p = lock(&self.pairing);
        let pairing = json!({
            "open": p.is_open(now, no_devices),
            "first_device": no_devices,
            "window_left": p.window_left(now),
            "locked_for": p.locked_for(now).unwrap_or(0),
        });
        drop(p);
        let cfg = lock(&self.config);
        let events: Vec<_> = cfg.security_log.iter().rev().cloned().collect();
        json!({ "pairing": pairing, "events": events })
    }

    /// Запрос извне домашней сети отклоняется; в журнал — не чаще раза в минуту.
    fn log_blocked(&self, ip: IpAddr, why: &str) {
        let mut last = lock(&self.last_block_log);
        if last.map_or(true, |t| t.elapsed() > Duration::from_secs(60)) {
            *last = Some(Instant::now());
            drop(last);
            let mut cfg = lock(&self.config);
            cfg.log_event("blocked", &ip.to_string(), why);
            self.save(&cfg);
        }
    }

    // ---------- HTTP ----------

    fn handle(&self, mut req: Request) {
        let ip = client_ip(&req);
        if let Err(resp) = self.check_request(&req, ip) {
            let _ = req.respond(resp);
            return;
        }
        if req.url().split('?').next() == Some("/api/mirror/ws") {
            self.mirror_upgrade(req, ip);
            return;
        }
        let resp = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| self.route(&mut req, ip)))
            .unwrap_or_else(|_| error(500, "Внутренняя ошибка"));
        let _ = req.respond(resp);
    }

    /// Проверки до любой обработки: только домашняя сеть, только адрес ТВ,
    /// изменяющие запросы и WebSocket — только со страниц самого ТВ.
    fn check_request(&self, req: &Request, ip: IpAddr) -> Result<(), Resp> {
        if !security::is_local(ip) {
            self.log_blocked(ip, "запрос не из домашней сети");
            return Err(error(403, "Доступ только из домашней сети"));
        }
        let host = header_value(req, "Host").unwrap_or_default();
        if !security::host_allowed(&host) {
            self.log_blocked(ip, &format!("чужой адрес в запросе: {host}"));
            return Err(error(403, "Откройте пульт по IP-адресу телевизора"));
        }
        let changes_state = *req.method() != Method::Get || req.url().starts_with("/api/mirror/ws");
        if changes_state && !security::origin_allowed(header_value(req, "Origin").as_deref(), &host) {
            self.log_blocked(ip, "запрос со стороннего сайта");
            return Err(error(403, "Запрос со стороннего сайта отклонён"));
        }
        Ok(())
    }

    fn route(&self, req: &mut Request, ip: IpAddr) -> Resp {
        use Method::*;
        let method = req.method().clone();
        let url = req.url().to_string();
        let path = url.split('?').next().unwrap_or("/");

        match (&method, path) {
            (Get, "/") | (Get, "/index.html") => {
                return respond(200, "text/html; charset=utf-8", INDEX_HTML.as_bytes().to_vec())
            }
            (Get, "/api/status") => {
                let cfg = lock(&self.config).public();
                let authorized = self.authorize(req, ip).is_some();
                let pairing = self.security_json()["pairing"].take();
                return ok_json(&json!({
                    "name": cfg["tv_name"], "accent": cfg["accent"], "version": VERSION,
                    "tls_port": self.tls_port.load(Ordering::SeqCst),
                    "authorized": authorized,
                    "pairing_open": pairing["open"], "locked_for": pairing["locked_for"],
                }));
            }
            (Get, "/api/tls/ca.crt") => {
                let pem = lock(&self.ca_pem).clone();
                if pem.is_empty() {
                    return error(404, "HTTPS недоступен");
                }
                return respond(200, "application/x-x509-ca-cert", pem.into_bytes()).with_header(header(
                    "Content-Disposition",
                    "attachment; filename=\"tv-launcher-ca.crt\"",
                ));
            }
            (Post, "/api/pair/start") => return self.pair_start(ip),
            (Post, "/api/pair/finish") => return self.pair_finish(req, ip),
            _ => {}
        }

        let device = match self.authorize(req, ip) {
            Some(d) => d,
            None => return error(401, "Нужно подключиться к телевизору"),
        };

        if method == Get {
            if let Some(name) = path.strip_prefix("/icons/") {
                return self.icon(name);
            }
            if path == "/api/wallpaper/custom" {
                return self.custom_wallpaper();
            }
            if path == "/api/crashlog" {
                return respond(200, "text/plain; charset=utf-8", self.crash_report().into_bytes())
                    .with_header(header("Cache-Control", "no-store"));
            }
            if path == "/api/screen" {
                // С расширенным доступом — настоящий снимок любого приложения
                if let Some(png) = self.adb_screenshot() {
                    return respond(200, "image/png", png).with_header(header("Cache-Control", "no-store"));
                }
                return match self.platform.call("screenshot", json!({})) {
                    Ok(v) => match std::fs::read(v["path"].as_str().unwrap_or_default()) {
                        Ok(data) => respond(200, "image/jpeg", data).with_header(header("Cache-Control", "no-store")),
                        Err(e) => error(500, &format!("Не удалось прочитать снимок: {e}")),
                    },
                    Err(e) => error(409, &e),
                };
            }
        }

        let result: Result<Value, String> = match (&method, path) {
            (Get, "/api/state") => Ok(self.state_json(&device)),
            (Get, "/api/meta") => Ok(json!({
                "presets": imaging::presets_json(),
                "accents": config::accents_json(),
                "version": VERSION,
            })),
            (Get, "/api/apps") => Ok(self.layout_json()),
            (Get, "/api/info") => self.platform.call("getInfo", json!({})),
            (Get, "/api/devices") => Ok(self.devices_json(&device)),
            (Post, "/api/apps/launch") => self.body(req).and_then(|b| {
                let id = str_arg(&b, "id")?;
                self.platform.call("launch", json!({ "id": id }))
            }),
            (Post, "/api/apps/action") => self.body(req).and_then(|b| {
                let id = str_arg(&b, "id")?;
                let action = one_of(&b, "action", APP_ACTIONS)?;
                if action == "stop" {
                    let package = id.split('/').next().unwrap_or_default();
                    if let Some(r) = self.adb_force_stop(package) {
                        return r.map(|_| json!({ "ok": true, "forced": true }));
                    }
                }
                self.platform.call("appAction", json!({ "id": id, "action": action }))
            }),
            (Get, "/api/adb") => Ok(self.adb_status()),
            (Post, "/api/adb/enable") => self.adb_enable(),
            (Post, "/api/adb/pair") => self.body(req).and_then(|b| {
                let code = b["code"].as_str().unwrap_or_default().trim().to_string();
                let port = b["port"].as_u64().and_then(|p| u16::try_from(p).ok()).filter(|p| *p >= 1024);
                self.adb_pair(&code, port)
            }),
            (Get, "/api/adb/settings") => self.adb_settings(),
            (Post, "/api/adb/settings") => self.body(req).and_then(|b| self.adb_apply(&b)),
            (Get, "/api/screens") => self.platform.call("screens", json!({})),
            (Get, "/api/mirror/caps") => self.platform.call("mirrorCaps", json!({})),
            (Post, "/api/mouse") => self.body(req).and_then(|b| {
                let action = one_of(&b, "action", &["on", "off", "move", "click", "scroll"])?;
                let num = |k: &str| b[k].as_i64().unwrap_or(0).clamp(-2000, 2000);
                self.platform.call("mouse", json!({ "action": action, "dx": num("dx"), "dy": num("dy") }))
            }),
            (Post, "/api/layout") => self.body(req).and_then(|b| {
                self.layout_op(&b)?;
                self.notify("layout", json!({}));
                Ok(self.layout_json())
            }),
            (Post, "/api/config") => self.body(req).and_then(|b| {
                self.set_config(&b)?;
                self.notify("config", json!({}));
                Ok(self.config_json())
            }),
            (Post, "/api/key") => self.body(req).and_then(|b| {
                let key = one_of(&b, "key", KEYS)?;
                // Настоящее нажатие через расширенный доступ — работает в любом приложении
                match self.input_key(&key) {
                    Some(Ok(())) => Ok(json!({ "ok": true })),
                    _ => self.platform.call("key", json!({ "key": key })),
                }
            }),
            (Post, "/api/text") => self.body(req).and_then(|b| {
                let text = b["text"].as_str().unwrap_or_default();
                if text.is_empty() || text.chars().count() > 2000 {
                    return Err("Текст: от 1 до 2000 символов".into());
                }
                let replace = b["replace"].as_bool().unwrap_or(false);
                // Через буфер обмена и Ctrl+V — любой язык, без специальных возможностей
                if lock(&self.config).adb_trusted
                    && self.platform.call("setClipboard", json!({ "text": text })).is_ok()
                    && self.input_paste(replace).is_ok()
                {
                    return Ok(json!({ "ok": true }));
                }
                self.platform.call("text", json!({ "text": text, "replace": replace }))
            }),
            (Post, "/api/system") => self.body(req).and_then(|b| {
                let args = validate_system(&b)?;
                match self.platform.call("setSystem", args.clone()) {
                    // Новые Android не дают приложениям переключать Wi-Fi/Bluetooth — через ADB
                    Err(e) if e.starts_with("NEED_ADB:") => {
                        let what = e.trim_start_matches("NEED_ADB:").to_string();
                        self.adb_radio(&what, args[&what].as_bool().unwrap_or(false))?;
                        std::thread::sleep(std::time::Duration::from_millis(400));
                        self.platform.call("getState", json!({}))
                    }
                    r => r,
                }
            }),
            (Post, "/api/open") => self.body(req).and_then(|b| {
                let screen = str_arg(&b, "screen")?;
                if !screen_key_valid(&screen) {
                    return Err("Недопустимый раздел".into());
                }
                self.platform.call("open", json!({ "screen": screen }))
            }),
            (Post, "/api/install") => self.install(req),
            (Post, "/api/update") => self.upload_update(req),
            (Post, "/api/update/confirm") => self.confirm_update(),
            (Post, "/api/wallpaper") => self.upload_wallpaper(req),
            (Delete, "/api/wallpaper") => self.delete_wallpaper(),
            (Post, "/api/devices/revoke") => self.body(req).and_then(|b| {
                self.revoke_device(&str_arg(&b, "id")?, &self.device_name(&device))?;
                Ok(self.devices_json(&device))
            }),
            (Post, "/api/devices/revoke-others") => {
                self.revoke_all_except(&device, &self.device_name(&device));
                Ok(self.devices_json(&device))
            }
            (Get, "/api/security") => Ok(self.security_json()),
            (Post, "/api/pairing/open") => self.open_pairing(&self.device_name(&device), &ip.to_string()),
            (Post, "/api/pairing/close") => {
                lock(&self.pairing).close();
                self.notify("pairWindow", json!({ "open": false }));
                Ok(self.security_json())
            }
            _ => return error(404, "Не найдено"),
        };
        match result {
            Ok(v) => ok_json(&v),
            Err(e) => error(400, &e),
        }
    }

    fn mirror_upgrade(&self, req: Request, ip: IpAddr) {
        let Some(device) = self.authorize(&req, ip) else {
            let _ = req.respond(error(401, "Нужно подключиться к телевизору"));
            return;
        };
        let key = header_value(&req, "Sec-WebSocket-Key");
        let is_ws = header_value(&req, "Upgrade").map_or(false, |u| u.eq_ignore_ascii_case("websocket"));
        let Some(key) = key.filter(|_| is_ws) else {
            let _ = req.respond(error(400, "Ожидалось WebSocket-подключение"));
            return;
        };
        let response = Response::empty(StatusCode(101))
            .with_header(header("Sec-WebSocket-Accept", &ws::accept_key(&key)));
        let stream = req.upgrade("websocket", response);
        self.mirror_session(ws::WebSocket::new(stream), &device);
    }

    fn body(&self, req: &mut Request) -> Result<Value, String> {
        let mut s = String::new();
        req.as_reader()
            .take(MAX_JSON)
            .read_to_string(&mut s)
            .map_err(|e| e.to_string())?;
        if s.trim().is_empty() {
            return Ok(json!({}));
        }
        serde_json::from_str(&s).map_err(|_| "Некорректный JSON".to_string())
    }

    /// id подключённого устройства по токену из cookie (в настройках — только хеш).
    fn authorize(&self, req: &Request, ip: IpAddr) -> Option<String> {
        let hash = security::hash_token(&token_from(req)?);
        let mut cfg = lock(&self.config);
        let device = cfg.devices.iter_mut().find(|d| !d.token_hash.is_empty() && d.token_hash == hash)?;
        device.last_seen = now_ms();
        device.last_ip = ip.to_string();
        Some(device.id.clone())
    }

    fn state_json(&self, device: &str) -> Value {
        let config = self.config_json();
        let tv = self
            .platform
            .call("getState", json!({}))
            .unwrap_or_else(|e| json!({ "error": e }));
        json!({ "config": config, "tv": tv, "device": device })
    }

    fn pair_start(&self, ip: IpAddr) -> Resp {
        let no_devices = lock(&self.config).devices.is_empty();
        let started = lock(&self.pairing).start(Instant::now(), no_devices, || util::random_digits(security::CODE_DIGITS));
        let (code, ttl) = match started {
            Ok(v) => v,
            Err(StartError::Closed) => {
                return respond(403, "application/json; charset=utf-8", json!({
                    "error": "Подключение новых устройств закрыто",
                    "reason": "closed",
                }).to_string().into_bytes());
            }
            Err(StartError::Locked(s)) => {
                return respond(429, "application/json; charset=utf-8", json!({
                    "error": format!("Слишком много неверных кодов. Подключение закрыто ещё на {} мин.", s.div_ceil(60)),
                    "reason": "locked",
                }).to_string().into_bytes());
            }
        };
        {
            let mut cfg = lock(&self.config);
            cfg.log_event("code", &ip.to_string(), "запрошен код подключения");
            self.save(&cfg);
        }
        match self.platform.call("showPairCode", json!({ "code": code, "ttl": ttl })) {
            Ok(_) => ok_json(&json!({ "ok": true, "ttl": ttl, "digits": security::CODE_DIGITS })),
            Err(e) => error(500, &e),
        }
    }

    fn pair_finish(&self, req: &mut Request, ip: IpAddr) -> Resp {
        let body = match self.body(req) {
            Ok(b) => b,
            Err(e) => return error(400, &e),
        };
        let code = body["code"].as_str().unwrap_or_default().to_string();
        let name = clean_device_name(body["name"].as_str().unwrap_or_default());
        let result = lock(&self.pairing).finish(Instant::now(), &code);
        let ip_text = ip.to_string();
        if let Err(e) = result {
            let (status, msg) = match e {
                FinishError::NoCode => (410, "Код устарел. Запросите новый".to_string()),
                FinishError::Locked(s) => (429, format!("Подключение закрыто ещё на {} мин.", s.div_ceil(60))),
                FinishError::Wrong { left } => (403, format!("Неверный код. Осталось попыток: {left}")),
                FinishError::Burned { locked } => {
                    {
                        let mut cfg = lock(&self.config);
                        cfg.log_event("failed", &ip_text, &format!("три неверных кода от «{name}»"));
                        if locked {
                            cfg.log_event("locked", &ip_text, "подключение заблокировано на 10 минут");
                        }
                        self.save(&cfg);
                    }
                    self.notify("pairCancel", json!({}));
                    if locked {
                        self.notify("toast", json!({
                            "text": "Подозрительные попытки подключения",
                            "detail": format!("С адреса {ip_text} много раз ввели неверный код. Подключение закрыто на 10 минут"),
                        }));
                        (429, "Слишком много неверных кодов. Подключение закрыто на 10 минут".to_string())
                    } else {
                        (429, "Код сброшен после трёх ошибок. Запросите новый".to_string())
                    }
                }
            };
            return error(status, &msg);
        }

        let now = now_ms();
        let token = util::random_hex(32);
        let device = Device {
            id: util::random_hex(4),
            name: name.clone(),
            token_hash: security::hash_token(&token),
            token: String::new(),
            created: now,
            last_seen: now,
            last_ip: ip_text.clone(),
        };
        {
            let mut cfg = lock(&self.config);
            cfg.devices.push(device);
            while cfg.devices.len() > MAX_DEVICES {
                cfg.devices.remove(0);
            }
            cfg.log_event("paired", &ip_text, &format!("подключено «{name}»"));
            self.save(&cfg);
        }
        self.notify("pairDone", json!({ "name": name }));
        ok_json(&json!({ "ok": true })).with_header(header(
            "Set-Cookie",
            &format!("tvtoken={token}; Path=/; Max-Age=315360000; SameSite=Strict; HttpOnly"),
        ))
    }

    fn install(&self, req: &mut Request) -> Result<Value, String> {
        let name = header_value(req, "X-File-Name")
            .map(|s| util::percent_decode(&s))
            .unwrap_or_else(|| "app.apk".into());
        // Предыдущие загрузки больше не нужны — не копим гигабайты на ТВ
        self.remove_uploads("upload-");
        let dest = self.upload_dir.join(format!("upload-{}.apk", util::random_hex(4)));
        let size = save_upload(req, &dest, MAX_APK)?;
        if !read_head(&dest, 4).starts_with(b"PK\x03\x04") {
            let _ = std::fs::remove_file(&dest);
            return Err("Это не APK-файл".into());
        }
        make_world_readable(&dest);
        log(&format!("получен {name}, {size} байт"));
        let path = dest.to_string_lossy().to_string();
        // С расширенным доступом — без окна подтверждения
        if let Some(r) = self.adb_install(&path) {
            let _ = std::fs::remove_file(&dest);
            return match r {
                Ok(()) => {
                    self.notify("toast", json!({ "text": format!("Установлено: {name}"), "detail": "" }));
                    Ok(json!({ "ok": true, "name": name, "size": size, "silent": true }))
                }
                Err(e) => Err(format!("Android не установил приложение: {e}")),
            };
        }
        self.platform.call("install", json!({ "path": path, "name": name }))?;
        Ok(json!({ "ok": true, "name": name, "size": size }))
    }

    fn remove_uploads(&self, prefix: &str) {
        if let Ok(entries) = std::fs::read_dir(&self.upload_dir) {
            for e in entries.flatten() {
                let name = e.file_name().to_string_lossy().into_owned();
                if name.starts_with(prefix) && name.ends_with(".apk") {
                    let _ = std::fs::remove_file(e.path());
                }
            }
        }
    }

    /// Шаг 1: принять APK, убедиться, что это LockFlow-TV, которую Android
    /// согласится поставить поверх текущей, и показать версии в браузере.
    fn upload_update(&self, req: &mut Request) -> Result<Value, String> {
        *lock(&self.pending_update) = None;
        self.remove_uploads("update-");
        let dest = self.upload_dir.join(format!("update-{}.apk", util::random_hex(4)));
        save_upload(req, &dest, MAX_APK)?;
        let discard = |e: String| {
            let _ = std::fs::remove_file(&dest);
            e
        };
        if !read_head(&dest, 4).starts_with(b"PK\x03\x04") {
            return Err(discard("Это не APK-файл".into()));
        }
        make_world_readable(&dest);
        let info = self
            .platform
            .call("inspectApk", json!({ "path": dest.to_string_lossy() }))
            .map_err(discard)?;
        check_update(&info).map_err(discard)?;
        *lock(&self.pending_update) = Some(dest);
        Ok(info)
    }

    /// Шаг 2: открыть установщик Android — подтверждение кнопкой на пульте.
    fn confirm_update(&self) -> Result<Value, String> {
        let path = lock(&self.pending_update)
            .take()
            .filter(|p| p.exists())
            .ok_or("Сначала загрузите файл обновления")?;
        log(&format!("обновление LockFlow-TV из {}", path.display()));
        let text = path.to_string_lossy().to_string();
        let mut silent_error = None;
        if self.adb_trusted_flag() {
            // Тихая установка: при успехе Android перезапустит LockFlow-TV прямо во время
            // этого запроса — браузер увидит разрыв связи и дождётся новой версии
            self.notify("toast", json!({ "text": "Обновление LockFlow-TV", "detail": "Устанавливается, лаунчер перезапустится сам" }));
            match self.adb_install(&text) {
                Some(Ok(())) => return Ok(json!({ "ok": true, "silent": true })),
                Some(Err(e)) => {
                    log(&format!("тихое обновление не удалось: {e}"));
                    {
                        let mut cfg = lock(&self.config);
                        cfg.log_event("update", "", &format!("Обновление не установилось: {e}"));
                        self.save(&cfg);
                    }
                    self.notify("toast", json!({ "text": "Обновление не установилось", "detail": e.clone() }));
                    silent_error = Some(e);
                }
                None => {}
            }
        }
        self.platform.call("install", json!({ "path": text, "name": "LockFlow-TV", "update": true }))?;
        Ok(json!({ "ok": true, "silent_error": silent_error }))
    }

    fn upload_wallpaper(&self, req: &mut Request) -> Result<Value, String> {
        let tmp = self.files_dir.join("wallpaper.tmp");
        save_upload(req, &tmp, MAX_IMAGE)?;
        if image_type(&read_head(&tmp, 12)).is_none() {
            let _ = std::fs::remove_file(&tmp);
            return Err("Поддерживаются JPEG, PNG и WebP".into());
        }
        std::fs::rename(&tmp, self.wallpaper_path()).map_err(|e| e.to_string())?;
        {
            let mut cfg = lock(&self.config);
            cfg.wallpaper = "custom".into();
            cfg.wallpaper_rev += 1;
            self.save(&cfg);
        }
        self.notify("config", json!({}));
        Ok(self.config_json())
    }

    fn delete_wallpaper(&self) -> Result<Value, String> {
        let _ = std::fs::remove_file(self.wallpaper_path());
        {
            let mut cfg = lock(&self.config);
            if cfg.wallpaper == "custom" {
                cfg.wallpaper = imaging::PRESETS[0].id.into();
            }
            cfg.wallpaper_rev += 1;
            self.save(&cfg);
        }
        self.notify("config", json!({}));
        Ok(self.config_json())
    }

    fn custom_wallpaper(&self) -> Resp {
        match std::fs::read(self.wallpaper_path()) {
            Ok(data) => {
                let ctype = image_type(&data).unwrap_or("application/octet-stream");
                respond(200, ctype, data)
            }
            Err(_) => error(404, "Своих обоев нет"),
        }
    }

    fn icon(&self, name: &str) -> Resp {
        let safe = !name.starts_with('.')
            && name.chars().all(|c| c.is_ascii_alphanumeric() || "._-".contains(c));
        if !safe {
            return error(400, "Некорректное имя");
        }
        match std::fs::read(self.icons_dir.join(name)) {
            Ok(data) => respond(200, "image/png", data).with_header(header("Cache-Control", "max-age=300")),
            Err(_) => error(404, "Нет иконки"),
        }
    }
}

// ---------- помощники ----------

fn header(k: &str, v: &str) -> Header {
    Header::from_bytes(k.as_bytes(), v.as_bytes())
        .unwrap_or_else(|_| Header::from_bytes(&b"X-Bad-Header"[..], &b"1"[..]).expect("static header"))
}

fn respond(status: u16, ctype: &str, data: Vec<u8>) -> Resp {
    Response::from_data(data)
        .with_status_code(StatusCode(status))
        .with_header(header("Content-Type", ctype))
}

fn ok_json(v: &Value) -> Resp {
    respond(200, "application/json; charset=utf-8", v.to_string().into_bytes())
        .with_header(header("Cache-Control", "no-store"))
}

fn error(status: u16, msg: &str) -> Resp {
    respond(status, "application/json; charset=utf-8", json!({ "error": msg }).to_string().into_bytes())
}

fn client_ip(req: &Request) -> IpAddr {
    let addr = req.remote_addr().copied();
    let ip = addr.map_or(IpAddr::V4(Ipv4Addr::LOCALHOST), |a| a.ip());
    if ip.is_loopback() {
        if let Some(real) = addr.and_then(|a| tls::client_for_port(a.port())) {
            return real;
        }
    }
    ip
}

fn header_value(req: &Request, name: &str) -> Option<String> {
    req.headers()
        .iter()
        .find(|h| h.field.as_str().as_str().eq_ignore_ascii_case(name))
        .map(|h| h.value.as_str().to_string())
}

fn token_from(req: &Request) -> Option<String> {
    if let Some(t) = header_value(req, "X-TV-Token") {
        return Some(t);
    }
    let cookies = header_value(req, "Cookie")?;
    cookies
        .split(';')
        .filter_map(|c| c.trim().strip_prefix("tvtoken="))
        .map(str::to_string)
        .next()
}

/// Раздел настроек: известный ключ (`wifi_display`) или экран системных настроек (`cmp:…`).
fn screen_key_valid(key: &str) -> bool {
    if let Some(cls) = key.strip_prefix("cmp:") {
        return !cls.is_empty() && cls.len() < 200 && cls.chars().all(|c| c.is_ascii_alphanumeric() || "._$".contains(c));
    }
    (2..=32).contains(&key.len()) && key.chars().all(|c| c.is_ascii_lowercase() || c == '_')
}

fn str_arg(b: &Value, key: &str) -> Result<String, String> {
    b[key]
        .as_str()
        .filter(|s| !s.is_empty())
        .map(str::to_string)
        .ok_or(format!("Не указан параметр {key}"))
}

fn one_of(b: &Value, key: &str, allowed: &[&str]) -> Result<String, String> {
    let v = str_arg(b, key)?;
    if allowed.contains(&v.as_str()) {
        Ok(v)
    } else {
        Err(format!("Недопустимое значение {key}: {v}"))
    }
}

fn validate_system(b: &Value) -> Result<Value, String> {
    let obj = b.as_object().ok_or("Ожидался объект")?;
    let mut out = serde_json::Map::new();
    for (k, v) in obj {
        match k.as_str() {
            "volume" | "brightness" | "timeout" => {
                let n = v.as_i64().filter(|n| *n >= 0).ok_or(format!("{k}: ожидалось число ≥ 0"))?;
                if k == "brightness" && n > 100 {
                    return Err("Яркость: от 0 до 100".into());
                }
                out.insert(k.clone(), json!(n));
            }
            "muted" | "wifi" | "bluetooth" => {
                out.insert(k.clone(), json!(v.as_bool().ok_or(format!("{k}: ожидалось да/нет"))?));
            }
            _ => return Err(format!("Неизвестный параметр: {k}")),
        }
    }
    Ok(Value::Object(out))
}

/// Android обновит приложение только тем же пакетом, тем же ключом подписи
/// и не более старой версией — проверяем заранее, чтобы объяснить отказ по-человечески.
fn check_update(info: &Value) -> Result<(), String> {
    if info["same_package"] != true {
        return Err(format!(
            "Это не LockFlow-TV, а приложение {}. Обычные приложения ставятся на вкладке «Установка»",
            info["package"].as_str().unwrap_or("неизвестное")
        ));
    }
    if info["same_signature"] == false {
        return Err("Файл подписан другим ключом — Android не разрешит поставить его поверх. \
                    Соберите обновление тем же ключом, что и установленную версию"
            .into());
    }
    let new = info["version_code"].as_i64().unwrap_or(0);
    let current = info["current_code"].as_i64().unwrap_or(0);
    if new < current {
        return Err(format!(
            "Это более старая версия ({}), а установлена {}. Android не разрешает откат",
            info["version_name"].as_str().unwrap_or("?"),
            info["current_name"].as_str().unwrap_or("?")
        ));
    }
    Ok(())
}

fn clean_device_name(name: &str) -> String {
    let name: String = name.chars().filter(|c| !c.is_control()).take(40).collect();
    let name = name.trim();
    if name.is_empty() { "Браузер".into() } else { name.into() }
}

fn save_upload(req: &mut Request, dest: &Path, max: u64) -> Result<u64, String> {
    if req.body_length().map_or(false, |len| len as u64 > max) {
        return Err("Файл слишком большой".into());
    }
    let mut file = std::fs::File::create(dest).map_err(|e| {
        log(&format!("не удалось создать {}: {e}", dest.display()));
        if e.kind() == std::io::ErrorKind::PermissionDenied {
            format!("Нет доступа к папке загрузок на телевизоре ({})", dest.parent().map_or(String::new(), |p| p.display().to_string()))
        } else {
            format!("Не удалось сохранить файл на телевизоре: {e}")
        }
    })?;
    let written = std::io::copy(&mut req.as_reader().take(max + 1), &mut file);
    let ok = match written {
        Ok(n) if n > 0 && n <= max => Ok(n),
        Ok(0) => Err("Пустой файл".to_string()),
        Ok(_) => Err("Файл слишком большой".to_string()),
        Err(e) => Err(format!("Загрузка прервалась: {e}")),
    };
    if ok.is_err() {
        let _ = std::fs::remove_file(dest);
    }
    ok
}

fn read_head(path: &Path, n: usize) -> Vec<u8> {
    let mut buf = vec![0u8; n];
    let read = std::fs::File::open(path).and_then(|mut f| f.read(&mut buf)).unwrap_or(0);
    buf.truncate(read);
    buf
}

fn image_type(head: &[u8]) -> Option<&'static str> {
    if head.starts_with(&[0xFF, 0xD8, 0xFF]) {
        Some("image/jpeg")
    } else if head.starts_with(b"\x89PNG") {
        Some("image/png")
    } else if head.len() >= 12 && &head[0..4] == b"RIFF" && &head[8..12] == b"WEBP" {
        Some("image/webp")
    } else {
        None
    }
}

#[cfg(unix)]
fn make_world_readable(path: &Path) {
    use std::os::unix::fs::PermissionsExt;
    // Установщик пакетов — другой процесс, ему нужно прочитать файл
    let _ = std::fs::set_permissions(path, std::fs::Permissions::from_mode(0o644));
}

#[cfg(not(unix))]
fn make_world_readable(_path: &Path) {}

/// Папка загрузок во внутренней памяти: установщику нужно право «войти» в неё.
#[cfg(unix)]
fn make_dir_traversable(dir: &Path) {
    use std::os::unix::fs::PermissionsExt;
    if let Err(e) = std::fs::set_permissions(dir, std::fs::Permissions::from_mode(0o755)) {
        log(&format!("не удалось открыть доступ к {}: {e}", dir.display()));
    }
}

#[cfg(not(unix))]
fn make_dir_traversable(_dir: &Path) {}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn system_args_are_validated() {
        assert!(validate_system(&json!({"volume": 5, "wifi": true})).is_ok());
        assert!(validate_system(&json!({"brightness": 101})).is_err());
        assert!(validate_system(&json!({"volume": -1})).is_err());
        assert!(validate_system(&json!({"rm": "-rf"})).is_err());
    }

    #[test]
    fn screen_keys() {
        assert!(screen_key_valid("wifi_display"));
        assert!(screen_key_valid("cmp:com.android.settings.Settings$VpnSettingsActivity"));
        assert!(!screen_key_valid("cmp:a;rm"));
        assert!(!screen_key_valid("Wifi Display"));
        assert!(!screen_key_valid("x"));
    }

    #[test]
    fn update_checks() {
        let ok = json!({"same_package": true, "same_signature": true, "version_code": 20200, "current_code": 20100});
        assert!(check_update(&ok).is_ok());
        let mut v = ok.clone();
        v["same_package"] = json!(false);
        v["package"] = json!("com.other");
        assert!(check_update(&v).unwrap_err().contains("com.other"));
        let mut v = ok.clone();
        v["same_signature"] = json!(false);
        assert!(check_update(&v).is_err());
        // Подпись прочитать не удалось — решает установщик Android
        let mut v = ok.clone();
        v["same_signature"] = Value::Null;
        assert!(check_update(&v).is_ok());
        let mut v = ok.clone();
        v["version_code"] = json!(20000);
        assert!(check_update(&v).unwrap_err().contains("старая"));
    }

    #[test]
    fn upload_dir_is_readable_by_installer() {
        use std::os::unix::fs::PermissionsExt;
        struct Silent;
        impl Platform for Silent {
            fn call(&self, _m: &str, _a: Value) -> Result<Value, String> {
                Ok(json!({}))
            }
        }
        let dir = std::env::temp_dir().join(format!("lockflow-perm-{}", util::random_hex(4)));
        let upload = dir.join("upload");
        let _core = Core::new(Box::new(Silent), dir.clone(), dir.join("icons"), upload.clone());
        let mode = std::fs::metadata(&upload).unwrap().permissions().mode() & 0o777;
        assert_eq!(mode, 0o755);
        let f = upload.join("x.apk");
        std::fs::write(&f, b"PK").unwrap();
        make_world_readable(&f);
        assert_eq!(std::fs::metadata(&f).unwrap().permissions().mode() & 0o777, 0o644);
        let _ = std::fs::remove_dir_all(dir);
    }

    #[test]
    fn device_names_are_cleaned() {
        assert_eq!(clean_device_name("  "), "Браузер");
        assert_eq!(clean_device_name("Mac\n· Chrome"), "Mac· Chrome");
        assert_eq!(clean_device_name(&"x".repeat(100)).len(), 40);
    }

    #[test]
    fn sniffs_images() {
        assert_eq!(image_type(&[0xFF, 0xD8, 0xFF, 0xE0]), Some("image/jpeg"));
        assert_eq!(image_type(b"RIFF\0\0\0\0WEBP"), Some("image/webp"));
        assert_eq!(image_type(b"PK\x03\x04"), None);
    }
}
