# eSpeak NG Advanced for NVDA: optional Phonon native runtime (phonon.dll).
# Copyright (C) 2027 animeshahilya
# This file is covered by the GNU General Public License version 2 or later.
# See the file COPYING.txt for more details.

"""ctypes binding for phonon.dll (built from android/tools/phonon, src/capi.rs).

Zero NumPy, zero JNI, zero per-frame Python copies: audio frames arrive as a
raw float32 pointer that feeds directly into natural.py's libsonic pipeline.
No NVDA imports, so it runs cleanly from plain 64-bit Python tests too.
"""

import ctypes
import os
from ctypes import c_char_p, c_int, c_size_t, c_void_p

# Callback: (const float *samples, size_t count, void *user) -> int (0 = stop).
FRAME_CB = ctypes.CFUNCTYPE(c_int, c_void_p, c_size_t, c_void_p)
_ERR_LEN = 512
_PF_AVX2_INSTRUCTIONS_AVAILABLE = 40
_DLL_CACHE = {}


class PhononError(RuntimeError):
	pass


def cpu_has_avx2():
	"""True when Windows reports AVX2 support (Win10/11 Haswell+ CPUs)."""
	try:
		return bool(ctypes.windll.kernel32.IsProcessorFeaturePresent(_PF_AVX2_INSTRUCTIONS_AVAILABLE))
	except Exception:
		return False


def _bind(dll):
	sig = {
		"phonon_abi_version": (c_int, []),
		"phonon_has_avx2": (c_int, []),
		"phonon_load": (c_void_p, [c_char_p, c_char_p, c_char_p, c_char_p, c_int, c_char_p, c_size_t]),
		"phonon_speak": (c_int, [c_void_p, c_char_p, c_char_p, c_char_p, FRAME_CB, c_void_p, c_char_p, c_size_t]),
		"phonon_free": (None, [c_void_p]),
	}
	for name, (res, args) in sig.items():
		fn = getattr(dll, name)
		fn.restype, fn.argtypes = res, args
	return dll


def _error_text(buf):
	return buf.value.decode("utf-8", errors="replace") or "phonon error"


def _load_dll(path):
	key = os.path.normcase(os.path.abspath(path))
	cached = _DLL_CACHE.get(key)
	if cached is not None:
		return cached
	dll = _bind(ctypes.CDLL(path))
	if dll.phonon_abi_version() != 1:
		raise PhononError(f"unsupported phonon.dll ABI version in {path}")
	if dll.phonon_has_avx2() and not cpu_has_avx2():
		raise PhononError("phonon.dll requires AVX2, which this CPU lacks")
	_DLL_CACHE[key] = dll
	return dll


class PhononHandle:
	"""Loaded Phonon model (streams 24 kHz float32 frames via callback)."""

	def __init__(self, path, model, config, tokenizer, language, threads):
		self.dll = _load_dll(path)
		err = ctypes.create_string_buffer(_ERR_LEN)
		self.handle = self.dll.phonon_load(
			model.encode("utf-8"),
			config.encode("utf-8"),
			tokenizer.encode("utf-8"),
			language.encode("utf-8"),
			int(max(1, threads)),
			err,
			len(err),
		)
		if not self.handle:
			raise PhononError(_error_text(err))

	def speak(self, voice, language, text, on_frame):
		"""Streams frames via on_frame(ptr, count) -> bool. Returns True if finished."""
		if not self.handle:
			raise PhononError("Phonon handle is closed")
		err = ctypes.create_string_buffer(_ERR_LEN)

		def trampoline(ptr, count, _user):
			try:
				return 1 if on_frame(ptr, count) else 0
			except BaseException:
				return 0

		cb = FRAME_CB(trampoline)
		rc = self.dll.phonon_speak(
			self.handle,
			voice.encode("utf-8"),
			language.encode("utf-8"),
			text.encode("utf-8"),
			cb,
			None,
			err,
			len(err),
		)
		if rc < 0:
			raise PhononError(_error_text(err))
		return rc == 1

	def close(self):
		handle = getattr(self, "handle", None)
		if handle:
			self.handle = None
			self.dll.phonon_free(handle)

	def __del__(self):
		try:
			self.close()
		except Exception:
			pass
