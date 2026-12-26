use crate::AppCore;
use jni::JNIEnv;
use jni::objects::{JByteArray, JClass, JString};
use jni::sys::{jboolean, jint, jlong};
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::sync::{Arc, OnceLock};

static CORE: OnceLock<Arc<AppCore>> = OnceLock::new();

fn core() -> Option<&'static Arc<AppCore>> {
    CORE.get()
}

fn panic_payload_msg(payload: Box<dyn std::any::Any + Send>) -> String {
    if let Some(s) = payload.downcast_ref::<&str>() {
        (*s).to_string()
    } else if let Some(s) = payload.downcast_ref::<String>() {
        s.clone()
    } else {
        "unknown native panic".to_string()
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_sergplayer_lite_CoreBridge_nativeInit(
    mut env: JNIEnv,
    _class: JClass,
    data_dir: JString,
    cache_dir: JString,
    total_ram_mb: jlong,
    is_low_ram: jboolean,
) -> jboolean {
    let res = catch_unwind(AssertUnwindSafe(|| {
        let _ = android_logger::init_once(
            android_logger::Config::default()
                .with_max_level(log::LevelFilter::Warn)
                .with_tag("sergcore"),
        );
        if CORE.get().is_some() {
            return 1;
        }
        let data: String = env
            .get_string(&data_dir)
            .map(|s| s.into())
            .unwrap_or_default();
        let cache: String = env
            .get_string(&cache_dir)
            .map(|s| s.into())
            .unwrap_or_default();
        match AppCore::init(&data, &cache, total_ram_mb.max(512) as u64, is_low_ram != 0) {
            Ok(c) => {
                let _ = CORE.set(c);
                1
            }
            Err(e) => {
                log::error!("AppCore::init failed: {e}");
                0
            }
        }
    }));
    match res {
        Ok(v) => v,
        Err(p) => {
            log::error!("AppCore::init panicked: {}", panic_payload_msg(p));
            0
        }
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_sergplayer_lite_CoreBridge_nativeCall(
    mut env: JNIEnv,
    _class: JClass,
    method: JString,
    payload_json: JString,
) -> jni::sys::jstring {
    let m: String = env
        .get_string(&method)
        .map(|s| s.into())
        .unwrap_or_default();
    let p: String = env
        .get_string(&payload_json)
        .map(|s| s.into())
        .unwrap_or_else(|_| "{}".into());

    let out = match catch_unwind(AssertUnwindSafe(|| match core() {
        Some(c) => c.call(&m, &p),
        None => "{\"ok\":false,\"error\":\"Core not initialized\"}".to_string(),
    })) {
        Ok(s) => s,
        Err(payload) => {
            let msg = panic_payload_msg(payload);
            log::error!("nativeCall({m}) panicked: {msg}");
            serde_json::json!({ "ok": false, "error": format!("Internal error: {msg}") }).to_string()
        }
    };
    env.new_string(out)
        .map(|s| s.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_sergplayer_lite_CoreBridge_nativeFetchImageBytes<'a>(
    mut env: JNIEnv<'a>,
    _class: JClass<'a>,
    url: JString<'a>,
) -> jni::sys::jbyteArray {
    let u: String = env.get_string(&url).map(|s| s.into()).unwrap_or_default();
    let Some(c) = core() else {
        return std::ptr::null_mut();
    };
    let fetched = catch_unwind(AssertUnwindSafe(|| {
        c.rt.block_on(c.net.fetch_image_cached(&u))
    }));
    match fetched {
        Ok(Ok(bytes)) => {
            let arr: Result<JByteArray, _> = env.byte_array_from_slice(&bytes);
            arr.map(|a| a.into_raw()).unwrap_or(std::ptr::null_mut())
        }
        _ => std::ptr::null_mut(),
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_sergplayer_lite_CoreBridge_nativeTrimMemory(
    _env: JNIEnv,
    _class: JClass,
    level: jint,
) {
    let _ = catch_unwind(AssertUnwindSafe(|| {
        if let Some(c) = core() {
            c.trim_memory(level);
        }
    }));
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_sergplayer_lite_CoreBridge_nativeShutdown(
    _env: JNIEnv,
    _class: JClass,
) {
    let _ = catch_unwind(AssertUnwindSafe(|| {
        if let Some(c) = core() {
            c.shutdown();
        }
    }));
}
