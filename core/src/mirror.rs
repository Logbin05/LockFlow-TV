//! Трансляция экрана ПК на телевизор.
//!
//! Браузер кодирует экран в H.264 (WebCodecs) и шлёт кадры по WebSocket;
//! ядро проверяет их и передаёт в Java, где работает аппаратный декодер.
//! Одновременно идёт одна трансляция: новое подключение вытесняет старое.
//!
//! Бинарные сообщения (числа — big-endian):
//!   видео: [1=ключевой | 2=обычный][ts u64, мкс][ширина u16][высота u16][Annex B]
//!   звук:  [3][ts u64][частота u32][каналы u8][PCM s16le, чередование каналов]
//!
//! ts — часы ПК, общие для видео и звука: по ним телевизор показывает кадры из своего
//! буфера с задержкой `buffer` мс из сообщения start (MirrorBuffer.java).
//!
//! Телевизор отвечает только после входящих сообщений (браузер раз в 0,25 с
//! присылает tick), поэтому чтение и запись не нужно разносить по потокам.

use crate::server::Core;
use crate::util::log;
use crate::ws::{Message, WebSocket};
use serde_json::{json, Value};
use std::collections::VecDeque;
use std::io::{Read, Write};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::Mutex;

pub const VIDEO_KEY: u8 = 1;
pub const VIDEO_DELTA: u8 = 2;
pub const AUDIO_PCM: u8 = 3;

const CONTROL_TYPES: &[&str] = &["keyframe", "stats", "stopped", "decoderError"];

#[derive(Default)]
pub struct Mirror {
    /// Монотонный счётчик номеров — номер никогда не выдаётся повторно,
    /// иначе «зависшее» старое подключение могло бы снова стать текущим.
    next_id: AtomicU64,
    /// Номер текущей трансляции, 0 — трансляции нет.
    current: AtomicU64,
    outgoing: Mutex<VecDeque<Value>>,
}

/// Разобранный бинарный пакет: (вид, ts, a, b, полезная нагрузка),
/// где a/b — ширина/высота для видео и частота/каналы для звука.
pub fn parse_packet(data: &[u8]) -> Option<(u8, u64, u32, u32, &[u8])> {
    let kind = *data.first()?;
    let ts = u64::from_be_bytes(data.get(1..9)?.try_into().ok()?);
    match kind {
        VIDEO_KEY | VIDEO_DELTA => {
            let w = u16::from_be_bytes(data.get(9..11)?.try_into().ok()?) as u32;
            let h = u16::from_be_bytes(data.get(11..13)?.try_into().ok()?) as u32;
            let payload = data.get(13..)?;
            let sane = (16..=4096).contains(&w) && (16..=4096).contains(&h) && !payload.is_empty();
            sane.then_some((kind, ts, w, h, payload))
        }
        AUDIO_PCM => {
            let rate = u32::from_be_bytes(data.get(9..13)?.try_into().ok()?);
            let channels = *data.get(13)? as u32;
            let payload = data.get(14..)?;
            let sane = (8000..=96000).contains(&rate) && (1..=2).contains(&channels) && payload.len() % (2 * channels as usize) == 0;
            sane.then_some((kind, ts, rate, channels, payload))
        }
        _ => None,
    }
}

impl Mirror {
    /// Сообщение браузеру от телевизора (запрос ключевого кадра, статистика, остановка).
    pub fn send(&self, msg: &Value) -> Result<(), String> {
        let kind = msg["type"].as_str().unwrap_or_default();
        if !CONTROL_TYPES.contains(&kind) {
            return Err(format!("неизвестное сообщение трансляции: {kind}"));
        }
        if self.current.load(Ordering::SeqCst) == 0 {
            return Ok(());
        }
        let mut q = self.outgoing.lock().unwrap_or_else(|e| e.into_inner());
        if q.len() < 64 {
            q.push_back(msg.clone());
        }
        Ok(())
    }

    fn drain(&self) -> Vec<Value> {
        self.outgoing.lock().unwrap_or_else(|e| e.into_inner()).drain(..).collect()
    }
}

