"""Check natural voices outside NVDA: install voices, speak, write WAV files.

64-bit Python, after buildEngine.py (or a build-nvda x64 DLL):

	python tests/checkNatural.py STORE_DIR OUT_DIR [voice key ...]

Downloads ONNX Runtime and the voices into STORE_DIR (a scratch folder, not
NVDA's), speaks a sentence with each through the add-on's own code and the
engine DLL, and reports load and render times.
"""

import ctypes
import os
import sys
import time
import wave

HERE = os.path.dirname(os.path.abspath(__file__))
ADDON = os.path.join(os.path.dirname(HERE), "addon")
PACKAGE = os.path.join(ADDON, "synthDrivers", "espeakAdvanced")
sys.path.insert(0, PACKAGE)

import natural  # noqa: E402
import naturalStore  # noqa: E402

SAMPLES = {
	"en": "Hello! The quick brown fox jumps over the lazy dog, and the meeting starts at noon.",
	"hi": "नमस्ते, आज मौसम बहुत अच्छा है। क्या आप चाय पिएंगे?",
	"ur": "آج موسم بہت اچھا ہے۔ کیا آپ چائے پئیں گے؟",
	"de": "Guten Tag! Das Wetter in Deutschland ist heute schön.",
	"it": "Impostazioni della famiglia. Oggi c'è un messaggio nuovo.",
	"fa": "سلام، امروز هوا خیلی خوب است. پیام تازه دارید.",
	"ja": "こんにちは。今日は天気がとても良いです。新しいメッセージが3件あります。",
	"vi": "Xin chào, hôm nay trời rất đẹp. Bạn có một tin nhắn mới.",
	"kn": "ನಮಸ್ಕಾರ, ಇಂದು ಹವಾಮಾನ ತುಂಬಾ ಚೆನ್ನಾಗಿದೆ.",
}
DEFAULT = [
	"en_US-amy-medium", "en_IN-rahul-medium", "en_US-kitten_vincent-medium", "en_US-tiny_voca_f2-medium",
	"en_US-pocket_alba-medium", "hi_IN-priyamvada-medium", "hi_IN-kitten_ananya-medium", "ur_PK-tiny_urdu-medium",
	"de_DE-kitten_lukas-medium", "kn_IN-chetan-medium",
]


def speech_rms(pcm):
	"""RMS of the 256-sample frames that hold speech, as natural.c's nv_level measures."""
	samples = memoryview(bytes(pcm)).cast("h")
	frames = [samples[i: i + 256] for i in range(0, len(samples), 256)]
	energy = [sum(x * x for x in f) / len(f) for f in frames if len(f)]
	top = max((abs(x) for x in samples), default=0)
	speech = [e for e in energy if e > top * top / 400]
	return (sum(speech) / len(speech)) ** 0.5 / 32768 if speech else 0


def report_espeak(dll, rate, out):
	"""eSpeak's own level at NVDA's default volume, the level natural voices aim for."""
	pcm = bytearray()
	callback_type = ctypes.CFUNCTYPE(ctypes.c_int, ctypes.POINTER(ctypes.c_short), ctypes.c_int, ctypes.c_void_p)

	def callback(wav, n, events):
		if wav and n:
			pcm.extend(ctypes.string_at(wav, 2 * n))
		return 0

	keep = callback_type(callback)
	dll.espeak_SetSynthCallback(keep)
	dll.espeak_SetParameter(3, 100, 0)  # espeakVOLUME, as NVDA's default
	text = SAMPLES["en"].encode()
	dll.espeak_Synth(text, len(text) + 1, 0, 0, 0, 1, None, None)
	with wave.open(os.path.join(out, "espeak.wav"), "wb") as w:
		w.setnchannels(1)
		w.setsampwidth(2)
		w.setframerate(rate)
		w.writeframes(bytes(pcm))
	print(f"eSpeak: speech rms {speech_rms(pcm):.3f}")


def main():
	store_dir, out = sys.argv[1], sys.argv[2]
	keys = sys.argv[3:] or DEFAULT
	os.makedirs(out, exist_ok=True)
	dll_path = os.environ.get("ESPEAK_DLL") or os.path.join(PACKAGE, "x64", "espeak-ng.dll")
	dll = ctypes.cdll.LoadLibrary(dll_path)
	data = os.fsencode(os.path.join(ADDON, "synthDrivers"))
	rate = dll.espeak_Initialize(2, 300, data, 0x8000)  # AUDIO_OUTPUT_SYNCHRONOUS, DONT_EXIT
	assert rate > 0, rate
	dll.espeak_SetVoiceByName(b"en")
	report_espeak(dll, rate, out)
	store = naturalStore.Store(store_dir)
	engine = natural.Engine(dll, store)
	for key in keys:
		if key not in store.voices:
			print(f"{key}: not in the catalog")
			continue
		if not store.is_installed(key):
			t = time.time()
			store.install(key)
			print(f"{key}: installed in {time.time() - t:.1f} s")
		lang = key.split("_")[0]
		text = SAMPLES.get(lang, SAMPLES["en"])
		t = time.time()
		engine.voice(key)
		load = time.time() - t
		pcm = bytearray()
		first = []
		t = time.time()

		def feed(b):
			if not first:
				first.append(time.time() - t)
			pcm.extend(b)

		engine.speak(key, text, rate, 1.0, 1.0, 1.0, feed, lambda: False)
		took = time.time() - t
		secs = len(pcm) / 2 / rate
		path = os.path.join(out, key + ".wav")
		with wave.open(path, "wb") as w:
			w.setnchannels(1)
			w.setsampwidth(2)
			w.setframerate(rate)
			w.writeframes(bytes(pcm))
		rms = speech_rms(pcm)
		print(f"{key}: load {load:.2f} s, first audio {first[0] if first else 0:.2f} s, "
			f"{secs:.1f} s audio in {took:.2f} s, rms {rms:.3f}")
		engine.unload(key)
	# eSpeak itself still speaks with its voice afterwards.
	cur = dll.espeak_GetCurrentVoice
	cur.restype = ctypes.POINTER(ctypes.c_char_p)
	print("eSpeak voice after:", ctypes.cast(cur(), ctypes.POINTER(ctypes.c_char_p))[0])


if __name__ == "__main__":
	main()
