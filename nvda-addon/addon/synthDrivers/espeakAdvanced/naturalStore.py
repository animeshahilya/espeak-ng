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
one member are read with HTTP range requests (7 MB, deflated; its place in the
package is pinned with the checksum).
"""

import hashlib
import http.client
import io
import json
import os
import re
import shutil
import socket
import struct
import tempfile
import threading
import time
import urllib.request
import zipfile
import zlib

try:
	from . import naturalImport
except ImportError:  # run outside NVDA (tests)
	import naturalImport

ORT_VERSION = "1.32.0"
ORT_PACKAGE = (
	"https://api.nuget.org/v3-flatcontainer/microsoft.ml.onnxruntime/"
	f"{ORT_VERSION}/microsoft.ml.onnxruntime.{ORT_VERSION}.nupkg"
)
ORT_MEMBER = "runtimes/win-x64/native/onnxruntime.dll"
# SHA-256 of ORT_MEMBER in that package (checked 2026-12-04).
ORT_SHA256 = "348c3d29d6995eee37e3451825eaddb7ea7400be3afda6ca2286b12bc775f042"
# Where ORT_MEMBER's deflated bytes sit in that package (start, length, method): read
# straight away instead of the zip index, which took four ~1.2 s requests to nuget.org.
ORT_AT = (171375657, 7192376, zipfile.ZIP_DEFLATED)

_HERE = os.path.dirname(os.path.abspath(__file__))
CATALOG = os.path.join(_HERE, "naturalVoices.json")
_IMPORT_MAPS = os.path.join(_HERE, "naturalImportMaps.json")
_USER_AGENT = "eSpeakNGAdvanced-NVDA"

_TASHKEEL_VOICES = frozenset({"ar_JO-kareem-medium", "ar_JO-clartts-medium"})
_TASHKEEL_URL = (
	"https://raw.githubusercontent.com/PlanetBlindTech/barq/"
	"fa314b09024289d3c1283ae2dc044014d0be6753/models/barq.tash"
)
_TASHKEEL_MD5 = "033b87bc4a549108779506a424ca5e24"
# The tashkeel model's size is not in the catalog (it is one fetched file):
# cap its download at a generous bound so a broken endpoint cannot fill the
# disk (its MD5 is only checked at an EOF that may never come).
_TASHKEEL_MAX_BYTES = 32 * 1024 * 1024
SUPPORTED_KINDS = frozenset({"espeak", "text", "lithuanian", "kitten", "paradee", "tiny_voca", "pocket"})
# A voice key is one path component under voices/: it must never be a dot
# segment or carry a separator (imported file names are user-controlled).
_VOICE_KEY_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._-]*$")
_SHARED_NAME_RE = re.compile(r"^[0-9a-f]{32}(\.[0-9][0-9A-Za-z._-]*)?$")


class Cancelled(Exception):
	pass


# Address lookups. Windows asks for IPv4 and IPv6 addresses one after the other,
# and some DNS servers take ~12 s to answer "no IPv6 address" (github.com has none):
# every download from GitHub started 12 s late per host, 24 s for a 20 KB sample
# (github.com, then the release-assets host it redirects to). Both families are asked
# at once and IPv4 is used as soon as it answers; IPv6 gets a short grace period.
_IPV6_GRACE = 0.25
_DNS_TTL = 600
_dns_cache = {}
_dns_lock = threading.Lock()


def _resolve(host, port):
	key = (host, port)
	with _dns_lock:
		hit = _dns_cache.get(key)
	if hit and time.monotonic() - hit[0] < _DNS_TTL:
		return hit[1]
	found = {}
	got_any = threading.Event()

	def ask(family):
		try:
			found[family] = socket.getaddrinfo(host, port, family, socket.SOCK_STREAM)
		except OSError:
			found[family] = []
		if found[family] or len(found) == 2:
			got_any.set()

	for family in (socket.AF_INET, socket.AF_INET6):
		threading.Thread(target=ask, args=(family,), name="espeakAdvanced.dns", daemon=True).start()
	got_any.wait(60)
	if found.get(socket.AF_INET) and socket.AF_INET6 not in found:
		deadline = time.monotonic() + _IPV6_GRACE
		while socket.AF_INET6 not in found and time.monotonic() < deadline:
			time.sleep(0.01)
	# IPv4 first, as the comment above promises: a blackholed IPv6 route
	# must not delay every connect.
	addresses = list(found.get(socket.AF_INET) or ()) + list(found.get(socket.AF_INET6) or ())
	if not addresses and not got_any.is_set():
		# Both lookups are still stuck (broken DNS): fail here rather than
		# re-asking synchronously with no timeout, which no cancel can stop.
		raise OSError(f"DNS lookup timed out for {host}")
	if not addresses:
		addresses = socket.getaddrinfo(host, port, 0, socket.SOCK_STREAM)  # raises the real error
	with _dns_lock:
		_dns_cache[key] = (time.monotonic(), addresses)
	return addresses


def _create_connection(address, timeout=socket._GLOBAL_DEFAULT_TIMEOUT, source_address=None, *args, **kwargs):
	host, port = address
	error = None
	for family, kind, proto, _name, addr in _resolve(host, port):
		sock = socket.socket(family, kind, proto)
		try:
			if timeout is not socket._GLOBAL_DEFAULT_TIMEOUT:
				sock.settimeout(timeout)
			if source_address:
				sock.bind(source_address)
			sock.connect(addr)
			return sock
		except OSError as e:
			error = e
			sock.close()
	raise error or OSError(f"cannot connect to {host}")


class _HTTPSConnection(http.client.HTTPSConnection):
	def __init__(self, *args, **kwargs):
		super().__init__(*args, **kwargs)
		self._create_connection = _create_connection


class _HTTPConnection(http.client.HTTPConnection):
	def __init__(self, *args, **kwargs):
		super().__init__(*args, **kwargs)
		self._create_connection = _create_connection


class _HTTPSHandler(urllib.request.HTTPSHandler):
	def https_open(self, req):
		return self.do_open(_HTTPSConnection, req, context=self._context)


class _HTTPHandler(urllib.request.HTTPHandler):
	def http_open(self, req):
		return self.do_open(_HTTPConnection, req)


# Only this module's downloads use it: nothing global changes inside NVDA.
_opener = urllib.request.build_opener(_HTTPSHandler(), _HTTPHandler())


def _open(url, start=None, end=None):
	req = urllib.request.Request(url, headers={"User-Agent": _USER_AGENT})
	if start is not None:
		req.add_header("Range", f"bytes={start}-{end}")
	return _opener.open(req, timeout=60)


class _RangeFile(io.RawIOBase):
	"""A remote file read through HTTP range requests, for zipfile."""

	def __init__(self, url):
		self.url = url
		with _open(url, 0, 0) as r:
			status = getattr(r, "status", 206)
			rng = r.headers.get("Content-Range") if hasattr(r, "headers") else None
			if status != 206 or not rng or "/" not in rng:
				raise IOError(f"{url}: the server does not honour Range requests")
			self.size = int(rng.rsplit("/", 1)[1])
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
			data = r.read(n)
		if len(data) > n:
			data = data[:n]
		b[: len(data)] = data
		self.pos += len(data)
		return len(data)


def _fetch_range(url, start, length, progress=None, cancel=None, parts=4):
	"""length bytes from start, in parts requests at once (each server request
	waits ~1 s before its first byte, and one stream from nuget.org gave ~1.7 MB/s)."""
	data = bytearray(length)
	step = -(-length // parts)
	done = [0] * parts
	errors = []

	def get(i):
		lo, hi = i * step, min(length, (i + 1) * step)
		try:
			with _open(url, start + lo, start + hi - 1) as r:
				status = getattr(r, "status", 206)
				headers = getattr(r, "headers", None)
				rng = headers.get("Content-Range") if headers is not None else None
				if rng:
					# "bytes <lo>-<hi>/<total>": the bytes must be the slice asked for.
					try:
						range_start = int(rng.split()[1].split("-")[0])
					except (IndexError, ValueError):
						range_start = -1
					if range_start != start + lo:
						raise IOError(f"{url}: the server sent the wrong byte range")
				elif status == 200:
					total = headers.get("Content-Length") if headers is not None else None
					if total is not None and int(total) > start + hi:
						raise IOError(f"{url}: the server ignored the Range request")
				pos = lo
				while pos < hi:
					if cancel is not None and cancel.is_set() or errors:
						return
					block = r.read(min(1 << 16, hi - pos))
					if not block:
						raise IOError(f"{url}: the download ended early")
					data[pos:pos + len(block)] = block
					pos += len(block)
					done[i] = pos - lo
		except BaseException as e:
			errors.append(e)

	threads = [threading.Thread(target=get, args=(i,), name="espeakAdvanced.range", daemon=True)
		for i in range(min(parts, max(1, length)))]
	for t in threads:
		t.start()
	while any(t.is_alive() for t in threads):
		for t in threads:
			t.join(0.1)
		if progress:
			progress(sum(done), length)
	if cancel is not None and cancel.is_set():
		raise Cancelled()
	if errors:
		raise errors[0]
	if progress:
		progress(length, length)
	return data


def fetch_zip_member(url, member, dest, progress=None, cancel=None, at=None):
	"""Extract one member of a remote zip to dest, fetching only its bytes.

	at = (start, length, method) of its data when already known; otherwise the
	zip's index is read first. When the zip index was read, the member's CRC32
	is checked against it, so a wrong-bytes response cannot pass silently."""
	expected_crc = None
	if at is None:
		raw = _RangeFile(url)
		with zipfile.ZipFile(io.BufferedReader(raw, 1 << 16)) as z:
			info = z.getinfo(member)
		expected_crc = info.CRC
		# The member's own bytes: local header, then compressed data.
		with _open(url, info.header_offset, info.header_offset + 29) as r:
			head = r.read()
		name_len, extra_len = struct.unpack("<HH", head[26:30])
		at = (info.header_offset + 30 + name_len + extra_len, info.compress_size, info.compress_type)
	start, length, method = at
	data = _fetch_range(url, start, length, progress, cancel)
	part = dest + f".{os.getpid()}.{threading.get_ident()}.part"
	try:
		raw_data = zlib.decompress(bytes(data), -15) if method == zipfile.ZIP_DEFLATED else bytes(data)
		if expected_crc is not None and zlib.crc32(raw_data) & 0xFFFFFFFF != expected_crc:
			raise IOError(f"{url}: {member} failed its zip CRC check")
		with open(part, "wb") as out:
			out.write(raw_data)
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


def _write_json_atomic(path, obj):
	tmp = f"{path}.{os.getpid()}.{threading.get_ident()}.tmp"
	try:
		with open(tmp, "w", encoding="utf-8") as f:
			json.dump(obj, f)
		os.replace(tmp, path)
	except BaseException:
		try:
			os.remove(tmp)
		except OSError:
			pass
		raise


# The kinds of natural voice, as the app's PiperDownloads.ENGINES.
ENGINES = {
	"piper": "Piper", "tiny_voca": "tiny-voca", "kitten": "Kitten", "paradee": "Paradee",
	"pocket": "Pocket", "letters": "SYSPIN and Rasa",
}


def engine(key, entry):
	"""Which of ENGINES a catalog voice belongs to, as the app's PiperDownloads.engine."""
	name = key.partition("-")[2]
	for prefix, kind in (
		("tiny_", "tiny_voca"), ("emma", "tiny_voca"), ("kitten_", "kitten"),
		("paradee_", "paradee"), ("pocket_", "pocket"),
	):
		if name.startswith(prefix):
			return kind
	return "letters" if any("/vits-" in path for path in entry.get("files", ())) else "piper"


