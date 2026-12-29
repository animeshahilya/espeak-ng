//! JNI for com.animeshahilya.espeakng.piper.Pocket: Kyutai's Pocket TTS in the same engine.
//! Java prepares the text and makes the tokens; a voice is the model's memory after hearing it.

use crate::{Failure, guarded, start_threads};
use jni::JNIEnv;
use jni::objects::{JClass, JIntArray, JObject, JString, JValue};
use jni::sys::{jboolean, jfloat, jint, jlong};
use ptts::flow_lm::{NormalRng, StepInput};
use ptts::loader::load_weights;
use ptts::transformer::LayerAttentionState;
use ptts::tts_model::{TTSConfig, TTSModel, TTSState};
use std::collections::HashMap;
use std::panic::catch_unwind;
use std::path::Path;
use std::sync::Mutex;
use xn::{CPU, CpuDevice, Tensor, quantized::Q80F32};

/// The tokens come from Java.
struct NoTokenizer;

impl ptts::Tokenizer for NoTokenizer {
    fn encode(&self, _: &str) -> xn::Result<Vec<u32>> {
        xn::bail!("no tokenizer")
    }

    fn decode(&self, _: &[u32]) -> xn::Result<String> {
        xn::bail!("no tokenizer")
    }
}

/// The model's memory with the voice at its start; what is said goes after `heard` and is
/// written over by the next text, so nothing is copied to start one.
struct Voice {
    state: TTSState<Q80F32>,
    heard: usize,
    room: usize,
}

struct Engine {
    model: TTSModel<Q80F32>,
    /// Layers, heads, and numbers a head.
    shape: (usize, usize, usize),
    /// By file.
    voices: HashMap<String, Voice>,
}

/// Room for the longest text the app sends at once (50 tokens and the 234 frames it may take);
/// more makes a voice's memory grow.
const ROOM: usize = 288;

fn load(model: &str, config: &str, threads: usize) -> Result<Engine, Failure> {
    start_threads(threads);
    let config: TTSConfig = serde_json::from_str(config)?;
    let lm = &config.flow_lm;
    let shape = (lm.num_layers, lm.num_heads, lm.attn_dim.unwrap_or(lm.d_model) / lm.num_heads);
    // Only the text model in 8 bits: the audio decoder is small, and in 8 bits it was no faster
    // on a Galaxy S25 Ultra and was understood a little less well.
    let weights = load_weights::<Q80F32>(Path::new(model), &CPU)?;
    let model = TTSModel::load(&weights, Box::new(NoTokenizer), &config, &HashMap::new())?;
    Ok(Engine { model, shape, voices: HashMap::new() })
}

impl Engine {
    /// voice.bin: float16, [layers, keys and values, 1, positions, heads, numbers a head].
    fn read_voice(&self, path: &str) -> Result<Voice, Failure> {
        let (layers, heads, size) = self.shape;
        let bytes = std::fs::read(path)?;
        let numbers: Vec<f32> = bytes
            .chunks_exact(2)
            .map(|b| half::f16::from_le_bytes([b[0], b[1]]).to_f32())
            .collect();
        let heard = numbers.len() / (2 * layers * heads * size);
        if heard == 0 || bytes.len() != 4 * layers * heads * size * heard {
            return Err(format!("bad Pocket voice, {} bytes", bytes.len()).into());
        }
        let mut state = self.model.init_flow_lm_state(1, heard + ROOM)?;
        let mut parts = numbers.chunks_exact(heard * heads * size);
        for layer in &mut state.flow_lm_state.transformer_state.layer_states {
            let LayerAttentionState::FlowLm(layer) = layer else { return Err("no text model".into()) };
            for cache in [&mut layer.k_cache, &mut layer.v_cache] {
                let part = parts.next().ok_or("short Pocket voice")?.to_vec();
                cache.slice_set(&Tensor::from_vec(part, (1, heard, heads, size), &CPU)?, 1usize, 0)?;
            }
            layer.current_end = heard;
        }
        Ok(Voice { state, heard, room: ROOM })
    }

