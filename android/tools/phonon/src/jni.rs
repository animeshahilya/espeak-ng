//! Android JNI bindings for com.animeshahilya.espeakng.piper.Phonon.

use crate::core::{Failure, PhononEngine, Source};
use jni::JNIEnv;
use jni::objects::{JClass, JMethodID, JObject, JString, JValue};
use jni::signature::{Primitive, ReturnType};
use jni::sys::{jboolean, jint, jlong};
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::sync::Mutex;

/// Runs `work`; an error or a panic becomes an IOException (unless Java threw one already).
fn guarded<T>(env: &mut JNIEnv, failed: T, work: impl FnOnce(&mut JNIEnv) -> Result<T, Failure>) -> T {
    let message = match catch_unwind(AssertUnwindSafe(|| work(env))) {
        Ok(Ok(value)) => return value,
        Ok(Err(e)) => e.to_string(),
        Err(_) => "the engine panicked".to_string(),
    };
    if !env.exception_check().unwrap_or(true) {
        let _ = env.throw_new("java/io/IOException", message);
    }
    failed
}

fn push_frame(env: &mut JNIEnv, frames: &JObject, frame_method: JMethodID, audio: &[f32]) -> Result<bool, Failure> {
    let samples = env.new_float_array(audio.len() as i32)?;
    env.set_float_array_region(&samples, 0, audio)?;
    // SAFETY: `frame_method` was resolved on `frames`' own class with signature `([F)Z`.
    let more = unsafe {
        env.call_method_unchecked(
            frames,
            frame_method,
            ReturnType::Primitive(Primitive::Boolean),
            &[JValue::Object(&samples).as_jni()],
        )
    }?
    .z()?;
    env.delete_local_ref(samples)?;
    Ok(more)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_animeshahilya_espeakng_piper_Phonon_nativeLoad(
    mut env: JNIEnv,
    _: JClass,
    model: JString,
    config: JString,
    tokenizer: JString,
    language: JString,
    threads: jint,
) -> jlong {
    guarded(&mut env, 0, |env| {
        let model: String = env.get_string(&model)?.into();
        let config: String = env.get_string(&config)?.into();
        let tokenizer: String = env.get_string(&tokenizer)?.into();
        let language: String = env.get_string(&language)?.into();
        let engine = PhononEngine::load(Source { model, config, tokenizer }, &language, threads.max(1) as usize)?;
        Ok(Box::into_raw(Box::new(Mutex::new(engine))) as jlong)
    })
}

/// Every 80 ms of audio goes to `frames` as it is made; false from it stops the text.
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_animeshahilya_espeakng_piper_Phonon_nativeSpeak(
    mut env: JNIEnv,
    _: JClass,
    handle: jlong,
    voice: JString,
    language: JString,
    text: JString,
    frames: JObject,
) -> jboolean {
    guarded(&mut env, 0, |env| {
        let voice: String = env.get_string(&voice)?.into();
        let language: String = env.get_string(&language)?.into();
        let text: String = env.get_string(&text)?.into();
        // SAFETY: Phonon.java passes what nativeLoad returned and frees it only after the last call.
        let engine = unsafe { &*(handle as *const Mutex<PhononEngine>) };
        let mut engine = engine.lock().unwrap_or_else(|e| e.into_inner());
        let frames_class = env.get_object_class(&frames)?;
        let frame_method = env.get_method_id(frames_class, "frame", "([F)Z")?;
        let mut cb_err: Option<Failure> = None;
        let ok = engine.speak(&voice, &language, &text, |audio| {
            match push_frame(env, &frames, frame_method, audio) {
                Ok(more) => more,
                Err(e) => {
                    cb_err = Some(e);
                    false
                }
            }
        })?;
        if let Some(e) = cb_err {
            return Err(e);
        }
        Ok(jboolean::from(ok))
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_animeshahilya_espeakng_piper_Phonon_nativeFree(
    _: JNIEnv,
    _: JClass,
    handle: jlong,
) {
    if handle != 0 {
        // SAFETY: as in nativeSpeak; Phonon.java forgets the handle after this call.
        let _ = catch_unwind(|| drop(unsafe { Box::from_raw(handle as *mut Mutex<PhononEngine>) }));
    }
}
