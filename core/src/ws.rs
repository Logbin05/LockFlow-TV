//! Минимальный WebSocket-сервер (RFC 6455) поверх уже установленного соединения.
//! Только то, что нужно трансляции: приём текстовых и бинарных сообщений,
//! отправка текстовых, ping/pong и закрытие.

use std::io::{self, Read, Write};

const GUID: &str = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
const MAX_MESSAGE: usize = 16 * 1024 * 1024;

pub enum Message {
    Text(String),
    Binary(Vec<u8>),
    Close,
}

/// Значение заголовка Sec-WebSocket-Accept для ключа клиента.
pub fn accept_key(client_key: &str) -> String {
    let digest = ring::digest::digest(
        &ring::digest::SHA1_FOR_LEGACY_USE_ONLY,
        format!("{}{GUID}", client_key.trim()).as_bytes(),
    );
    base64(digest.as_ref())
}

pub fn base64(data: &[u8]) -> String {
    const T: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    let mut out = String::with_capacity(data.len().div_ceil(3) * 4);
    for chunk in data.chunks(3) {
        let b = [chunk[0], *chunk.get(1).unwrap_or(&0), *chunk.get(2).unwrap_or(&0)];
        let n = (b[0] as u32) << 16 | (b[1] as u32) << 8 | b[2] as u32;
        for i in 0..4 {
            if i <= chunk.len() {
                out.push(T[(n >> (18 - 6 * i) & 63) as usize] as char);
            } else {
                out.push('=');
            }
        }
    }
    out
}

pub struct WebSocket<S: Read + Write> {
    stream: S,
}

impl<S: Read + Write> WebSocket<S> {
    pub fn new(stream: S) -> Self {
        WebSocket { stream }
    }

    pub fn read(&mut self) -> io::Result<Message> {
        let mut message: Vec<u8> = Vec::new();
        let mut message_op = 0u8;
        loop {
            let mut head = [0u8; 2];
            self.stream.read_exact(&mut head)?;
            let fin = head[0] & 0x80 != 0;
            let op = head[0] & 0x0F;
            let masked = head[1] & 0x80 != 0;
            let len = match head[1] & 0x7F {
                126 => {
                    let mut b = [0u8; 2];
                    self.stream.read_exact(&mut b)?;
                    u16::from_be_bytes(b) as u64
                }
                127 => {
                    let mut b = [0u8; 8];
                    self.stream.read_exact(&mut b)?;
                    u64::from_be_bytes(b)
                }
                n => n as u64,
            };
            if len as usize > MAX_MESSAGE || message.len() + len as usize > MAX_MESSAGE {
                return Err(io::Error::new(io::ErrorKind::InvalidData, "слишком большое сообщение"));
            }
            let mut mask = [0u8; 4];
            if masked {
                self.stream.read_exact(&mut mask)?;
            }
            let mut payload = vec![0u8; len as usize];
            self.stream.read_exact(&mut payload)?;
            if masked {
                for (i, b) in payload.iter_mut().enumerate() {
                    *b ^= mask[i & 3];
                }
            }
            match op {
                0x8 => {
                    let _ = self.write_frame(0x8, &[]);
                    return Ok(Message::Close);
                }
                0x9 => {
                    self.write_frame(0xA, &payload)?;
                    continue;
                }
                0xA => continue,
                0x0 => message.extend_from_slice(&payload),
                0x1 | 0x2 => {
                    message_op = op;
                    message = payload;
                }
                _ => return Err(io::Error::new(io::ErrorKind::InvalidData, "неизвестный тип кадра")),
            }
            if fin {
                return Ok(if message_op == 0x1 {
                    Message::Text(String::from_utf8_lossy(&message).into_owned())
                } else {
                    Message::Binary(message)
                });
            }
        }
    }

    pub fn send_text(&mut self, text: &str) -> io::Result<()> {
        self.write_frame(0x1, text.as_bytes())
    }

    pub fn close(&mut self) {
        let _ = self.write_frame(0x8, &[]);
    }

    fn write_frame(&mut self, op: u8, payload: &[u8]) -> io::Result<()> {
        let mut frame = Vec::with_capacity(payload.len() + 10);
        frame.push(0x80 | op);
        match payload.len() {
            n if n < 126 => frame.push(n as u8),
            n if n <= u16::MAX as usize => {
                frame.push(126);
                frame.extend_from_slice(&(n as u16).to_be_bytes());
            }
            n => {
                frame.push(127);
                frame.extend_from_slice(&(n as u64).to_be_bytes());
            }
        }
        frame.extend_from_slice(payload);
        self.stream.write_all(&frame)?;
        self.stream.flush()
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::Cursor;

    struct Duplex {
        input: Cursor<Vec<u8>>,
        output: Vec<u8>,
    }
    impl Read for Duplex {
        fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
            self.input.read(buf)
        }
    }
    impl Write for Duplex {
        fn write(&mut self, buf: &[u8]) -> io::Result<usize> {
            self.output.write(buf)
        }
        fn flush(&mut self) -> io::Result<()> {
            Ok(())
        }
    }

    fn masked(op: u8, fin: bool, payload: &[u8]) -> Vec<u8> {
        let mask = [1u8, 2, 3, 4];
        let mut f = vec![if fin { 0x80 } else { 0 } | op];
        if payload.len() < 126 {
            f.push(0x80 | payload.len() as u8);
        } else {
            f.push(0x80 | 126);
            f.extend_from_slice(&(payload.len() as u16).to_be_bytes());
        }
        f.extend_from_slice(&mask);
        f.extend(payload.iter().enumerate().map(|(i, b)| b ^ mask[i & 3]));
        f
    }

    #[test]
    fn accept_key_matches_rfc_example() {
        assert_eq!(accept_key("dGhlIHNhbXBsZSBub25jZQ=="), "s3pPLMBiTxaQ9kYGzzhZRbK+xOo=");
        assert_eq!(base64(b"ab"), "YWI=");
        assert_eq!(base64(b"abc"), "YWJj");
    }

    #[test]
    fn reads_fragmented_binary_and_answers_ping() {
        let big = vec![7u8; 300];
        let mut input = masked(0x9, true, b"hi");
        input.extend(masked(0x2, false, &big[..100]));
        input.extend(masked(0x0, true, &big[100..]));
        input.extend(masked(0x1, true, "привет".as_bytes()));
        let mut ws = WebSocket::new(Duplex { input: Cursor::new(input), output: Vec::new() });
        match ws.read().unwrap() {
            Message::Binary(b) => assert_eq!(b, big),
            _ => panic!("ожидался binary"),
        }
        match ws.read().unwrap() {
            Message::Text(t) => assert_eq!(t, "привет"),
            _ => panic!("ожидался text"),
        }
        // pong на ping с тем же содержимым
        assert_eq!(&ws.stream.output[..4], &[0x8A, 2, b'h', b'i']);
    }
}
