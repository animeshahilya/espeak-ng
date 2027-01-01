# eSpeak NG Advanced for NVDA: phrases a natural voice has already said.
# Copyright (C) 2026 animeshahilya
# This file is covered by the GNU General Public License version 2 or later.
# See the file COPYING.txt for more details.

"""The phrase cache, as Android's PiperPhraseCache, in memory and on disk."""

import array
import contextlib
import ctypes
import hashlib
import json
import math
import os
import re
import threading
import time
import zlib
from collections import OrderedDict
from concurrent.futures import ThreadPoolExecutor

FLOAT = 1  # ONNX Runtime's number for the type


def _pack_pcm16(ptr, count):
	"""Quantize float32 samples into (int16 bytes, scale), halving RAM/disk usage."""
	src = array.array("f")
	src.frombytes(ctypes.string_at(ptr, 4 * count))
	peak = 1e-9
	for x in src:
		if not math.isfinite(x):
			continue
		ax = x if x >= 0 else -x
		if ax > peak:
			peak = ax
	scale = peak / 32767.0
	inv = 1.0 / scale
	dst = array.array("h", (0 if not math.isfinite(x) else max(-32767, min(32767, round(x * inv))) for x in src))
	return dst.tobytes(), scale


class CachedAudio:
	"""A phrase cache entry, looking like a model output Tensor to the speech loop.
	Each replay gets its own float32 copy: the treble cut changes audio in place."""

	def __init__(self, data, lead, scale=None):
		if scale is None:
			self.buf = (ctypes.c_float * (len(data) // 4)).from_buffer_copy(data)
		else:
			arr = array.array("h")
			arr.frombytes(data)
			f32 = array.array("f", (x * scale for x in arr))
			self.buf = (ctypes.c_float * len(arr)).from_buffer_copy(f32.tobytes())
		self.lead_samples = lead

	def info(self):
		return [len(self.buf)], FLOAT, ctypes.addressof(self.buf), len(self.buf)


class PhraseCache:
	"""Raw model output of short chunks, replayed when the same chunk comes again.

	Screen readers repeat short phrases ("button", "link", menu names), so a
	repeat skips the model and speaks at once, as on Android (PiperPhraseCache).
	Keyed on everything that shapes the model's output: voice, speaker, model
	speed, style and the chunk itself. Speed, pitch, volume and levelling still
	apply on replay. Chunks up to 3 s, 16 MB in RAM, optional compressed disk tier."""

	MAX_SECONDS = 3.0
	MAX_BYTES = 16 << 20
	_MAGIC = b"NVPC3\n"

	def __init__(self, disk_dir=None, max_disk_bytes=24 << 20, disk_admit_after=2):
		self.entries = OrderedDict()
		self.size = 0
		self.lock = threading.Lock()
		self.hits = self.misses = 0
		self.disk_dir = disk_dir
		self.max_disk_bytes = max_disk_bytes
		self.disk_admit_after = disk_admit_after
		self._seen = OrderedDict()
		self._hashes = OrderedDict()
		self._on_disk = set()
		self._pending_disk = set()
		self._disk_writes = 0
		self._disk_writer = None
		self._closed = False
		# Bumped by forget(): a disk write submitted before its voice was
		# deleted must not recreate the file afterwards.
		self._forget_epoch = 0

	@staticmethod
	def _compute_key_hash(key):
		# Files name their phrase by this hash only, never by its text: they
		# outlive NVDA, and what was spoken must not be readable in them.
		return hashlib.sha256(json.dumps(key, separators=(",", ":"), ensure_ascii=False).encode("utf-8")).hexdigest()

	def _key_hash(self, key):
		with self.lock:
			h = self._hashes.get(key)
			if h is not None:
				self._hashes.move_to_end(key)
				return h
		h = self._compute_key_hash(key)
		with self.lock:
			self._hashes[key] = h
			while len(self._hashes) > 1024:
				self._hashes.popitem(last=False)
		return h

	def _disk_path(self, key, key_hash=None):
		voice_key = str(key[0])
		safe_voice = re.sub(r"[^A-Za-z0-9_.\-]", "_", voice_key)
		h = (key_hash or self._key_hash(key))[:20]
		return os.path.join(self.disk_dir, f"{safe_voice}-{h}.zcache")

	def _read_disk(self, key):
		if not self.disk_dir:
			return None
		key_hash = self._key_hash(key)
		path = self._disk_path(key, key_hash)
		try:
			with open(path, "rb") as f:
				if f.read(len(self._MAGIC)) != self._MAGIC:
					raise ValueError("an older format")  # removed below, written again when heard
				hdr = json.loads(f.readline().decode("utf-8"))
				if hdr["k"] != key_hash:
					return None
				data = zlib.decompress(f.read())
			if len(data) == 0 or len(data) % 2 != 0 or len(data) > int(2 * 48000 * self.MAX_SECONDS):
				return None
			scale = float(hdr["s"])
			if not math.isfinite(scale) or scale <= 0:
				return None
			return data, int(hdr.get("l", 0)), scale
		except Exception:
			with contextlib.suppress(OSError):
				os.remove(path)
			with self.lock:
				self._on_disk.discard(path)  # so it is written again
			return None

	def _write_disk_async(self, key, data, lead, scale):
		if not self.disk_dir:
			return
		key_hash = self._key_hash(key)
		path = self._disk_path(key, key_hash)
		with self.lock:
			if self._closed or path in self._pending_disk or path in self._on_disk:
				return
			self._pending_disk.add(path)
			epoch = self._forget_epoch
			if self._disk_writer is None:
				self._disk_writer = ThreadPoolExecutor(max_workers=1, thread_name_prefix="espeakAdvanced.cache")
			writer = self._disk_writer

		def work():
			trim = False
			tmp = f"{path}.{threading.get_ident()}.tmp"
			try:
				os.makedirs(self.disk_dir, exist_ok=True)
				hdr = json.dumps({"k": key_hash, "l": lead, "s": scale}, separators=(",", ":")).encode("utf-8")
				payload = self._MAGIC + hdr + b"\n" + zlib.compress(data, level=3)
				with open(tmp, "wb") as out:
					out.write(payload)
				with self.lock:
					# A submitted write finishes even when close() follows it
					# (shutdown waits for it); only forget() cancels it.
					still_wanted = self._forget_epoch == epoch
				if still_wanted:
					os.replace(tmp, path)
					with self.lock:
						self._on_disk.add(path)
						self._disk_writes += 1
						trim = self._disk_writes % 20 == 1  # the first too: many sessions write only a few
				else:
					with contextlib.suppress(OSError):
						os.remove(tmp)
				if trim:
					self._trim_disk()
			except Exception:
				with contextlib.suppress(OSError):
					os.remove(tmp)
			finally:
				with self.lock:
					self._pending_disk.discard(path)

		try:
			writer.submit(work)
		except RuntimeError:
			# close() shut the pool down between the check and the submit:
			# the phrase simply is not kept on disk this time.
			with self.lock:
				self._pending_disk.discard(path)

	def _trim_disk(self):
		if not self.disk_dir or not os.path.isdir(self.disk_dir):
			return
		files = []
		total = 0
		for name in os.listdir(self.disk_dir):
			p = os.path.join(self.disk_dir, name)
			try:
				st = os.stat(p)
				if name.endswith(".tmp") and time.time() - st.st_mtime > 3600:
					os.remove(p)  # NVDA ended while it was written
			except OSError:
				continue
			if not name.endswith(".zcache"):
				continue
			files.append((st.st_mtime, st.st_size, p))
			total += st.st_size
		if total <= self.max_disk_bytes:
			return
		files.sort()
		for _m, sz, p in files:
			if total <= self.max_disk_bytes:
				break
			try:
				os.remove(p)
				total -= sz
				with self.lock:
					self._on_disk.discard(p)
			except OSError:
				pass

	def _keep(self, key, entry):
		"""An entry into memory as the newest, the oldest ones out; under the lock."""
		old = self.entries.pop(key, None)
		if old:
			self.size -= len(old[0])
		self.entries[key] = entry
		self.size += len(entry[0])
		while self.size > self.MAX_BYTES and self.entries:
			gone, _lead, _scale = self.entries.popitem(last=False)[1]
			self.size -= len(gone)

	def _heard_enough(self, key):
		"""Count a phrase as heard once more: whether it is worth a file now. Under the lock."""
		if not self.disk_dir:
			return False
		n = self._seen.pop(key, 0) + 1
		self._seen[key] = n
		while len(self._seen) > 256:
			self._seen.popitem(last=False)
		return n >= self.disk_admit_after

	def has(self, key):
		with self.lock:
			return key in self.entries

	def get(self, key):
		to_write = None
		key_hash = None
		check_disk = False
		epoch = 0
		with self.lock:
			hit = self.entries.get(key)
			if hit is None and self.disk_dir:
				check_disk = True
				epoch = self._forget_epoch
		if check_disk:
			loaded = self._read_disk(key)
			key_hash_loaded = self._key_hash(key) if loaded is not None else None
			with self.lock:
				if loaded is not None and self._forget_epoch == epoch:
					self._on_disk.add(self._disk_path(key, key_hash_loaded))
					self._keep(key, loaded)
				hit = self.entries.get(key)
		with self.lock:
			if hit is None:
				self.misses += 1
				return None
			self.entries.move_to_end(key)
			self.hits += 1
			if self._heard_enough(key):
				key_hash = self._hashes.get(key)
				if key_hash is None:
					to_write = hit
				else:
					p = self._disk_path(key, key_hash)
					if p not in self._on_disk and p not in self._pending_disk:
						to_write = hit
		if to_write is not None:
			p = self._disk_path(key)
			if os.path.isfile(p):
				with self.lock:
					self._on_disk.add(p)
			else:
				self._write_disk_async(key, *to_write)
		return CachedAudio(*hit)

	def put(self, key, audio, rate):
		_shape, type, ptr, count = audio.info()
		if type != FLOAT or not ptr or count <= 0 or count > rate * self.MAX_SECONDS:
			return
		data, scale = _pack_pcm16(ptr, count)
		lead = getattr(audio, "lead_samples", 0)
		with self.lock:
			self._keep(key, (data, lead, scale))
			write_disk = self._heard_enough(key)
		if write_disk:
			self._write_disk_async(key, data, lead, scale)

	@staticmethod
	def _matches_voice(filename, prefix):
		return (filename.startswith(prefix) and filename.endswith(".zcache")
			and len(filename) == len(prefix) + 27)  # 20-char hex hash + ".zcache"

	def forget(self, voice_key=None, disk=True):
		"""Drop a voice's phrases (every voice's when None). disk=False when the
		voice is only unloaded: its files stay for the next start."""
		disk_dir = self.disk_dir if disk else None
		prefix = None if voice_key is None else re.sub(r"[^A-Za-z0-9_.\-]", "_", str(voice_key)) + "-"
		with self.lock:
			if disk:
				self._forget_epoch += 1
				if prefix is None:
					self._on_disk.clear()
				else:
					self._on_disk = {p for p in self._on_disk if not self._matches_voice(os.path.basename(p), prefix)}
			for k in [k for k in self.entries if voice_key is None or k[0] == voice_key]:
				self.size -= len(self.entries.pop(k)[0])
			for k in [k for k in self._seen if voice_key is None or k[0] == voice_key]:
				self._seen.pop(k)
			for k in [k for k in self._hashes if voice_key is None or k[0] == voice_key]:
				self._hashes.pop(k)
		if disk_dir and os.path.isdir(disk_dir):
			for name in os.listdir(disk_dir):
				if name.endswith(".zcache") and (prefix is None or self._matches_voice(name, prefix)):
					with contextlib.suppress(OSError):
						os.remove(os.path.join(disk_dir, name))

	def reopen(self):
		"""Natural voices were switched on again after close()."""
		with self.lock:
			self._closed = False

	def close(self):
		with self.lock:
			self._closed = True
			writer = self._disk_writer
			self._disk_writer = None
		if writer is not None:
			writer.shutdown(wait=True)
