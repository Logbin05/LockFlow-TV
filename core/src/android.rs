//! JNI-мост: экспорт функций для com.local.tvlauncher.Core и вызовы
//! в обратную сторону через статический метод Bridge.call(String, String).

use crate::imaging;
use crate::platform::Platform;
use crate::server::Core;
use crate::util::log;
use jni::objects::{GlobalRef, JClass, JIntArray, JObject, JString, JValue};
use jni::sys::{jint, jintArray, jlong, jstring};
use jni::{JNIEnv, JavaVM};
use serde_json::Value;
use std::os::raw::{c_char, c_int, c_void};
use std::sync::{Arc, OnceLock};

static CORE: OnceLock<Arc<Core>> = OnceLock::new();

struct JniPlatform {
    vm: JavaVM,
    bridge: GlobalRef,
}

impl Platform for JniPlatform {
    fn call(&self, method: &str, args: Value) -> Result<Value, String> {
        let mut env = self.vm.attach_current_thread_permanently().map_err(|e| e.to_string())?;
        let result = env.with_local_frame(8, |env| -> jni::errors::Result<String> {
            let m: JObject = env.new_string(method)?.into();
            let a: JObject = env.new_string(args.to_string())?.into();
            let class: &JClass = self.bridge.as_obj().into();
            let r = env
                .call_static_method(
                    class,
                    "call",
                    "(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;",
                    &[JValue::Object(&m), JValue::Object(&a)],
                )?
                .l()?;
            if r.is_null() {
                return Ok("{}".into());
            }
            let s: String = env.get_string(&JString::from(r))?.into();
            Ok(s)
        });
        let text = match result {
            Ok(s) => s,
            Err(e) => {
                if env.exception_check().unwrap_or(false) {
                    let _ = env.exception_describe();
                    let _ = env.exception_clear();
                }
                return Err(format!("JNI: {e}"));
            }
        };
        let v: Value = serde_json::from_str(&text).map_err(|e| e.to_string())?;
        if let Some(err) = v.get("error").and_then(Value::as_str) {
            return Err(err.to_string());
        }
        Ok(v)
    }

    fn media(&self, kind: u8, ts: u64, a: u32, b: u32, data: &[u8]) {
        let Ok(mut env) = self.vm.attach_current_thread_permanently() else { return };
        let result = env.with_local_frame(4, |env| -> jni::errors::Result<()> {
            let bytes: JObject = env.byte_array_from_slice(data)?.into();
            let class: &JClass = self.bridge.as_obj().into();
            env.call_static_method(
                class,
                "media",
                "(IJII[B)V",
                &[
                    JValue::Int(kind as jint),
                    JValue::Long(ts as jlong),
                    JValue::Int(a as jint),
                    JValue::Int(b as jint),
                    JValue::Object(&bytes),
                ],
            )?;
            Ok(())
        });
        if result.is_err() && env.exception_check().unwrap_or(false) {
            let _ = env.exception_describe();
            let _ = env.exception_clear();
        }
    }
}

fn jstr(env: &mut JNIEnv, s: &JString) -> String {
    if s.is_null() {
        return String::new();
    }
    env.get_string(s).map(Into::into).unwrap_or_default()
}

fn read_ints(env: &mut JNIEnv, arr: &JIntArray) -> Vec<i32> {
    if arr.is_null() {
        return Vec::new();
    }
    let len = env.get_array_length(arr).unwrap_or(0).max(0) as usize;
    let mut buf = vec![0i32; len];
    if len > 0 && env.get_int_array_region(arr, 0, &mut buf).is_err() {
        buf.clear();
    }
    buf
}

#[no_mangle]
pub extern "system" fn Java_com_local_tvlauncher_Core_start<'l>(
    mut env: JNIEnv<'l>,
    _class: JClass<'l>,
    files_dir: JString<'l>,
    icons_dir: JString<'l>,
    upload_dir: JString<'l>,
) -> jint {
    if let Some(core) = CORE.get() {
        return core.port() as jint;
    }
    let files = jstr(&mut env, &files_dir);
    let icons = jstr(&mut env, &icons_dir);
    let upload = jstr(&mut env, &upload_dir);
    let vm = match env.get_java_vm() {
        Ok(vm) => vm,
        Err(e) => {
            log(&format!("JavaVM недоступна: {e}"));
            return -1;
        }
    };
    // FindClass из потока Java видит классы приложения; из потоков Rust — нет,
    // поэтому ссылка на Bridge берётся здесь и хранится глобально.
    let bridge = match env.find_class("com/local/tvlauncher/Bridge").and_then(|c| env.new_global_ref(c)) {
        Ok(b) => b,
        Err(e) => {
            log(&format!("класс Bridge не найден: {e}"));
            return -1;
        }
    };
    let core = Core::new(Box::new(JniPlatform { vm, bridge }), files.into(), icons.into(), upload.into());
    let port = match core.start_server() {
        Ok(p) => p as jint,
        Err(e) => {
            log(&format!("веб-сервер не запустился: {e}"));
            0
        }
    };
    let _ = CORE.set(core);
    port
}

