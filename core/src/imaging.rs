//! Обработка изображений: процедурные обои, размытие (тени плиток),
//! цвет плитки по иконке приложения. Пиксели — ARGB int, как в Android Bitmap.

use serde_json::{json, Value};

pub struct Blob {
    pub x: f32,
    pub y: f32,
    pub r: f32,
    pub color: u32,
}

pub struct Preset {
    pub id: &'static str,
    pub name: &'static str,
    pub base: u32,
    pub blobs: &'static [Blob],
}

const fn blob(x: f32, y: f32, r: f32, color: u32) -> Blob {
    Blob { x, y, r, color }
}

pub static PRESETS: &[Preset] = &[
    Preset {
        id: "aurora",
        name: "Аврора",
        base: 0x0B1020,
        blobs: &[
            blob(0.18, 0.25, 0.55, 0x12B5A0),
            blob(0.78, 0.20, 0.60, 0x6A3FE0),
            blob(0.55, 0.95, 0.55, 0x1F5FD6),
        ],
    },
    Preset {
        id: "graphite",
        name: "Графит",
        base: 0x101012,
        blobs: &[blob(0.25, 0.15, 0.70, 0x3A3A42), blob(0.85, 0.85, 0.60, 0x26262C)],
    },
    Preset {
        id: "ocean",
        name: "Океан",
        base: 0x031526,
        blobs: &[
            blob(0.15, 0.85, 0.65, 0x0069A8),
            blob(0.85, 0.20, 0.50, 0x0096BA),
            blob(0.50, 0.40, 0.45, 0x023E8A),
        ],
    },
    Preset {
        id: "sunset",
        name: "Закат",
        base: 0x1A0B1E,
        blobs: &[
            blob(0.80, 0.90, 0.55, 0xE8505B),
            blob(0.30, 1.00, 0.50, 0xF0913A),
            blob(0.20, 0.10, 0.60, 0x6C47D8),
        ],
    },
    Preset {
        id: "forest",
        name: "Лес",
        base: 0x06130D,
        blobs: &[
            blob(0.25, 0.80, 0.60, 0x23803A),
            blob(0.82, 0.25, 0.40, 0x7DB52A),
            blob(0.65, 0.90, 0.50, 0x087F5B),
        ],
    },
    Preset {
        id: "midnight",
        name: "Полночь",
        base: 0x000000,
        blobs: &[blob(0.50, 1.10, 0.70, 0x1B2A4A), blob(0.10, 0.00, 0.40, 0x141428)],
    },
];

pub fn presets_json() -> Value {
    Value::Array(
        PRESETS
            .iter()
            .map(|p| {
                json!({
                    "id": p.id,
                    "name": p.name,
                    "base": hex(p.base),
                    "blobs": p.blobs.iter()
                        .map(|b| json!({"x": b.x, "y": b.y, "r": b.r, "color": hex(b.color)}))
                        .collect::<Vec<_>>(),
                })
            })
            .collect(),
    )
}

pub fn hex(rgb: u32) -> String {
    format!("#{:06X}", rgb & 0xFF_FFFF)
}

fn channels(c: u32) -> (f32, f32, f32) {
    (((c >> 16) & 255) as f32, ((c >> 8) & 255) as f32, (c & 255) as f32)
}

fn pack(r: f32, g: f32, b: f32) -> i32 {
    let q = |v: f32| v.round().clamp(0.0, 255.0) as u32;
    (0xFF00_0000 | (q(r) << 16) | (q(g) << 8) | q(b)) as i32
}

