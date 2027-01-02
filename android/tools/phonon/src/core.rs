//! Shared Phonon engine logic for Android JNI (jni.rs) and desktop C ABI (capi.rs).

use ptts::checkpoint::read_config;
use ptts::preprocess::{Lang, Normalize};
use ptts::synth::{DeviceKind, Quant, Session, SpeechOptions, Synth, SynthBuilder};
use std::collections::HashSet;
use std::path::Path;
use std::sync::OnceLock;
use xn::quantized::{GgmlDType, gguf_file};

pub type Failure = Box<dyn std::error::Error>;

/// Most `(voice, language)` sessions kept warm at once; each holds a pre-sized KV cache.
const MAX_SESSIONS: usize = 2;

/// Where a model came from, to open it again in another language.
pub struct Source {
    pub model: String,
    pub config: String,
    pub tokenizer: String,
}

struct SessionEntry {
    voice: String,
    language: String,
    session: Session,
}

pub struct PhononEngine {
    synth: Synth,
    source: Source,
    /// Detected once at load (avoids re-parsing the GGUF header when switching languages).
    quant: Quant,
    /// The language the model was told it speaks, for one of several languages that must be told.
    told: Option<String>,
    /// Voice files already read, by path, which is also their name in `synth`.
    voices: HashSet<String>,
    /// Bounded MRU cache of per-(voice, language) sessions (linear scan: zero allocation on hit).
    sessions: Vec<SessionEntry>,
}

/// The engine's worker threads, once per process, at audio priority as the app's own speech threads.
pub fn start_threads(threads: usize) {
    static POOL_WIDTH: OnceLock<usize> = OnceLock::new();
    POOL_WIDTH.get_or_init(|| {
        let threads = threads.max(1);
        xn::set_num_threads(threads);
        let config = xn::threadpool::PoolConfig { workers: threads - 1, spin_budget: None };
        xn::threadpool::start_pool_with(config, |job| {
            let _ = std::thread::Builder::new().name("phonon-worker".into()).spawn(move || {
                #[cfg(target_os = "android")]
                unsafe {
                    libc::setpriority(libc::PRIO_PROCESS, 0, -16);
                }
                #[cfg(windows)]
                {
                    // THREAD_PRIORITY_ABOVE_NORMAL (1) without extra crate dependencies.
                    unsafe extern "system" {
                        fn GetCurrentThread() -> *mut core::ffi::c_void;
                        fn SetThreadPriority(thread: *mut core::ffi::c_void, priority: i32) -> i32;
                    }
                    unsafe {
                        SetThreadPriority(GetCurrentThread(), 1);
                    }
                }
                job();
            });
        })
    });
}

/// How numbers and symbols are read; a language the engine does not know (a model somebody
/// trained further) gets its text as it is.
pub fn reading(language: &str) -> Normalize {
    language.parse::<Lang>().map_or(Normalize::OFF, Normalize::for_lang)
}

/// The 8 bits Gradium's model.q8.gguf has, or the 4 of its model.q4k.gguf.
fn bits(model: &str) -> Result<Quant, Failure> {
    let content = gguf_file::Content::read(&mut std::io::BufReader::new(std::fs::File::open(model)?))?;
    let small = content.tensor_infos.values().any(|t| t.ggml_dtype == GgmlDType::Q4K);
    Ok(if small { Quant::Q4k } else { Quant::Q80 })
}

fn speech_options(voice: &str, language: &str) -> SpeechOptions {
    // The same text sounds the same each time: the phrase cache relies on it.
    SpeechOptions::default()
        .voice(voice)
        .temperature(0.3)
        .seed(0)
        .normalize(reading(language))
}

fn build(source: &Source, quant: Quant, language: &str) -> Result<(Synth, Option<String>), Failure> {
    let config = read_config(&source.config)?;
    let told = config.conditioners.iter().any(|c| c.name() == "lang").then(|| language.to_string());
    let synth = SynthBuilder::new(config, &source.model, reading(language))
        .tokenizer_file(&source.tokenizer)
        .quant(quant)
        .device(DeviceKind::Cpu)
        // Galaxy S25 Ultra, one core: first sound of a word 112 -> 42 ms, 190 -> 143 MB;
        // the audio differs by 33 dB below the speech, and is understood as well.
        .quantize_mimi(true)
        .inline_decode(true)
        .temperature(0.3)
        .build()?;
    Ok((synth, told))
}

impl PhononEngine {
    pub fn load(source: Source, language: &str, threads: usize) -> Result<Self, Failure> {
        start_threads(threads);
        let quant = bits(&source.model)?;
        let (synth, told) = build(&source, quant, language)?;
        Ok(Self {
            synth,
            source,
            quant,
            told,
            voices: HashSet::new(),
            sessions: Vec::with_capacity(MAX_SESSIONS),
        })
    }

    fn session_index(&mut self, voice: &str, language: &str) -> Option<usize> {
        if let Some(pos) = self.sessions.iter().position(|e| e.voice == voice && e.language == language) {
            if pos != 0 {
                let entry = self.sessions.remove(pos);
                self.sessions.insert(0, entry);
            }
            return Some(0);
        }
        let options = speech_options(voice, language);
        let session = self.synth.session_default(&options).ok()?;
        if self.sessions.len() >= MAX_SESSIONS {
            self.sessions.pop();
        }
        self.sessions.insert(0, SessionEntry {
            voice: voice.to_string(),
            language: language.to_string(),
            session,
        });
        Some(0)
    }

    /// Streams 80 ms audio frames to `on_frame`; returning `false` stops early.
    /// Returns `Ok(true)` if the full text completed, `Ok(false)` if stopped.
    pub fn speak(
        &mut self,
        voice: &str,
        language: &str,
        text: &str,
        mut on_frame: impl FnMut(&[f32]) -> bool,
    ) -> Result<bool, Failure> {
        if self.told.as_ref().is_some_and(|told| told != language) {
            (self.synth, self.told) = build(&self.source, self.quant, language)?;
            self.voices.clear();
            self.sessions.clear();
        }
        if !self.voices.contains(voice) {
            self.synth.add_voice_file(voice, Path::new(voice))?;
            self.voices.insert(voice.to_string());
        }
        let stream = match self.session_index(voice, language) {
            Some(i) => match self.sessions[i].session.stream_seeded(text, 0) {
                Ok(s) => s,
                Err(_) => self.synth.stream_with(text, &speech_options(voice, language))?,
            },
            None => self.synth.stream_with(text, &speech_options(voice, language))?,
        };
        for audio in stream {
            let audio: Vec<f32> = audio?;
            if !on_frame(&audio) {
                return Ok(false);
            }
        }
        Ok(true)
    }
}
