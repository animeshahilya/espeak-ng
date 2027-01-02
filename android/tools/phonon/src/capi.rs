//! C ABI for desktop hosts (NVDA add-on on Windows x64, zero JNI dependency).
//!
//! All strings are UTF-8. Every entry point catches panics and reports errors
//! through `err` / `err_len` (when non-null).

use crate::core::{Failure, PhononEngine, Source};
use std::ffi::{CStr, c_char, c_int, c_void};
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::sync::Mutex;

/// Audio frame callback: returns non-zero to continue, 0 to stop early.
pub type FrameCallback = Option<unsafe extern "C" fn(samples: *const f32, count: usize, user: *mut c_void) -> c_int>;

unsafe fn write_err(err: *mut c_char, err_len: usize, msg: &str) {
    if err.is_null() || err_len == 0 {
        return;
    }
    let bytes = msg.as_bytes();
    let n = bytes.len().min(err_len - 1);
    unsafe {
        std::ptr::copy_nonoverlapping(bytes.as_ptr(), err as *mut u8, n);
        *err.add(n) = 0;
    }
}

unsafe fn cstr(ptr: *const c_char, label: &str) -> Result<String, Failure> {
    if ptr.is_null() {
        return Err(format!("{label} is null").into());
    }
    Ok(unsafe { CStr::from_ptr(ptr) }.to_str()?.to_string())
}

fn guarded<T>(err: *mut c_char, err_len: usize, failed: T, work: impl FnOnce() -> Result<T, Failure>) -> T {
    match catch_unwind(AssertUnwindSafe(work)) {
        Ok(Ok(value)) => value,
        Ok(Err(e)) => {
            unsafe { write_err(err, err_len, &e.to_string()) };
            failed
        }
        Err(_) => {
            unsafe { write_err(err, err_len, "the engine panicked") };
            failed
        }
    }
}

/// Returns 1 if this library was compiled with AVX2 kernels enabled, else 0.
#[unsafe(no_mangle)]
pub extern "C" fn phonon_has_avx2() -> c_int {
    if cfg!(target_feature = "avx2") { 1 } else { 0 }
}

/// Returns 1 if the ABI is available (version tag).
#[unsafe(no_mangle)]
pub extern "C" fn phonon_abi_version() -> c_int {
    1
}

/// Loads a Phonon model. Returns an opaque handle or NULL on failure.
#[unsafe(no_mangle)]
pub extern "C" fn phonon_load(
    model: *const c_char,
    config: *const c_char,
    tokenizer: *const c_char,
    language: *const c_char,
    threads: c_int,
    err: *mut c_char,
    err_len: usize,
) -> *mut c_void {
    guarded(err, err_len, std::ptr::null_mut(), || {
        let model = unsafe { cstr(model, "model") }?;
        let config = unsafe { cstr(config, "config") }?;
        let tokenizer = unsafe { cstr(tokenizer, "tokenizer") }?;
        let language = unsafe { cstr(language, "language") }?;
        let engine = PhononEngine::load(Source { model, config, tokenizer }, &language, threads.max(1) as usize)?;
        Ok(Box::into_raw(Box::new(Mutex::new(engine))) as *mut c_void)
    })
}

/// Streams 80 ms float32 frames to `cb`. Returns 1 finished, 0 stopped, -1 error.
#[unsafe(no_mangle)]
pub extern "C" fn phonon_speak(
    handle: *mut c_void,
    voice: *const c_char,
    language: *const c_char,
    text: *const c_char,
    cb: FrameCallback,
    user: *mut c_void,
    err: *mut c_char,
    err_len: usize,
) -> c_int {
    guarded(err, err_len, -1, || {
        if handle.is_null() {
            return Err("handle is null".into());
        }
        let cb = cb.ok_or("callback is null")?;
        let voice = unsafe { cstr(voice, "voice") }?;
        let language = unsafe { cstr(language, "language") }?;
        let text = unsafe { cstr(text, "text") }?;
        let engine = unsafe { &*(handle as *const Mutex<PhononEngine>) };
        let mut engine = engine.lock().unwrap_or_else(|e| e.into_inner());
        let ok = engine.speak(&voice, &language, &text, |audio| {
            unsafe { cb(audio.as_ptr(), audio.len(), user) != 0 }
        })?;
        Ok(if ok { 1 } else { 0 })
    })
}

#[unsafe(no_mangle)]
pub extern "C" fn phonon_free(handle: *mut c_void) {
    if !handle.is_null() {
        let _ = catch_unwind(|| drop(unsafe { Box::from_raw(handle as *mut Mutex<PhononEngine>) }));
    }
}
