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

// SAFETY: Exported JNI entrypoint matching `com.sergplayer.lite.CoreBridge.nativeInit`;
// all Rust work and JNI conversions execute inside `catch_unwind` so no panic crosses FFI.
#[expect(unsafe_code, reason = "JNI FFI export")]
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_sergplayer_lite_CoreBridge_nativeInit(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    data_dir: JString<'_>,
    cache_dir: JString<'_>,
    total_ram_mb: jlong,
    is_low_ram: jboolean,
) -> jboolean {
    let res = catch_unwind(AssertUnwindSafe(|| {
        android_logger::init_once(
            android_logger::Config::default()
                .with_max_level(log::LevelFilter::Warn)
                .with_tag("sergcore"),
        );
        if CORE.get().is_some() {
            return 1;
        }
        let data: String = env
            .get_string(&data_dir)
            .map(Into::into)
            .unwrap_or_default();
        let cache: String = env
            .get_string(&cache_dir)
            .map(Into::into)
            .unwrap_or_default();
        let ram_mb = u64::try_from(total_ram_mb).unwrap_or(512).max(512);
        match AppCore::init(&data, &cache, ram_mb, is_low_ram != 0) {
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

// SAFETY: Exported JNI entrypoint matching `com.sergplayer.lite.CoreBridge.nativeCall`;
// all JNI and Rust calls are contained within `catch_unwind`.
#[expect(unsafe_code, reason = "JNI FFI export")]
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_sergplayer_lite_CoreBridge_nativeCall(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    method: JString<'_>,
    payload_json: JString<'_>,
) -> jni::sys::jstring {
    match catch_unwind(AssertUnwindSafe(|| {
        let m: String = env
            .get_string(&method)
            .map(Into::into)
            .unwrap_or_default();
        let p: String = env
            .get_string(&payload_json)
            .map(Into::into)
            .unwrap_or_else(|_| "{}".into());

        let out = match catch_unwind(AssertUnwindSafe(|| match core() {
            Some(c) => c.call(&m, &p),
            None => "{\"ok\":false,\"error\":\"Core not initialized\"}".to_string(),
        })) {
            Ok(s) => s,
            Err(payload) => {
                let msg = panic_payload_msg(payload);
                log::error!("nativeCall({m}) panicked: {msg}");
                "{\"ok\":false,\"error\":\"Internal native error\"}".to_string()
            }
        };
        env.new_string(out)
            .map(JString::into_raw)
            .unwrap_or(std::ptr::null_mut())
    })) {
        Ok(ptr) => ptr,
        Err(payload) => {
            log::error!("nativeCall JNI wrapper panicked: {}", panic_payload_msg(payload));
            std::ptr::null_mut()
        }
    }
}

// SAFETY: Exported JNI entrypoint matching `com.sergplayer.lite.CoreBridge.nativeFetchImageBytes`;
// all JNI and Rust calls are contained within `catch_unwind`.
#[expect(unsafe_code, reason = "JNI FFI export")]
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_sergplayer_lite_CoreBridge_nativeFetchImageBytes<'a>(
    mut env: JNIEnv<'a>,
    _class: JClass<'a>,
    url: JString<'a>,
) -> jni::sys::jbyteArray {
    match catch_unwind(AssertUnwindSafe(|| {
        let u: String = env.get_string(&url).map(Into::into).unwrap_or_default();
        let Some(c) = core() else {
            return std::ptr::null_mut();
        };
        match c.rt.block_on(c.net.fetch_image_cached(&u)) {
            Ok(bytes) => {
                let arr: Result<JByteArray<'_>, _> = env.byte_array_from_slice(&bytes);
                arr.map(JByteArray::into_raw).unwrap_or(std::ptr::null_mut())
            }
            Err(_) => std::ptr::null_mut(),
        }
    })) {
        Ok(ptr) => ptr,
        Err(payload) => {
            log::error!("nativeFetchImageBytes panicked: {}", panic_payload_msg(payload));
            std::ptr::null_mut()
        }
    }
}

// SAFETY: Exported JNI entrypoint matching `com.sergplayer.lite.CoreBridge.nativeTrimMemory`;
// panics are caught and logged before returning to JVM.
#[expect(unsafe_code, reason = "JNI FFI export")]
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_sergplayer_lite_CoreBridge_nativeTrimMemory(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
    level: jint,
) {
    if let Err(payload) = catch_unwind(AssertUnwindSafe(|| {
        if let Some(c) = core() {
            c.trim_memory(level);
        }
    })) {
        log::error!("nativeTrimMemory panicked: {}", panic_payload_msg(payload));
    }
}

// SAFETY: Exported JNI entrypoint matching `com.sergplayer.lite.CoreBridge.nativeShutdown`;
// panics are caught and logged before returning to JVM.
#[expect(unsafe_code, reason = "JNI FFI export")]
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_sergplayer_lite_CoreBridge_nativeShutdown(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
) {
    if let Err(payload) = catch_unwind(AssertUnwindSafe(|| {
        if let Some(c) = core() {
            c.shutdown();
        }
    })) {
        log::error!("nativeShutdown panicked: {}", panic_payload_msg(payload));
    }
}
