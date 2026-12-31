//! Веб-пульт на компьютере с имитацией телевизора — для разработки интерфейса.
//! Запуск: cargo run --bin devserver  →  http://localhost:8080

use serde_json::{json, Value};
use std::io::Write;
use std::path::PathBuf;
use std::sync::Mutex;
use lockflow::platform::Platform;
use lockflow::Core;

struct MockTv {
    state: Mutex<Value>,
    /// Принятое видео пишется в devdata/mirror.h264 — его можно проверить ffprobe
    mirror: Mutex<MirrorStats>,
    dir: PathBuf,
}

#[derive(Default)]
struct MirrorStats {
    file: Option<std::fs::File>,
    key: u64,
    delta: u64,
    audio_bytes: u64,
    size: (u32, u32),
    rate: (u32, u32),
}

impl Platform for MockTv {
    fn media(&self, kind: u8, _ts: u64, a: u32, b: u32, data: &[u8]) {
        let mut m = self.mirror.lock().unwrap();
        match kind {
            1 | 2 => {
                if kind == 1 { m.key += 1 } else { m.delta += 1 }
                m.size = (a, b);
                if let Some(f) = m.file.as_mut() {
                    let _ = f.write_all(data);
                }
            }
            _ => {
                m.audio_bytes += data.len() as u64;
                m.rate = (a, b);
            }
        }
    }

    fn call(&self, method: &str, args: Value) -> Result<Value, String> {
        println!("[ТВ] {method} {args}");
        let mut state = self.state.lock().unwrap();
        match method {
            "getState" => Ok(state.clone()),
            "setSystem" => {
                for (k, v) in args.as_object().unwrap() {
                    if k == "wifi" {
                        state["wifi"]["enabled"] = v.clone();
                    } else {
                        state[k] = v.clone();
                    }
                }
                Ok(state.clone())
            }
            "mirrorCaps" => Ok(json!({
                "decoder": "OMX.MS.AVC.Decoder", "profile": "high", "level": 42,
                "display_w": 1920, "display_h": 1080, "refresh": 60, "network": "wifi", "link_mbps": 72,
            })),
            "getInfo" => Ok(json!({
                "model": "DEXP U43D9100K", "manufacturer": "DEXP", "android": "4.4.2", "sdk": 19,
                "abi": "armeabi-v7a", "resolution": "1920 × 1080", "ram_total": 1_073_741_824u64,
                "ram_free": 402_653_184u64, "storage_total": 4_294_967_296u64, "storage_free": 1_610_612_736u64,
                "uptime_ms": 15_300_000u64, "launcher_version": "2.0", "ip": "127.0.0.1",
                "url": "http://127.0.0.1:8080",
            })),
            "showPairCode" => {
                println!("\n    >>> КОД НА ЭКРАНЕ ТВ: {} <<<\n", args["code"].as_str().unwrap_or("?"));
                Ok(json!({}))
            }
            "inspectApk" => {
                // Имитация: в имени файла «other» — чужое приложение, «old» — старая версия
                let path = args["path"].as_str().unwrap_or_default();
                let data = std::fs::read(path).unwrap_or_default();
                let text = String::from_utf8_lossy(&data);
                let (pkg, code, name) = if text.contains("other") {
                    ("com.example.other", 10, "1.0")
                } else if text.contains("old") {
                    ("com.local.tvhome", 20000, "2.0.0")
                } else {
                    ("com.local.tvhome", 20300, "2.3.0")
                };
                Ok(json!({"package": pkg, "version_name": name, "version_code": code,
                          "current_name": env!("CARGO_PKG_VERSION"), "current_code": 20200,
                          "same_package": pkg == "com.local.tvhome", "same_signature": true}))
            }
            "screenshot" => {
                // Имитация: последний скриншот из эмулятора, если он есть
                let shot = self.dir.join("../../build-preview/f1.png");
                Ok(json!({"path": shot.to_string_lossy()}))
            }
            "mirrorStart" => {
                let mut m = self.mirror.lock().unwrap();
                *m = MirrorStats::default();
                m.file = std::fs::File::create(self.dir.join("mirror.h264")).ok();
                Ok(json!({"ok": true}))
            }
            "mirrorStop" => {
                let m = self.mirror.lock().unwrap();
                println!(
                    "[ТВ] трансляция: ключевых {}, обычных {}, {}×{}, звук {} байт ({} Гц, {} кан.)",
                    m.key, m.delta, m.size.0, m.size.1, m.audio_bytes, m.rate.0, m.rate.1
                );
                Ok(json!({"ok": true}))
            }
            "key" if args["key"] == "left" => {
                Err("В этом приложении управление недоступно (имитация)".into())
            }
            "launch" => {
                state["foreground"] = json!({"pkg": args["id"], "label": args["id"]});
                Ok(json!({"ok": true}))
            }
            _ => Ok(json!({ "ok": true })),
        }
    }
}

fn fake_apps() -> Value {
    let apps = [
        ("com.google.android.youtube.tv", "YouTube", "#C4302B", false),
        ("ru.kinopoisk.tv", "Кинопоиск", "#E05A00", false),
        ("ru.ivi.client", "ivi", "#9E1F63", false),
        ("com.android.browser", "Браузер", "#2E6FD8", true),
        ("com.android.settings", "Настройки", "#5A5A60", true),
        ("com.mxtech.videoplayer.ad", "MX Player", "#2F80ED", false),
        ("com.estrongs.android.pop", "ES Проводник", "#1F8A70", false),
        ("com.android.vending", "Play Маркет", "#1E9E5A", true),
        ("org.xbmc.kodi", "Kodi", "#1D6FA5", false),
        ("com.android.music", "Музыка", "#D9457A", true),
        ("com.android.gallery3d", "Галерея", "#7A4FD8", true),
        ("tv.twitch.android.app", "Twitch", "#6441A5", false),
        ("com.spotify.tv.android", "Spotify", "#1DB954", false),
        ("com.mstar.tv.tvplayer.ui", "ТВ-тюнер", "#3A6B8C", true),
    ];
    Value::Array(
        apps.iter()
            .map(|(pkg, label, color, system)| {
                json!({"id": format!("{pkg}/{pkg}.Main"), "pkg": pkg, "label": label,
                       "color": color, "system": system, "version": "1.0"})
            })
            .collect(),
    )
}

fn main() {
    let dir = PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("devdata");
    std::fs::create_dir_all(&dir).ok();
    let tv = MockTv {
        mirror: Mutex::new(MirrorStats::default()),
        dir: dir.clone(),
        state: Mutex::new(json!({
            "volume": 9, "volume_max": 15, "muted": false, "brightness": 70, "timeout": 1_800_000,
            "wifi": {"enabled": true, "ssid": "Home-5G", "level": 3}, "ip": "127.0.0.1",
            "url": "http://127.0.0.1:8080", "bluetooth": false,
            "foreground": {"pkg": "com.local.tvlauncher", "label": "LockFlow-TV"},
            "accessibility": false, "unknown_sources": true,
        })),
    };
    let core = Core::new(Box::new(tv), dir.clone(), dir.join("icons"), dir.join("upload"));
    core.command("setApps", &fake_apps().to_string());
    let port = core.start_server().expect("server");
    println!("Веб-пульт: http://localhost:{port}  (HTTPS: {})", core.command("getConfig", "{}"));
    loop {
        std::thread::park();
    }
}
