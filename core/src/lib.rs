//! LockFlow-TV — ядро лаунчера для Android TV: веб-сервер для управления с ПК, настройки, раскладка
//! приложений и обработка изображений. Java-оболочка отвечает только за
//! экран и системные вызовы Android и общается с ядром через JNI.

pub mod adb;
pub mod adbtls;
pub mod config;
pub mod imaging;
pub mod layout;
pub mod mirror;
pub mod platform;
mod input;
mod privileged;
pub mod security;
pub mod server;
pub mod tls;
pub mod util;
pub mod ws;

#[cfg(target_os = "android")]
mod android;

pub use server::Core;
