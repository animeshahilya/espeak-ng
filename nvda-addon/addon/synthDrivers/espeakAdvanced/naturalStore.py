# eSpeak NG Advanced for NVDA: natural voice files.
# Copyright (C) 2026 animeshahilya
# This file is covered by the GNU General Public License version 2 or later.
# See the file COPYING.txt for more details.

"""Natural voice files: the bundled catalog, downloads and ONNX Runtime.

No NVDA imports, so it also runs from a plain 64-bit Python (tests). Every
file is checked against the MD5 the catalog pins (ONNX Runtime against a
SHA-256) before it is moved into place, so a broken or changed download is
never loaded.

ONNX Runtime comes from Microsoft's NuGet package, but only its DLL: the
package is a 184 MB zip of every platform, so its central directory and the
one member are read with HTTP range requests (about 14 MB).
"""

import hashlib
import io
import json
import os
import shutil
import struct
import threading
import urllib.request
import zipfile
import zlib

ORT_VERSION = "1.32.0"
ORT_PACKAGE = (
	"https://api.nuget.org/v3-flatcontainer/microsoft.ml.onnxruntime/"
	f"{ORT_VERSION}/microsoft.ml.onnxruntime.{ORT_VERSION}.nupkg"
)
ORT_MEMBER = "runtimes/win-x64/native/onnxruntime.dll"
# SHA-256 of ORT_MEMBER in that package (checked 2026-12-04).
ORT_SIZE = 20602168
ORT_SHA256 = "348c3d29d6995eee37e3451825eaddb7ea7400be3afda6ca2286b12bc775f042"

_HERE = os.path.dirname(os.path.abspath(__file__))
CATALOG = os.path.join(_HERE, "naturalVoices.json")
_USER_AGENT = "eSpeakNGAdvanced-NVDA"


class Cancelled(Exception):
	pass


def _open(url, start=None, end=None):
	req = urllib.request.Request(url, headers={"User-Agent": _USER_AGENT})
	if start is not None:
		req.add_header("Range", f"bytes={start}-{end}")
	return urllib.request.urlopen(req, timeout=60)


class _RangeFile(io.RawIOBase):
	"""A remote file read through HTTP range requests, for zipfile."""

	def __init__(self, url):
		self.url = url
		with _open(url, 0, 0) as r:
			self.size = int(r.headers["Content-Range"].rsplit("/", 1)[1])
		self.pos = 0

	def seekable(self):
		return True

	def readable(self):
		return True

	def tell(self):
		return self.pos

	def seek(self, offset, whence=0):
		self.pos = offset if whence == 0 else self.pos + offset if whence == 1 else self.size + offset
		return self.pos

	def readinto(self, b):
		n = min(len(b), self.size - self.pos)
		if n <= 0:
			return 0
		with _open(self.url, self.pos, self.pos + n - 1) as r:
			data = r.read()
		b[: len(data)] = data
		self.pos += len(data)
		return len(data)


def fetch_zip_member(url, member, dest, progress=None, cancel=None):
	"""Extract one member of a remote zip to dest, fetching only its bytes."""
	raw = _RangeFile(url)
	with zipfile.ZipFile(io.BufferedReader(raw, 1 << 16)) as z:
		info = z.getinfo(member)
	# The member's own bytes: local header, then compressed data.
	with _open(url, info.header_offset, info.header_offset + 29) as r:
		head = r.read()
	name_len, extra_len = struct.unpack("<HH", head[26:30])
	start = info.header_offset + 30 + name_len + extra_len
	inflate = zlib.decompressobj(-15) if info.compress_type == zipfile.ZIP_DEFLATED else None
	part = dest + ".part"
	done = 0
	try:
		with _open(url, start, start + info.compress_size - 1) as r, open(part, "wb") as out:
			while True:
				if cancel is not None and cancel.is_set():
					raise Cancelled()
				block = r.read(1 << 16)
				if not block:
					break
				out.write(inflate.decompress(block) if inflate else block)
				done += len(block)
				if progress:
					progress(done, info.compress_size)
			if inflate:
				out.write(inflate.flush())
	except BaseException:
		try:
			os.remove(part)
		except OSError:
			pass
		raise
	return part