class Store:
	"""Downloaded voices and the runtime under one folder."""

	# One lock per root, shared by every Store instance for it: a synth
	# switch creates a new Store while the old driver's download thread may
	# still be running, and per-instance locks would let the two interleave
	# writes to the same shared files.
	_root_locks = {}
	_root_locks_guard = threading.Lock()

	@classmethod
	def _lock_for_root(cls, root):
		key = os.path.abspath(root)
		with cls._root_locks_guard:
			return cls._root_locks.setdefault(key, threading.RLock())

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
		self._catalog_keys = frozenset(self.voices)
		self._catalog_languages = {k: list(v) for k, v in self.languages.items()}
		self._lock = self._lock_for_root(root)
		self._load_imported()

	def language_codes(self):
		"""A snapshot of the language codes, for sorting on another thread."""
		with self._lock:
			return list(self.languages)

	def voice_keys(self, code):
		with self._lock:
			return list(self.languages.get(code, ()))

	def _load_imported(self):
		if not os.path.isdir(self.voices_dir):
			return
		for key in sorted(os.listdir(self.voices_dir)):
			if key in self.voices or not self.is_installed(key):
				continue
			marker = os.path.join(self.voice_dir(key), "imported")
			if not os.path.isfile(marker):
				continue
			try:
				with open(self.config_path(key), encoding="utf-8") as f:
					cfg = json.load(f)
			except (OSError, ValueError):
				continue
			if not isinstance(cfg, dict):
				continue
			self._register_imported(key, cfg)

	def _register_imported(self, key, cfg):
		if not isinstance(cfg, dict):
			cfg = {}
		lang_info = cfg.get("language") if isinstance(cfg.get("language"), dict) else {}

		def text_field(*names, fallback=""):
			for field_name in names:
				value = lang_info.get(field_name)
				if isinstance(value, str) and value:
					return value
			return fallback

		code = text_field("code", fallback=key.split("-")[0] or "en")
		fam = text_field("family", fallback=code.replace("-", "_").split("_")[0].lower())
		name = cfg.get("dataset") if isinstance(cfg.get("dataset"), str) and cfg.get("dataset") else (
			key.split("-")[1] if "-" in key else key)
		entry = {
			"language": {
				"code": code,
				"family": fam,
				"region": text_field("region"),
				"name_english": text_field("name_english", fallback=fam),
				"name_native": text_field("name_native", "name_english", fallback=fam),
				"country_english": text_field("country_english"),
			},
			"source": name,
			"license": "Local",
			"base_url": "",
			"files": {},
			"imported": True,
			"kept": False,
		}
		self.voices[key] = entry
		self.languages.setdefault(fam, [])
		if key not in self.languages[fam]:
			self.languages[fam].append(key)

	def recommended(self, lang, hidden=()):
		"""The best graded voice of a language, from the engines not in hidden, as on Android."""
		for key in self.voice_keys(lang):
			entry = self.voices[key]
			if entry.get("kept") and engine(key, entry) not in hidden:
				return key
		return None

	def offered(self, lang, hidden):
		"""A language's voices to list: those of engines not in hidden, and every one on this computer."""
		return [
			key for key in self.voice_keys(lang)
			if engine(key, self.voices[key]) not in hidden or self.is_installed(key)
		]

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
			for path, info in entry.get("files", {}).items()]

	def download_bytes(self, key):
		"""What installing the voice would download now (shared files already here count 0)."""
		total = 0
		entry = self.voices[key]
		for path, info in list(entry.get("files", {}).items()) + list(entry.get("extra_files", {}).items()):
			if not os.path.isfile(os.path.join(self.shared_dir, info["md5_digest"])):
				total += info["size_bytes"]
		if not os.path.isfile(self.runtime):
			total += ORT_AT[1]
		return total

	# Downloads

	def _fetch(self, url, md5, size, progress, cancel, max_bytes=None, deadline=None):
		"""A file into the shared store by its MD5; returns its path.

		max_bytes bounds a size-unknown download, deadline (seconds) bounds a
		trickling one: the socket timeout alone renews on every block."""
		os.makedirs(self.shared_dir, exist_ok=True)
		dest = os.path.join(self.shared_dir, md5)
		if os.path.isfile(dest):
			# Re-verify on reuse: the name is the checksum, but a file
			# truncated or corrupted on disk (bit rot, antivirus) otherwise
			# failed every load of every voice sharing it, forever.
			try:
				if _digest(dest, "md5") == md5 and (not size or os.path.getsize(dest) == size):
					return dest
			except OSError:
				pass  # fall through and fetch it again
			if progress:
				progress(0, size)
		part = dest + f".{os.getpid()}.{threading.get_ident()}.part"
		cap = max_bytes if max_bytes is not None else (size or 512 * 1024 * 1024)
		started = time.monotonic()
		done = 0
		digest = hashlib.md5()
		try:
			with _open(url) as r, open(part, "wb") as out:
				while True:
					if cancel is not None and cancel.is_set():
						raise Cancelled()
					if deadline is not None and time.monotonic() - started > deadline:
						raise IOError(f"{url}: download timed out")
					block = r.read(1 << 16)
					if not block:
						break
					out.write(block)
					digest.update(block)
					done += len(block)
					if done > cap:
						raise IOError(f"{url}: download larger than its catalog size")
					if progress:
						progress(done, size)
			if digest.hexdigest() != md5:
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
			# As with shared models: verify the pinned SHA-256 on reuse, and
			# refetch a damaged copy instead of failing every voice load.
			try:
				if _digest(self.runtime, "sha256") == ORT_SHA256:
					return self.runtime
			except OSError:
				pass
			try:
				os.remove(self.runtime)
			except OSError as e:
				raise IOError(
					f"the downloaded speech runtime is damaged and cannot be replaced ({e}); "
					"restart NVDA and try again") from e
		os.makedirs(self.root, exist_ok=True)
		part = fetch_zip_member(ORT_PACKAGE, ORT_MEMBER, self.runtime, progress, cancel, ORT_AT)
		try:
			if _digest(part, "sha256") != ORT_SHA256:
				raise IOError("ONNX Runtime download is damaged (checksum differs)")
			os.replace(part, self.runtime)
		except BaseException:
			try:
				os.remove(part)
			except OSError:
				pass
			raise
		return self.runtime

	def install(self, key, progress=None, cancel=None):
		"""Download a voice (and ONNX Runtime with the first one).

		progress(label, done, total) is called from this thread. Catalog
		files come first, then the config's companions, deduplicated by MD5;
		every byte actually transferred counts (a repaired shared file
		included)."""
		with self._lock:
			self.ensure_runtime(lambda d, t: progress and progress("ONNX Runtime", d, t), cancel)
			entry = self.voices[key]
			folder = self.voice_dir(key)
			os.makedirs(folder, exist_ok=True)
			# (url, md5, size, link name) for everything this voice needs.
			plan = []
			seen_md5 = set()

			def add_plan(url, md5, size, name):
				if md5 not in seen_md5:
					seen_md5.add(md5)
					plan.append((url, md5, size or 0, name))

			for url, md5, size, name in self.files_of(key):
				link = "model.onnx.json" if name.endswith(".onnx.json") else name
				if not name.endswith(".onnx.json"):
					link = "model.onnx"
				add_plan(url, md5, size, link)
			# extra_files only gives the companions' names and sizes; where they
			# are hosted is in the voice's config, read below.
			extra = {i["md5_digest"]: i.get("size_bytes", 0) for i in (entry.get("extra_files") or {}).values()}
			total = [0]
			finished = [0]
			current = [0]

			def track(name):
				def cb(d, t):
					current[0] = d
					if progress:
						progress(name, finished[0] + d, max(total[0], finished[0] + d, 1))
				return cb

			def fetch_one(url, md5, size, name, max_bytes=None):
				# _fetch reports this file's transferred bytes (0 on a verified
				# reuse), so finished grows by what actually moved, repairs
				# included.
				current[0] = 0
				path = self._fetch(url, md5, size, track(name), cancel, max_bytes=max_bytes)
				finished[0] += current[0]
				return path

			try:
				# Sizes of files already in the shared store do not count.
				total[0] = sum(s for m, s in {**{m: s for _u, m, s, _n in plan}, **extra}.items()
					if not os.path.isfile(os.path.join(self.shared_dir, m)))
				links = {}
				config_path = None
				for url, md5, size, name in plan:
					links[name] = fetch_one(url, md5, size, name)
					if name.endswith(".onnx.json"):
						config_path = links[name]
				if config_path is None:
					raise IOError(f"{key}: the catalog lists no config file")
				shutil.copyfile(config_path, self.config_path(key))
				with open(self.config_path(key), encoding="utf-8") as f:
					cfg = json.load(f)
				# Companion files (Pocket's decoder, tokenizer and voice; Kitten's style) come from the config.
				for name, info in naturalImport.companions(cfg).items():
					if info["md5_digest"] in seen_md5:
						links[name] = os.path.join(self.shared_dir, info["md5_digest"])
						continue
					seen_md5.add(info["md5_digest"])
					if info["md5_digest"] not in extra and not os.path.isfile(
							os.path.join(self.shared_dir, info["md5_digest"])):
						total[0] += info.get("size_bytes", 0)
					links[name] = fetch_one(
						entry["base_url"] + info["path"], info["md5_digest"], info.get("size_bytes", 0), name)
				if key in _TASHKEEL_VOICES and _TASHKEEL_MD5 not in seen_md5:
					seen_md5.add(_TASHKEEL_MD5)
					links["barq.tash"] = self._fetch(
						_TASHKEEL_URL, _TASHKEEL_MD5, 0, track("barq.tash"), cancel,
						max_bytes=_TASHKEEL_MAX_BYTES)
					finished[0] += current[0]
				_write_json_atomic(os.path.join(folder, "files.json"),
					{n: os.path.basename(p) for n, p in links.items()})
				open(os.path.join(folder, "installed"), "w").close()
				if progress:
					progress("done", max(total[0], finished[0]), max(total[0], finished[0], 1))
			except BaseException:
				shutil.rmtree(folder, ignore_errors=True)
				raise

	def ensure_tashkeel(self, key):
		"""Fetch barq.tash for an already-installed Arabic voice if missing."""
		if key not in _TASHKEEL_VOICES or not self.is_installed(key):
			return self.optional_path(key, "barq.tash")
		existing = self.optional_path(key, "barq.tash")
		if existing and os.path.isfile(existing):
			return existing
		with self._lock:
			if not self.is_installed(key):
				return None
			files_json = os.path.join(self.voice_dir(key), "files.json")
			try:
				with open(files_json, encoding="utf-8") as f:
					mapping = json.load(f)
			except (OSError, ValueError):
				return self.optional_path(key, "barq.tash")
			if not isinstance(mapping, dict) or "model.onnx" not in mapping:
				# The index is unreadable or torn: never rewrite it to only
				# barq.tash, which would strand the voice's model.
				return self.optional_path(key, "barq.tash")
			path = self._fetch(_TASHKEEL_URL, _TASHKEEL_MD5, 0, None, None,
				max_bytes=_TASHKEEL_MAX_BYTES)
			mapping["barq.tash"] = os.path.basename(path)
			mapping.pop("tashkeel.ort", None)  # the model before Barq
			_write_json_atomic(files_json, mapping)
			return path

	def path(self, key, name):
		"""The file a voice calls name (model.onnx, decoder.onnx, style.bin...)."""
		with open(os.path.join(self.voice_dir(key), "files.json"), encoding="utf-8") as f:
			mapping = json.load(f)
		if not isinstance(mapping, dict) or name not in mapping:
			raise IOError(f"{key}: its file index is damaged (missing {name})")
		return os.path.join(self.shared_dir, mapping[name])

	def optional_path(self, key, name):
		"""Like path(), or a file inside the voice directory, or None if absent."""
		try:
			with open(os.path.join(self.voice_dir(key), "files.json"), encoding="utf-8") as f:
				index = json.load(f)
			mapped = index.get(name) if isinstance(index, dict) else None
			if mapped:
				candidate = os.path.join(self.shared_dir, mapped)
				if os.path.isfile(candidate):
					return candidate
		except (OSError, ValueError):
			pass
		local = os.path.join(self.voice_dir(key), name)
		return local if os.path.isfile(local) else None

	def _store_shared(self, src_path):
		os.makedirs(self.shared_dir, exist_ok=True)
		md5 = _digest(src_path, "md5")
		dest = os.path.join(self.shared_dir, md5)
		if os.path.isfile(dest):
			try:
				if _digest(dest, "md5") == md5:
					return dest
			except OSError:
				pass  # damaged on disk: copy it again below
		part = dest + f".{os.getpid()}.{threading.get_ident()}.part"
		try:
			shutil.copyfile(src_path, part)
			os.replace(part, dest)
		except BaseException:
			try:
				os.remove(part)
			except OSError:
				pass
			raise
		return dest

	def import_languages(self):
		"""Languages an imported voice may speak: code -> English name."""
		with open(_IMPORT_MAPS, encoding="utf-8") as f:
			names = json.load(f)["languages"]
		return {**names, **{code: self.language_name(code) for code in self.language_codes()}}

	def import_voice(self, paths, language=None):
		"""import_voices for one voice: (key, cfg), or its error raised."""
		done, failed = self.import_voices(paths, language)
		if not done:
			raise failed[0][1]
		return done[0]

	def import_voices(self, paths, language=None):
		"""Import voices the user has as files or archives (naturalImport: which kinds).

		Files are stored content-addressed under shared/ and the voice is registered
		locally. language: what the user said it speaks, used only where its files do
		not say (naturalImport.LanguageNeeded is raised without it, before anything is
		imported). Returns ([(key, cfg)], [(file name, error)]).
		"""
		paths = [os.fspath(p) for p in ([paths] if isinstance(paths, (str, os.PathLike)) else paths)]
		if not paths:
			raise ValueError("No files selected")
		work = tempfile.mkdtemp(prefix="espeak_import_")
		try:
			found, done, failed = [], [], []
			for picked, files, folder in naturalImport.voices(paths, work):
				name = os.path.basename((picked or paths)[0])
				try:
					found.append((name, naturalImport.find(files, picked, folder, self.import_languages(), language)))
				except naturalImport.LanguageNeeded:
					raise
				except Exception as e:
					failed.append((name, e))
			for name, voice in found:
				try:
					done.append(self._store_import(voice))
				except Exception as e:
					failed.append((name, e))
			return done, failed
		finally:
			shutil.rmtree(work, ignore_errors=True)

	def _same_import(self, names, cfg):
		"""The key of an imported voice with these stored files and this language, or None."""
		for key in self.installed():
			folder = self.voice_dir(key)
			if not os.path.isfile(os.path.join(folder, "imported")):
				continue
			try:
				with open(os.path.join(folder, "files.json"), encoding="utf-8") as f:
					if json.load(f) != names:
						continue
				with open(self.config_path(key), encoding="utf-8") as f:
					if json.load(f).get("language") == cfg.get("language"):
						return key
			except (OSError, ValueError, AttributeError):
				continue
		return None

	def _store_import(self, found):
		onnx_src, cfg, by_name = found.model, found.config, found.files
		kind = cfg.get("phoneme_type", "espeak")
		if kind not in SUPPORTED_KINDS:
			raise ValueError(f"Unsupported phoneme_type: {kind}")
		if kind in ("espeak", "text", "lithuanian", "tiny_voca", "paradee") \
				and not isinstance(cfg.get("phoneme_id_map"), dict):
			raise ValueError("the config has no phoneme_id_map; it is not a Piper-style voice config")
		if kind == "pocket" and not isinstance(cfg.get("pocket"), dict):
			raise ValueError("the config has no pocket block; it is not a Pocket voice config")
		if kind == "kitten" and not isinstance(cfg.get("kitten"), dict):
			raise ValueError("the config has no kitten block; it is not a Kitten voice config")
		if kind == "tiny_voca" and (cfg.get("espeak") or {}).get("voice") == "ja" \
				and "japanese.dic" not in naturalImport.companions(cfg):
			raise ValueError("Japanese voices need a reading dictionary; use the ones in the Download voices list")
		stem = os.path.basename(onnx_src)[:-5]
		lang_code = cfg.get("language", {}).get("code", "local") if isinstance(cfg.get("language"), dict) else "local"
		raw_key = found.key or (stem if "-" in stem else f"{lang_code}-{stem}-medium")
		key = re.sub(r"[^A-Za-z0-9._-]", "_", raw_key) or "local_voice"
		if not _VOICE_KEY_RE.match(key):
			raise ValueError(f"the file name {os.path.basename(onnx_src)} cannot be used as a voice name")
		with self._lock:
			base_key = key
			n = 2
			# Never overwrite an installed voice in place: a failed
			# re-import would destroy the working copy. Always take a
			# fresh key; cleanup below only ever removes the new folder.
			while key in self._catalog_keys or self.is_installed(key):
				key = f"{base_key}_{n}"
				n += 1
			folder = self.voice_dir(key)
			os.makedirs(folder, exist_ok=True)
			try:
				links = {"model.onnx": self._store_shared(onnx_src)}
				config_companions = naturalImport.companions(cfg)
				comp_names = {"decoder.onnx", "tokens.txt", "tokenizer.json", "style.bin", "barq.tash", "tashkeel.ort"}
				comp_names.update(config_companions.keys())
				for comp in sorted(comp_names):
					src_comp = by_name.get(comp.lower())
					if src_comp:
						links[comp] = self._store_shared(src_comp)
				# Kind-mandatory companions must be there, not silently omitted.
				for comp in config_companions:
					if comp not in links:
						raise ValueError(f"the voice needs {comp} beside its model file")
				names = {n: os.path.basename(p) for n, p in links.items()}
				again = self._same_import(names, cfg)
				if again:  # the same files as before: no second copy in the list
					shutil.rmtree(folder, ignore_errors=True)
					return again, cfg
				_write_json_atomic(self.config_path(key), cfg)
				_write_json_atomic(os.path.join(folder, "files.json"),
					{n: os.path.basename(p) for n, p in links.items()})
				with open(os.path.join(folder, "imported"), "w", encoding="utf-8") as f:
					f.write(os.path.basename(onnx_src))
				open(os.path.join(folder, "installed"), "w").close()
				self._register_imported(key, cfg)
			except BaseException:
				shutil.rmtree(folder, ignore_errors=True)
				raise
		return key, cfg

	def remove(self, key):
		"""Delete a voice, and shared files no other installed voice uses."""
		if not _VOICE_KEY_RE.match(key or ""):
			raise ValueError(f"bad voice key: {key}")
		with self._lock:
			folder = self.voice_dir(key)
			# Delete first, and only unregister once the folder is really
			# gone: a failed rmtree (antivirus, a still-mapped model) must
			# not leave a "deleted" voice that resurrects at next start.
			if os.path.exists(folder):
				shutil.rmtree(folder)
				if os.path.exists(folder):
					raise IOError(f"{key}: its folder could not be deleted")
			try:
				os.remove(os.path.join(self.root, "samples", key + ".mp3"))
			except OSError:
				pass
			if key not in self._catalog_keys:
				entry = self.voices.pop(key, None)
				if entry:
					fam = (entry.get("language") or {}).get("family", "")
					lst = self.languages.get(fam)
					if lst and key in lst:
						lst.remove(key)
						if not lst:
							self.languages.pop(fam, None)
			used = set()
			for other in self.installed():
				try:
					with open(os.path.join(self.voice_dir(other), "files.json"), encoding="utf-8") as f:
						index = json.load(f)
					if not isinstance(index, dict):
						raise ValueError("voice index is not an object")
					used.update(index.values())
				except (OSError, ValueError):
					# Unreadable references: deleting shared files now could
					# take a file this voice still uses. Leave them; the
					# next remove with a readable index collects them.
					return
			if os.path.isdir(self.shared_dir):
				for name in os.listdir(self.shared_dir):
					# Only content-addressed files (and their optimized
					# copies) are collected; a foreign .part belongs to a
					# download in flight and is never touched here.
					if not _SHARED_NAME_RE.match(name):
						continue
					base = name.split(".", 1)[0]
					if base not in used:
						try:
							os.remove(os.path.join(self.shared_dir, name))
						except OSError:
							pass

	@staticmethod
	def _looks_like_mp3(path):
		try:
			with open(path, "rb") as f:
				head = f.read(3)
		except OSError:
			return False
		return len(head) == 3 and (head[:3] == b"ID3" or head[0] == 0xFF and head[1] & 0xE0 == 0xE0)

	def sample(self, key):
		"""The voice's recording (MP3) to hear before downloading it; fetched once.

		No store lock is held across the network fetch (a trickling endpoint
		must not freeze deletes and installs behind it): each fetch writes
		its own part file and only the final rename takes the lock. A cached
		file that is not MP3 audio (an error page, a captive portal) is
		discarded and fetched again instead of being played forever."""
		url = self.voices[key].get("sample_url")
		if not url:
			return None
		folder = os.path.join(self.root, "samples")
		dest = os.path.join(folder, key + ".mp3")
		if os.path.isfile(dest) and self._looks_like_mp3(dest):
			return dest
		os.makedirs(folder, exist_ok=True)
		part = dest + f".{os.getpid()}.{threading.get_ident()}.part"
		try:
			done = 0
			started = time.monotonic()
			with _open(url) as r, open(part, "wb") as out:
				while True:
					if time.monotonic() - started > 60:
						raise IOError(f"{url}: sample download timed out")
					block = r.read(1 << 16)
					if not block:
						break
					done += len(block)
					if done > 20 * 1024 * 1024:
						raise IOError(f"{url}: sample larger than 20 MB")
					out.write(block)
			if not self._looks_like_mp3(part):
				raise IOError(f"{url}: the sample is not MP3 audio")
			with self._lock:
				if os.path.isfile(dest) and self._looks_like_mp3(dest):
					os.remove(part)
				else:
					os.replace(part, dest)
		except BaseException:
			try:
				os.remove(part)
			except OSError:
				pass
			raise
		return dest

	def remove_all(self):
		"""Delete every voice. ONNX Runtime stays while loaded (Windows keeps a loaded DLL)."""
		with self._lock:
			shutil.rmtree(os.path.join(self.root, "samples"), ignore_errors=True)
			shutil.rmtree(os.path.join(self.root, "phraseCache"), ignore_errors=True)
			shutil.rmtree(self.voices_dir, ignore_errors=True)
			shutil.rmtree(self.shared_dir, ignore_errors=True)
			try:
				os.remove(self.runtime)
			except OSError:
				pass
			for name in (os.listdir(self.root) if os.path.isdir(self.root) else ()):
				if name.startswith("onnxruntime-") and name.endswith(".part"):
					try:
						os.remove(os.path.join(self.root, name))
					except OSError:
						pass
			# Imported voices exist only in memory as well as on disk: drop
			# them, or the panel keeps listing ghost voices until restart.
			for key in [k for k in self.voices if k not in self._catalog_keys]:
				self.voices.pop(key, None)
			self.languages = {k: list(v) for k, v in self._catalog_languages.items()}