/// Обои рисуются в низком разрешении — Android растягивает их с фильтрацией,
/// поэтому градиенты остаются гладкими, а генерация занимает миллисекунды.
pub fn render_wallpaper(id: &str, w: usize, h: usize) -> Option<Vec<i32>> {
    let preset = PRESETS.iter().find(|p| p.id == id)?;
    if w == 0 || h == 0 || w * h > 4_000_000 {
        return None;
    }
    let aspect = w as f32 / h as f32;
    let base = channels(preset.base);
    let blobs: Vec<_> = preset.blobs.iter().map(|b| (b, channels(b.color))).collect();
    let mut out = Vec::with_capacity(w * h);
    for y in 0..h {
        let ny = (y as f32 + 0.5) / h as f32;
        for x in 0..w {
            let nx = (x as f32 + 0.5) / w as f32;
            let (mut r, mut g, mut b) = base;
            for (blob, (cr, cg, cb)) in &blobs {
                let dx = (nx - blob.x) * aspect;
                let dy = ny - blob.y;
                let a = (-(dx * dx + dy * dy) / (blob.r * blob.r) * 2.4).exp() * 0.8;
                r += (cr - r) * a;
                g += (cg - g) * a;
                b += (cb - b) * a;
            }
            // Мягкая виньетка, как на экранах tvOS
            let vx = nx - 0.5;
            let vy = ny - 0.5;
            let v = 1.0 - (vx * vx + vy * vy) * 0.7;
            // Шум против полос на 8-битных панелях
            let n = (hash(x as u32, y as u32) as f32 / u32::MAX as f32 - 0.5) * 1.6;
            out.push(pack(r * v + n, g * v + n, b * v + n));
        }
    }
    Some(out)
}

fn hash(x: u32, y: u32) -> u32 {
    let mut h = x.wrapping_mul(0x8DA6_B343) ^ y.wrapping_mul(0xD816_3841);
    h ^= h >> 13;
    h = h.wrapping_mul(0x85EB_CA6B);
    h ^ (h >> 16)
}

fn hsv(r: f32, g: f32, b: f32) -> (f32, f32, f32) {
    let max = r.max(g).max(b);
    let min = r.min(g).min(b);
    let d = max - min;
    let h = if d == 0.0 {
        0.0
    } else if max == r {
        60.0 * (((g - b) / d) % 6.0)
    } else if max == g {
        60.0 * ((b - r) / d + 2.0)
    } else {
        60.0 * ((r - g) / d + 4.0)
    };
    let h = if h < 0.0 { h + 360.0 } else { h };
    let s = if max == 0.0 { 0.0 } else { d / max };
    (h, s, max / 255.0)
}

fn from_hsv(h: f32, s: f32, v: f32) -> u32 {
    let c = v * s;
    let x = c * (1.0 - ((h / 60.0) % 2.0 - 1.0).abs());
    let m = v - c;
    let (r, g, b) = match (h / 60.0) as u32 {
        0 => (c, x, 0.0),
        1 => (x, c, 0.0),
        2 => (0.0, c, x),
        3 => (0.0, x, c),
        4 => (x, 0.0, c),
        _ => (c, 0.0, x),
    };
    let q = |v: f32| ((v + m) * 255.0).round().clamp(0.0, 255.0) as u32;
    0xFF00_0000 | (q(r) << 16) | (q(g) << 8) | q(b)
}

/// Цвет фона плитки по иконке: побеждает самый «весомый» насыщенный оттенок,
/// яркость приводится к диапазону, на котором белая иконка хорошо читается.
pub fn dominant_color(px: &[i32]) -> u32 {
    const GRAY: usize = 12;
    let mut buckets = [(0f64, 0f64, 0f64, 0f64); 13];
    for &p in px {
        let p = p as u32;
        if p >> 24 < 128 {
            continue;
        }
        let (r, g, b) = channels(p);
        let (h, s, v) = hsv(r, g, b);
        if v < 0.1 {
            continue;
        }
        let (idx, w) = if s < 0.2 {
            (GRAY, 0.15)
        } else {
            ((h / 30.0) as usize % 12, (s * v) as f64 + 0.05)
        };
        let bucket = &mut buckets[idx];
        bucket.0 += w;
        bucket.1 += r as f64 * w;
        bucket.2 += g as f64 * w;
        bucket.3 += b as f64 * w;
    }
    let best = buckets
        .iter()
        .max_by(|a, b| a.0.partial_cmp(&b.0).unwrap_or(std::cmp::Ordering::Equal))
        .copied()
        .unwrap_or_default();
    if best.0 <= 0.0 {
        return 0xFF3A_3A3E;
    }
    let (r, g, b) = ((best.1 / best.0) as f32, (best.2 / best.0) as f32, (best.3 / best.0) as f32);
    let (h, s, v) = hsv(r, g, b);
    from_hsv(h, s.min(0.85), v.clamp(0.28, 0.62))
}

