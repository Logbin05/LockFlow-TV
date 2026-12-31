use std::io::Read;
use std::time::{SystemTime, UNIX_EPOCH};

pub fn now_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0)
}

fn random_bytes(n: usize) -> Vec<u8> {
    let mut buf = vec![0u8; n];
    let ok = std::fs::File::open("/dev/urandom")
        .and_then(|mut f| f.read_exact(&mut buf))
        .is_ok();
    if !ok {
        // xorshift от времени — только на случай недоступного /dev/urandom
        let mut x = now_ms() ^ 0x9E37_79B9_7F4A_7C15;
        for b in buf.iter_mut() {
            x ^= x << 13;
            x ^= x >> 7;
            x ^= x << 17;
            *b = x as u8;
        }
    }
    buf
}

pub fn random_hex(bytes: usize) -> String {
    random_bytes(bytes).iter().map(|b| format!("{b:02x}")).collect()
}

/// Случайный числовой код; 32 бита на цифру-разряд — смещение остатка ничтожно.
pub fn random_digits(n: usize) -> String {
    random_bytes(n * 4)
        .chunks(4)
        .map(|c| char::from(b'0' + (u32::from_le_bytes([c[0], c[1], c[2], c[3]]) % 10) as u8))
        .collect()
}

/// Имя файла иконки для id приложения. Java использует то же правило.
pub fn icon_file_name(id: &str) -> String {
    let safe: String = id
        .chars()
        .map(|c| if c.is_ascii_alphanumeric() || c == '.' || c == '-' { c } else { '_' })
        .collect();
    format!("{safe}.png")
}

pub fn percent_decode(s: &str) -> String {
    let bytes = s.as_bytes();
    let mut out = Vec::with_capacity(bytes.len());
    let mut i = 0;
    while i < bytes.len() {
        if bytes[i] == b'%' && i + 2 < bytes.len() {
            let hex = |b: u8| (b as char).to_digit(16);
            if let (Some(h), Some(l)) = (hex(bytes[i + 1]), hex(bytes[i + 2])) {
                out.push((h * 16 + l) as u8);
                i += 3;
                continue;
            }
        }
        out.push(bytes[i]);
        i += 1;
    }
    String::from_utf8_lossy(&out).into_owned()
}

#[cfg(target_os = "android")]
pub fn log(msg: &str) {
    use std::ffi::CString;
    use std::os::raw::{c_char, c_int};
    #[link(name = "log")]
    extern "C" {
        fn __android_log_write(prio: c_int, tag: *const c_char, text: *const c_char) -> c_int;
    }
    let text = CString::new(msg.replace('\0', " ")).unwrap_or_default();
    unsafe {
        __android_log_write(4, b"lockflow\0".as_ptr() as *const c_char, text.as_ptr());
    }
}

#[cfg(not(target_os = "android"))]
pub fn log(msg: &str) {
    eprintln!("[lockflow] {msg}");
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn decodes_percent() {
        assert_eq!(percent_decode("YouTube%20TV.apk"), "YouTube TV.apk");
        assert_eq!(percent_decode("%D0%A2%D0%92.apk"), "ТВ.apk");
        assert_eq!(percent_decode("bad%2"), "bad%2");
    }

    #[test]
    fn icon_names_are_safe() {
        assert_eq!(icon_file_name("com.a/com.a.Main"), "com.a_com.a.Main.png");
        assert_eq!(icon_file_name("launcher:settings"), "launcher_settings.png");
    }
}