#[no_mangle]
pub extern "system" fn Java_com_local_tvlauncher_Core_nativeCmd<'l>(
    mut env: JNIEnv<'l>,
    _class: JClass<'l>,
    name: JString<'l>,
    args: JString<'l>,
) -> jstring {
    let name = jstr(&mut env, &name);
    let args = jstr(&mut env, &args);
    let out = match CORE.get() {
        Some(core) => core.command(&name, &args),
        None => r#"{"error":"ядро не запущено"}"#.to_string(),
    };
    env.new_string(out).map(|s| s.into_raw()).unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_local_tvlauncher_Core_dominantColor<'l>(
    mut env: JNIEnv<'l>,
    _class: JClass<'l>,
    pixels: JIntArray<'l>,
) -> jint {
    let px = read_ints(&mut env, &pixels);
    imaging::dominant_color(&px) as jint
}

#[no_mangle]
pub extern "system" fn Java_com_local_tvlauncher_Core_blur<'l>(
    mut env: JNIEnv<'l>,
    _class: JClass<'l>,
    pixels: JIntArray<'l>,
    w: jint,
    h: jint,
    radius: jint,
) {
    let mut px = read_ints(&mut env, &pixels);
    if w <= 0 || h <= 0 || radius <= 0 || px.len() < (w as usize) * (h as usize) {
        return;
    }
    imaging::blur(&mut px, w as usize, h as usize, radius as usize);
    let _ = env.set_int_array_region(&pixels, 0, &px);
}

#[no_mangle]
pub extern "system" fn Java_com_local_tvlauncher_Core_renderWallpaper<'l>(
    mut env: JNIEnv<'l>,
    _class: JClass<'l>,
    id: JString<'l>,
    w: jint,
    h: jint,
) -> jintArray {
    let id = jstr(&mut env, &id);
    if w <= 0 || h <= 0 {
        return std::ptr::null_mut();
    }
    let Some(px) = imaging::render_wallpaper(&id, w as usize, h as usize) else {
        return std::ptr::null_mut();
    };
    let arr = match env.new_int_array(px.len() as i32) {
        Ok(a) => a,
        Err(_) => return std::ptr::null_mut(),
    };
    if env.set_int_array_region(&arr, 0, &px).is_err() {
        return std::ptr::null_mut();
    }
    arr.into_raw()
}

/// На ARM `dl_iterate_phdr` появился в libdl только в Android 5.0, а std
/// ссылается на него (для бэктрейсов). Без своей реализации библиотека
/// не загрузится на 4.4. Если настоящая функция есть — вызываем её.
#[no_mangle]
pub unsafe extern "C" fn dl_iterate_phdr(callback: *mut c_void, data: *mut c_void) -> c_int {
    type Real = unsafe extern "C" fn(*mut c_void, *mut c_void) -> c_int;
    extern "C" {
        fn dlopen(name: *const c_char, flags: c_int) -> *mut c_void;
        fn dlsym(handle: *mut c_void, name: *const c_char) -> *mut c_void;
    }
    static REAL: OnceLock<usize> = OnceLock::new();
    let real = *REAL.get_or_init(|| {
        let handle = dlopen(b"libdl.so\0".as_ptr() as *const c_char, 0);
        if handle.is_null() {
            return 0;
        }
        let sym = dlsym(handle, b"dl_iterate_phdr\0".as_ptr() as *const c_char) as usize;
        let own = dl_iterate_phdr as unsafe extern "C" fn(*mut c_void, *mut c_void) -> c_int as usize;
        if sym == own { 0 } else { sym }
    });
    if real == 0 {
        return 0;
    }
    let f: Real = std::mem::transmute(real);
    f(callback, data)
}