/// Тройное box-размытие ≈ гауссово. Каналы размываются независимо.
pub fn blur(px: &mut [i32], w: usize, h: usize, radius: usize) {
    if radius == 0 || w == 0 || h == 0 || px.len() < w * h {
        return;
    }
    let mut tmp = vec![0i32; w * h];
    for _ in 0..3 {
        box_pass(px, &mut tmp, w, h, radius, true);
        box_pass(&tmp, px, w, h, radius, false);
    }
}

fn box_pass(src: &[i32], dst: &mut [i32], w: usize, h: usize, r: usize, horizontal: bool) {
    let (lines, len) = if horizontal { (h, w) } else { (w, h) };
    let at = |line: usize, i: usize| if horizontal { line * w + i } else { i * w + line };
    let div = (2 * r + 1) as u32;
    for line in 0..lines {
        let get = |i: isize| src[at(line, i.clamp(0, len as isize - 1) as usize)] as u32;
        let mut sum = [0u32; 4];
        let add = |s: &mut [u32; 4], c: u32, sign: bool| {
            for (k, slot) in s.iter_mut().enumerate() {
                let v = (c >> (k * 8)) & 255;
                if sign {
                    *slot += v
                } else {
                    *slot -= v
                }
            }
        };
        for i in -(r as isize)..=(r as isize) {
            add(&mut sum, get(i), true);
        }
        for i in 0..len {
            let mut c = 0u32;
            for (k, s) in sum.iter().enumerate() {
                c |= ((s + div / 2) / div).min(255) << (k * 8);
            }
            dst[at(line, i)] = c as i32;
            add(&mut sum, get(i as isize + r as isize + 1), true);
            add(&mut sum, get(i as isize - r as isize), false);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn wallpaper_has_right_size() {
        let px = render_wallpaper("aurora", 64, 36).unwrap();
        assert_eq!(px.len(), 64 * 36);
        assert!(px.iter().all(|p| (*p as u32) >> 24 == 0xFF));
        assert!(render_wallpaper("nope", 10, 10).is_none());
    }

    #[test]
    fn red_icon_gives_red_tile() {
        let mut px = vec![0xFFFF_FFFFu32 as i32; 100];
        px.extend(vec![0xFFE0_2020u32 as i32; 60]);
        let c = dominant_color(&px);
        let (r, g, b) = channels(c);
        assert!(r > g * 2.0 && r > b * 2.0, "{c:08X}");
    }

    #[test]
    fn transparent_icon_gives_gray() {
        assert_eq!(dominant_color(&[0; 50]), 0xFF3A_3A3E);
    }

    #[test]
    fn blur_spreads_and_keeps_flat_areas() {
        let (w, h) = (9, 9);
        let mut px = vec![0i32; w * h];
        px[4 * w + 4] = 0xFF00_0000u32 as i32;
        blur(&mut px, w, h, 1);
        let center = (px[4 * w + 4] as u32) >> 24;
        let near = (px[4 * w + 5] as u32) >> 24;
        assert!(center > 0 && center < 255 && near > 0);

        let mut flat = vec![0x8040_2010u32 as i32; 16];
        blur(&mut flat, 4, 4, 2);
        assert!(flat.iter().all(|p| *p as u32 == 0x8040_2010));
    }
}
