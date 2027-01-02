//! Phonon TTS native runtime.
//!
//! - Android (`libphonon.so`): JNI bindings in `jni.rs`.
//! - Desktop (`phonon.dll`): C ABI bindings in `capi.rs`.

mod core;

#[cfg(target_os = "android")]
mod jni;

#[cfg(not(target_os = "android"))]
mod capi;