    /// `voice` as it was before it said anything, with room for `room` more positions.
    fn fresh(&mut self, path: &str, room: usize) -> Result<&mut TTSState<Q80F32>, Failure> {
        if !self.voices.contains_key(path) {
            let voice = self.read_voice(path)?;
            self.voices.insert(path.to_string(), voice);
        }
        let voice = self.voices.get_mut(path).ok_or("no voice")?;
        let state = &mut voice.state.flow_lm_state;
        for layer in &mut state.transformer_state.layer_states {
            if let LayerAttentionState::FlowLm(layer) = layer {
                layer.current_end = voice.heard;
            }
        }
        if room > voice.room {
            state.transformer_state = state.transformer_state.with_seq_budget(voice.heard + room)?;
            voice.room = room;
        }
        Ok(&mut voice.state)
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_animeshahilya_espeakng_piper_Pocket_nativeLoad(
    mut env: JNIEnv,
    _: JClass,
    model: JString,
    config: JString,
    threads: jint,
) -> jlong {
    guarded(&mut env, 0, |env| {
        let model: String = env.get_string(&model)?.into();
        let config: String = env.get_string(&config)?.into();
        let engine = load(&model, &config, threads.max(1) as usize)?;
        Ok(Box::into_raw(Box::new(Mutex::new(engine))) as jlong)
    })
}

/// Every 80 ms of audio goes to `frames` as it is made; false from it stops the text.
/// The end is not believed before `min_frames`, and `after_end` frames follow it.
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_animeshahilya_espeakng_piper_Pocket_nativeSpeak(
    mut env: JNIEnv,
    _: JClass,
    handle: jlong,
    voice: JString,
    tokens: JIntArray,
    max_frames: jint,
    min_frames: jint,
    after_end: jint,
    temperature: jfloat,
    seed: jlong,
    frames: JObject,
) -> jboolean {
    guarded(&mut env, 0, |env| {
        let voice: String = env.get_string(&voice)?.into();
        let mut ids = vec![0i32; env.get_array_length(&tokens)? as usize];
        env.get_int_array_region(&tokens, 0, &mut ids)?;
        let ids: Vec<u32> = ids.into_iter().map(|id| id as u32).collect();
        // SAFETY: Pocket.java passes what nativeLoad returned and frees it only after the last call.
        let engine = unsafe { &*(handle as *const Mutex<Engine>) };
        // A panic mid-sentence leaves nothing half done: every call starts from the voice alone.
        let mut engine = engine.lock().unwrap_or_else(|e| e.into_inner());
        engine.fresh(&voice, ids.len() + max_frames as usize + 1)?;
        let Engine { model, voices, .. } = &mut *engine;
        let state = &mut voices.get_mut(&voice).ok_or("no voice")?.state;
        model.prompt_text_and_bos(state, &ids)?;
        let mut rng = NormalRng::new(temperature, seed as u64)?;
        let mut decoder = model.init_mimi_state(1)?;
        let mut last: Option<Tensor<f32, CpuDevice>> = None;
        let mut end = None;
        for i in 0..max_frames {
            let input = last.as_ref().map_or(StepInput::Bos { batch: 1 }, StepInput::Latent);
            let (next, ends) = model.generate_step(state, input, &mut rng)?;
            if ends && end.is_none() && i >= min_frames {
                end = Some(i);
            }
            if end.is_some_and(|end| i >= end + after_end) {
                break;
            }
            let mut audio = model.decode_latent(&next, &mut decoder)?.to_vec()?;
            if i == 0 {
                // A fresh decoder puts a small step in its first samples: pocket-tts fades 5 ms in.
                let fade = (model.sample_rate() / 200).min(audio.len());
                for (n, sample) in audio[..fade].iter_mut().enumerate() {
                    *sample *= n as f32 / (fade - 1) as f32;
                }
            }
            let samples = env.new_float_array(audio.len() as i32)?;
            env.set_float_array_region(&samples, 0, &audio)?;
            let more = env.call_method(&frames, "frame", "([F)Z", &[JValue::Object(&samples)])?.z()?;
            env.delete_local_ref(samples)?;
            if !more {
                return Ok(0);
            }
            last = Some(next);
        }
        Ok(1)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_animeshahilya_espeakng_piper_Pocket_nativeFree(_: JNIEnv, _: JClass, handle: jlong) {
    if handle != 0 {
        // SAFETY: as in nativeSpeak; Pocket.java forgets the handle after this call.
        let _ = catch_unwind(|| drop(unsafe { Box::from_raw(handle as *mut Mutex<Engine>) }));
    }
}
