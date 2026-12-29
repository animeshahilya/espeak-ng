//! JNI for com.animeshahilya.espeakng.piper.Phonon; Pocket's is in pocket.rs.

mod pocket;

use jni::JNIEnv;
use jni::objects::{JClass, JObject, JString, JValue};
use jni::sys::{jboolean, jint, jlong};
use ptts::checkpoint::read_config;
use ptts::preprocess::Lang;
use ptts::synth::{DeviceKind, Quant, SpeechOptions, Synth, SynthBuilder};
use std::collections::HashSet;
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::path::Path;
use std::sync::Mutex;

type Failure = Box<dyn std::error::Error>;

struct Engine {
    synth: Synth,
    /// Voice files already read, by path, which is also their name in `synth`.
    voices: HashSet<String>,
}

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

/// The engine's worker threads, once per process, at audio priority as the app's own speech threads.
fn start_threads(threads: usize) {
    xn::set_num_threads(threads);
    let config = xn::threadpool::PoolConfig { workers: threads - 1, spin_budget: None };
    xn::threadpool::start_pool_with(config, |job| {
        let _ = std::thread::Builder::new().name("phonon-worker".into()).spawn(move || {
            unsafe { libc::setpriority(libc::PRIO_PROCESS, 0, -16) };
            job();
        });
    });
}

fn load(model: &str, config: &str, tokenizer: &str, threads: usize) -> Result<Engine, Failure> {
    start_threads(threads.max(1));
    let synth = SynthBuilder::new(read_config(config)?, model, Lang::En)
        .tokenizer_file(tokenizer)
        .quant(Quant::Q80)
        .device(DeviceKind::Cpu)
        // Galaxy S25 Ultra, one core: first sound of a word 112 -> 42 ms, 190 -> 143 MB;
        // the audio differs by 33 dB below the speech, and is understood as well.
        .quantize_mimi(true)
        .inline_decode(true)
        .temperature(0.3)
        .build()?;
    Ok(Engine { synth, voices: HashSet::new() })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_animeshahilya_espeakng_piper_Phonon_nativeLoad(
    mut env: JNIEnv,
    _: JClass,
    model: JString,
    config: JString,
    tokenizer: JString,
    threads: jint,
) -> jlong {
    guarded(&mut env, 0, |env| {
        let model: String = env.get_string(&model)?.into();
        let config: String = env.get_string(&config)?.into();
        let tokenizer: String = env.get_string(&tokenizer)?.into();
        let engine = load(&model, &config, &tokenizer, threads.max(1) as usize)?;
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
    text: JString,
    frames: JObject,
) -> jboolean {
    guarded(&mut env, 0, |env| {
        let voice: String = env.get_string(&voice)?.into();
        let text: String = env.get_string(&text)?.into();
        // SAFETY: Phonon.java passes what nativeLoad returned and frees it only after the last call.
        let engine = unsafe { &*(handle as *const Mutex<Engine>) };
        // A panic mid-sentence leaves nothing half done: every call starts its own stream.
        let mut engine = engine.lock().unwrap_or_else(|e| e.into_inner());
        if !engine.voices.contains(&voice) {
            engine.synth.add_voice_file(&voice, Path::new(&voice))?;
            engine.voices.insert(voice.clone());
        }
        // The same text sounds the same each time: the app's phrase cache relies on it.
        let options = SpeechOptions::default().voice(&voice).temperature(0.3).seed(0);
        for audio in engine.synth.stream_with(&text, &options)? {
            let audio: Vec<f32> = audio?;
            let samples = env.new_float_array(audio.len() as i32)?;
            env.set_float_array_region(&samples, 0, &audio)?;
            let more = env.call_method(&frames, "frame", "([F)Z", &[JValue::Object(&samples)])?.z()?;
            env.delete_local_ref(samples)?;
            if !more {
                return Ok(0);
            }
        }
        Ok(1)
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
        let _ = catch_unwind(|| drop(unsafe { Box::from_raw(handle as *mut Mutex<Engine>) }));
    }
}
