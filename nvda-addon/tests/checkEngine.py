"""Check a built engine DLL outside NVDA: it starts, lists voices and speaks.

Run with a Python of the same bitness as the DLL:
	python tests/checkEngine.py [x64|x86]
It calls the DLL the way NVDA's driver does (synchronous output, wide
characters, SSML and the "don't exit" flag) and prints what each check gave.
"""

import ctypes
import os
import sys

sys.stdout.reconfigure(encoding="utf-8")

HERE = os.path.dirname(os.path.abspath(__file__))
ADDON = os.path.join(os.path.dirname(HERE), "addon")
arch = sys.argv[1] if len(sys.argv) > 1 else ("x64" if ctypes.sizeof(ctypes.c_void_p) == 8 else "x86")
dll = ctypes.cdll.LoadLibrary(os.path.join(ADDON, "synthDrivers", "espeakAdvanced", arch, "espeak-ng.dll"))

AUDIO_OUTPUT_SYNCHRONOUS = 2
espeakINITIALIZE_DONT_EXIT = 0x8000
espeakCHARS_WCHAR = 3
espeakSSML = 0x10


class espeak_VOICE(ctypes.Structure):
	_fields_ = [
		("name", ctypes.c_char_p),
		("languages", ctypes.c_char_p),
		("identifier", ctypes.c_char_p),
		("gender", ctypes.c_byte),
		("age", ctypes.c_byte),
		("variant", ctypes.c_byte),
		("xx1", ctypes.c_byte),
		("score", ctypes.c_int),
		("spare", ctypes.c_void_p),
	]


samples = [0]
SynthCallback = ctypes.CFUNCTYPE(ctypes.c_int, ctypes.POINTER(ctypes.c_short), ctypes.c_int, ctypes.c_void_p)


@SynthCallback
def callback(wav, numsamples, events):
	samples[0] += numsamples
	return 0


rate = dll.espeak_Initialize(
	AUDIO_OUTPUT_SYNCHRONOUS, 300, os.fsencode(os.path.join(ADDON, "synthDrivers")), espeakINITIALIZE_DONT_EXIT
)
assert rate > 0, f"espeak_Initialize failed: {rate}"
dll.espeak_Info.restype = ctypes.c_char_p
print("version", dll.espeak_Info(None).decode(), "sample rate", rate)
dll.espeak_SetSynthCallback(callback)
dll.espeak_ListVoices.restype = ctypes.POINTER(ctypes.POINTER(espeak_VOICE))
voices = dll.espeak_ListVoices(None)
count = 0
while voices[count]:
	count += 1
print("voices", count)

failed = False
for voice, text in [
	("en", "Hello, this is eSpeak NG Advanced."),
	("hi", "नमस्ते, आप कैसे हैं?"),
	("en-in", "The meeting is at ten thirty."),
	("en", "𝐇𝐞𝐥𝐥𝐨"),
	("en", '<speak>Rate <prosody rate="200%">faster</prosody>.</speak>'),
]:
	assert dll.espeak_SetVoiceByName(voice.encode()) == 0, voice
	samples[0] = 0
	flags = espeakCHARS_WCHAR | (espeakSSML if text.startswith("<speak>") else 0)
	result = dll.espeak_Synth(ctypes.c_wchar_p(text), 0, 0, 0, 0, flags, None, None)
	seconds = samples[0] / rate
	print(f"{voice:6} {seconds:5.2f} s  {text}")
	failed |= result != 0 or seconds < 0.2
dll.espeak_Terminate()
sys.exit(1 if failed else 0)