impl Core {
    pub(crate) fn mirror_session<S: Read + Write>(&self, mut ws: WebSocket<S>, device: &str) {
        let start = match ws.read() {
            Ok(Message::Text(t)) => serde_json::from_str::<Value>(&t).unwrap_or(Value::Null),
            _ => return,
        };
        if start["type"] != "start" {
            let _ = ws.send_text(&json!({"type": "error", "message": "ожидалось сообщение start"}).to_string());
            ws.close();
            return;
        }
        let id = self.mirror.next_id.fetch_add(1, Ordering::SeqCst) + 1;
        self.mirror.current.store(id, Ordering::SeqCst);
        self.mirror.drain();

        let from = self.device_name(device);
        let args = json!({
            "width": start["width"].as_u64().unwrap_or(1920),
            "height": start["height"].as_u64().unwrap_or(1080),
            "fps": start["fps"].as_u64().unwrap_or(30),
            "audio": start["audio"].as_bool().unwrap_or(false),
            "buffer": start["buffer"].as_u64().unwrap_or(400).min(2000),
            "from": from,
        });
        if let Err(e) = self.platform.call("mirrorStart", args) {
            let _ = ws.send_text(&json!({"type": "error", "message": e}).to_string());
            ws.close();
            return;
        }
        log(&format!("трансляция №{id} от «{from}»"));
        let _ = ws.send_text(&json!({"type": "ready"}).to_string());

        let mut stopped_by_tv = false;
        loop {
            if self.mirror.current.load(Ordering::SeqCst) != id {
                let _ = ws.send_text(&json!({"type": "replaced"}).to_string());
                break;
            }
            match ws.read() {
                Ok(Message::Binary(data)) => {
                    if let Some((kind, ts, a, b, payload)) = parse_packet(&data) {
                        self.platform.media(kind, ts, a, b, payload);
                    }
                }
                Ok(Message::Text(t)) => {
                    let v: Value = serde_json::from_str(&t).unwrap_or(Value::Null);
                    if v["type"] == "stop" {
                        break;
                    }
                }
                Ok(Message::Close) | Err(_) => break,
            }
            if self.mirror.current.load(Ordering::SeqCst) == id {
                for msg in self.mirror.drain() {
                    if ws.send_text(&msg.to_string()).is_err() {
                        break;
                    }
                    if msg["type"] == "stopped" {
                        stopped_by_tv = true;
                    }
                }
            }
            if stopped_by_tv {
                break;
            }
        }
        ws.close();
        // Если трансляцию вытеснила новая, телевизор уже показывает её
        if self.mirror.current.compare_exchange(id, 0, Ordering::SeqCst, Ordering::SeqCst).is_ok() {
            if !stopped_by_tv {
                let _ = self.platform.call("mirrorStop", json!({}));
            }
        }
        log(&format!("трансляция №{id} завершена"));
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn video(kind: u8, w: u16, h: u16, payload: &[u8]) -> Vec<u8> {
        let mut v = vec![kind];
        v.extend_from_slice(&123u64.to_be_bytes());
        v.extend_from_slice(&w.to_be_bytes());
        v.extend_from_slice(&h.to_be_bytes());
        v.extend_from_slice(payload);
        v
    }

    #[test]
    fn parses_video_and_audio() {
        let v = video(VIDEO_KEY, 1920, 1080, &[0, 0, 0, 1, 0x67]);
        assert_eq!(parse_packet(&v), Some((VIDEO_KEY, 123, 1920, 1080, &[0u8, 0, 0, 1, 0x67][..])));

        let mut a = vec![AUDIO_PCM];
        a.extend_from_slice(&5u64.to_be_bytes());
        a.extend_from_slice(&48000u32.to_be_bytes());
        a.push(2);
        a.extend_from_slice(&[0; 8]);
        assert_eq!(parse_packet(&a).map(|p| (p.2, p.3, p.4.len())), Some((48000, 2, 8)));
    }

    #[test]
    fn rejects_garbage() {
        assert!(parse_packet(&[]).is_none());
        assert!(parse_packet(&[9; 20]).is_none());
        assert!(parse_packet(&video(VIDEO_DELTA, 0, 1080, &[1])).is_none());
        assert!(parse_packet(&video(VIDEO_DELTA, 1280, 720, &[])).is_none());
        let mut odd = vec![AUDIO_PCM];
        odd.extend_from_slice(&0u64.to_be_bytes());
        odd.extend_from_slice(&48000u32.to_be_bytes());
        odd.push(2);
        odd.extend_from_slice(&[0; 3]);
        assert!(parse_packet(&odd).is_none());
    }

    #[test]
    fn control_messages_are_whitelisted() {
        let m = Mirror::default();
        assert!(m.send(&json!({"type": "keyframe"})).is_ok());
        assert!(m.send(&json!({"type": "eval"})).is_err());
    }
}