def _digest(path, algo):
	h = hashlib.new(algo)
	with open(path, "rb") as f:
		for block in iter(lambda: f.read(1 << 20), b""):
			h.update(block)
	return h.hexdigest()


class Store:
	"""Downloaded voices and the runtime under one folder."""

	def __init__(self, root):
		self.root = root
		self.voices_dir = os.path.join(root, "voices")
		self.shared_dir = os.path.join(root, "shared")
		self.runtime = os.path.join(root, f"onnxruntime-{ORT_VERSION}.dll")
		with open(CATALOG, encoding="utf-8") as f:
			data = json.load(f)
		self.languages = data["languages"]  # language code -> [keys], best first
		self.voices = data["voices"]  # key -> entry
		self.samples = data.get("samples", {})  # language code -> a sentence for Listen
		self._lock = threading.Lock()

	def language_name(self, code):
		"""English name of a catalog language from its bundled entries, or code."""
		keys = self.languages.get(code) or ()
		for key in keys:
			lang = (self.voices.get(key) or {}).get("language") or {}
			name = lang.get("name_english") or lang.get("name_native")
			if name:
				return name
		return code

	# Catalog

	def voice_dir(self, key):
		return os.path.join(self.voices_dir, key)

	def config_path(self, key):
		return os.path.join(self.voice_dir(key), "model.onnx.json")

	def is_installed(self, key):
		return os.path.isfile(os.path.join(self.voice_dir(key), "installed"))

	def installed(self):
		if not os.path.isdir(self.voices_dir):
			return []
		return sorted(k for k in os.listdir(self.voices_dir) if k in self.voices and self.is_installed(k))

	def files_of(self, key):
		"""[(url, md5, size, shared name)] the voice needs; shared names are content-addressed."""
		entry = self.voices[key]
		return [(entry["base_url"] + path, info["md5_digest"], info["size_bytes"], path.rsplit("/", 1)[1])
			for path, info in entry["files"].items()]

	def download_bytes(self, key):
		"""What installing the voice would download now (shared files already here count 0)."""
		total = 0
		entry = self.voices[key]
		for path, info in list(entry["files"].items()) + list(entry.get("extra_files", {}).items()):
			if not os.path.isfile(os.path.join(self.shared_dir, info["md5_digest"])):
				total += info["size_bytes"]
		if not os.path.isfile(self.runtime):
			total += ORT_SIZE
		return total

	# Downloads

	def _fetch(self, url, md5, size, progress, cancel):
		"""A file into the shared store by its MD5; returns its path."""
		os.makedirs(self.shared_dir, exist_ok=True)
		dest = os.path.join(self.shared_dir, md5)
		if os.path.isfile(dest):
			return dest
		part = dest + ".part"
		done = 0
		try:
			with _open(url) as r, open(part, "wb") as out:
				while True:
					if cancel is not None and cancel.is_set():
						raise Cancelled()
					block = r.read(1 << 16)
					if not block:
						break
					out.write(block)
					done += len(block)
					if progress:
						progress(done, size)
			if _digest(part, "md5") != md5:
				raise IOError(f"{url}: the download is damaged (checksum differs)")
			os.replace(part, dest)
		except BaseException:
			try:
				os.remove(part)
			except OSError:
				pass
			raise
		return dest

	def ensure_runtime(self, progress=None, cancel=None):
		if os.path.isfile(self.runtime):
			return self.runtime
		os.makedirs(self.root, exist_ok=True)
		part = fetch_zip_member(ORT_PACKAGE, ORT_MEMBER, self.runtime, progress, cancel)
		if _digest(part, "sha256") != ORT_SHA256:
			os.remove(part)
			raise IOError("ONNX Runtime download is damaged (checksum differs)")
		os.replace(part, self.runtime)
		return self.runtime

	def install(self, key, progress=None, cancel=None):
		"""Download a voice (and ONNX Runtime with the first one).

		progress(label, done, total) is called from this thread.
		"""
		with self._lock:
			self.ensure_runtime(lambda d, t: progress and progress("ONNX Runtime", d, t), cancel)
			entry = self.voices[key]
			folder = self.voice_dir(key)
			os.makedirs(folder, exist_ok=True)
			files = self.files_of(key)
			extra = entry.get("extra_files") or {}
			total = (
				sum(s for _u, _m, s, _n in files if not os.path.isfile(os.path.join(self.shared_dir, _m)))
				+ sum(i.get("size_bytes", 0) for i in extra.values() if not os.path.isfile(os.path.join(self.shared_dir, i["md5_digest"])))
			)
			finished_bytes = [0]

			def track(name, sz):
				def cb(d, t):
					if progress:
						known = max(total, finished_bytes[0] + max(t, d))
						progress(name, finished_bytes[0] + d, known)
				return cb

			try:
				model = config = None
				for url, md5, size, name in files:
					missing = not os.path.isfile(os.path.join(self.shared_dir, md5))
					path = self._fetch(url, md5, size, track(name, size), cancel)
					if missing:
						finished_bytes[0] += size
					if name.endswith(".onnx.json"):
						config = path
					else:
						model = path
				shutil.copyfile(config, self.config_path(key))
				with open(self.config_path(key), encoding="utf-8") as f:
					cfg = json.load(f)
				# Companion files (Pocket's decoder, tokenizer and voice; Kitten's style) come from the config.
				companions = (cfg.get("pocket") or cfg.get("kitten") or {}).get("files", {})
				links = {"model.onnx": model}
				for name, info in companions.items():
					missing = not os.path.isfile(os.path.join(self.shared_dir, info["md5_digest"]))
					links[name] = self._fetch(
						entry["base_url"] + info["path"], info["md5_digest"], info["size_bytes"],
						track(name, info["size_bytes"]), cancel,
					)
					if missing:
						finished_bytes[0] += info["size_bytes"]
				with open(os.path.join(folder, "files.json"), "w", encoding="utf-8") as f:
					json.dump({n: os.path.basename(p) for n, p in links.items()}, f)
				open(os.path.join(folder, "installed"), "w").close()
			except BaseException:
				shutil.rmtree(folder, ignore_errors=True)
				raise

	def path(self, key, name):
		"""The file a voice calls name (model.onnx, decoder.onnx, style.bin...)."""
		with open(os.path.join(self.voice_dir(key), "files.json"), encoding="utf-8") as f:
			return os.path.join(self.shared_dir, json.load(f)[name])

	def remove(self, key):
		"""Delete a voice, and shared files no other installed voice uses."""
		with self._lock:
			shutil.rmtree(self.voice_dir(key), ignore_errors=True)
			used = set()
			for other in self.installed():
				with open(os.path.join(self.voice_dir(other), "files.json"), encoding="utf-8") as f:
					used.update(json.load(f).values())
			if os.path.isdir(self.shared_dir):
				for name in os.listdir(self.shared_dir):
					base = name.split(".", 1)[0]
					if base not in used:
						try:
							os.remove(os.path.join(self.shared_dir, name))
						except OSError:
							pass

	def sample(self, key):
		"""The voice's recording (MP3) to hear before downloading it; fetched once."""
		url = self.voices[key].get("sample_url")
		if not url:
			return None
		folder = os.path.join(self.root, "samples")
		dest = os.path.join(folder, key + ".mp3")
		if not os.path.isfile(dest):
			os.makedirs(folder, exist_ok=True)
			with _open(url) as r, open(dest + ".part", "wb") as out:
				shutil.copyfileobj(r, out)
			os.replace(dest + ".part", dest)
		return dest

	def remove_all(self):
		"""Delete every voice. ONNX Runtime stays while loaded (Windows keeps a loaded DLL)."""
		with self._lock:
			shutil.rmtree(os.path.join(self.root, "samples"), ignore_errors=True)
			shutil.rmtree(self.voices_dir, ignore_errors=True)
			shutil.rmtree(self.shared_dir, ignore_errors=True)
			try:
				os.remove(self.runtime)
			except OSError:
				pass
