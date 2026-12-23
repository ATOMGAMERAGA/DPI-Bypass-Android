//! `net.atom.dpibypass.engine.ByeDpiProxy` için JNI köprüsü.

use crate::args;
use crate::engine::{Engine, Stopper};
use crate::sys::errno;
use jni::objects::{JObject, JObjectArray, JString};
use jni::sys::jint;
use jni::JNIEnv;
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::sync::{Mutex, MutexGuard};

/// Aynı anda tek motor çalışır (Kotlin tarafında `EngineOwnership`).
struct Running {
    fd: jint,
    stopper: Stopper,
    /// Kurulmuş ama henüz başlatılmamış motor.
    ready: Option<Engine>,
}

static CURRENT: Mutex<Option<Running>> = Mutex::new(None);

fn current() -> MutexGuard<'static, Option<Running>> {
    CURRENT.lock().unwrap_or_else(|p| p.into_inner())
}

fn log(priority: i32, text: &str) {
    if let Ok(text) = std::ffi::CString::new(text) {
        // SAFETY: her iki dizge de NUL ile biter.
        unsafe { __android_log_write(priority, c"dpicore".as_ptr(), text.as_ptr()) };
    }
}

#[link(name = "log")]
extern "C" {
    fn __android_log_write(prio: i32, tag: *const libc::c_char, text: *const libc::c_char) -> i32;
}

const INFO: i32 = 4;
const ERROR: i32 = 6;

fn read_args(env: &mut JNIEnv, array: &JObjectArray) -> jni::errors::Result<Vec<String>> {
    (0..env.get_array_length(array)?)
        .map(|i| {
            let item = JString::from(env.get_object_array_element(array, i)?);
            let text = env.get_string(&item)?.into();
            env.delete_local_ref(item)?;
            Ok(text)
        })
        .collect()
}

#[no_mangle]
pub extern "system" fn Java_net_atom_dpibypass_engine_ByeDpiProxy_jniCreateSocketWithCommandLine(
    mut env: JNIEnv,
    _this: JObject,
    array: JObjectArray,
) -> jint {
    let engine = read_args(&mut env, &array)
        .map_err(|e| e.to_string())
        .and_then(|a| args::parse(&a))
        .and_then(|p| Engine::bind(p).map_err(|e| format!("dinleme soketi: {e}")));
    match engine {
        Ok(engine) => {
            let fd = engine.listen_fd();
            *current() = Some(Running { fd, stopper: engine.stopper(), ready: Some(engine) });
            fd
        }
        Err(e) => {
            log(ERROR, &e);
            -1
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_net_atom_dpibypass_engine_ByeDpiProxy_jniStartProxy(_env: JNIEnv, _this: JObject, fd: jint) -> jint {
    let Some(engine) = current().as_mut().filter(|r| r.fd == fd).and_then(|r| r.ready.take()) else {
        return -libc::EBADF;
    };
    log(INFO, "motor başladı");
    // Beklenmeyen bir hata uygulamayı düşürmesin: motor durmuş sayılır, servis yeniden kurar.
    let result = catch_unwind(AssertUnwindSafe(|| engine.run()));
    let mut slot = current();
    if slot.as_ref().is_some_and(|r| r.fd == fd && r.ready.is_none()) {
        *slot = None;
    }
    match result {
        Ok(Ok(())) => 0,
        Ok(Err(e)) => {
            log(ERROR, &format!("olay döngüsü: {e}"));
            -errno(&e)
        }
        Err(_) => {
            log(ERROR, "motor beklenmedik biçimde durdu");
            -1
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_net_atom_dpibypass_engine_ByeDpiProxy_jniStopProxy(_env: JNIEnv, _this: JObject, fd: jint) -> jint {
    if let Some(running) = current().as_ref().filter(|r| r.fd == fd) {
        running.stopper.stop();
    }
    0
}
