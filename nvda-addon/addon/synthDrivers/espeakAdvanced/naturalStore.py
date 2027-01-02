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

import contextlib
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
SUPPORTED_KINDS = frozenset({"espeak", "text", "lithuanian", "kitten", "paradee", "tiny_voca", "phonon"})
# A voice key is one path component under voices/: it must never be a dot
# segment or carry a separator (imported file names are user-controlled).
_VOICE_KEY_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._-]*$")
# shared/: files named by their MD5, and what was made from one ("<md5>.1.32.0.ort").
_SHARED_NAME_RE = re.compile(r"^([0-9a-f]{32})(\..+)?$")
# A half-made file this old belongs to no download still running, in any NVDA.
_ABANDONED_SECONDS = 3600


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
		raise TimeoutError(f"DNS lookup timed out for {host}")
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
	with discarded_on_error(_part_of(dest)) as part:
		raw_data = zlib.decompress(bytes(data), -15) if method == zipfile.ZIP_DEFLATED else bytes(data)
		if expected_crc is not None and zlib.crc32(raw_data) & 0xFFFFFFFF != expected_crc:
			raise IOError(f"{url}: {member} failed its zip CRC check")
		with open(part, "wb") as out:
			out.write(raw_data)
	return part


def _part_of(dest, kind="part"):
	"""A name beside dest that only this thread writes to, until it is moved into place."""
	return f"{dest}.{os.getpid()}.{threading.get_ident()}.{kind}"


@contextlib.contextmanager
def discarded_on_error(path):
	"""Whatever goes wrong in the block (a cancel included), the half-made file at path is deleted."""
	try:
		yield path
	except BaseException:
		with contextlib.suppress(OSError):
			os.remove(path)
		raise


def _digest(path, algo):
	h = hashlib.new(algo)
	with open(path, "rb") as f:
		for block in iter(lambda: f.read(1 << 20), b""):
			h.update(block)
	return h.hexdigest()


def _write_json_atomic(path, obj):
	with discarded_on_error(_part_of(path, "tmp")) as tmp:
		with open(tmp, "w", encoding="utf-8") as f:
			json.dump(obj, f)
		os.replace(tmp, path)


def _rename(source, dest):
	"""os.rename, waiting a moment for whoever has a file of the folder open (speech, an antivirus)."""
	for attempt in range(20):
		try:
			return os.rename(source, dest)
		except PermissionError:
			if attempt == 19:
				raise
			time.sleep(0.1)


def _abandoned(path):
	try:
		return time.time() - os.path.getmtime(path) > _ABANDONED_SECONDS
	except OSError:
		return False


# The kinds of natural voice, as the app's PiperCatalog.ENGINES.
ENGINES = {
	"piper": "Piper", "tiny_voca": "Tiny Voca", "kitten": "Kitten", "kokoro": "Kokoro",
	"kale": "Kale", "paradee": "Paradee", "letters": "SYSPIN and Rasa",
}


def engine(key, entry):
	"""Which of ENGINES a catalog voice belongs to, as the app's PiperCatalog.engine."""
	name = key.partition("-")[2]
	for prefix, kind in (
		("tiny_", "tiny_voca"), ("emma", "tiny_voca"), ("kitten_", "kitten"),
		("kokoro_", "kokoro"), ("kale_", "kale"), ("paradee_", "paradee"), ("glas_", "paradee"),
	):
		if name.startswith(prefix):
			return kind
	return "letters" if any("/vits-" in path for path in entry.get("files", ())) else "piper"


def is_for_long_reading(key):
	"""Kokoro: sounds best over a whole book, but starts later (PiperCatalog.isForLongReading)."""
	return "-kokoro_" in key


class Store:
	"""Downloaded voices and the runtime under one folder."""

	# Installing, importing and deleting take this lock, for as long as a whole
	# download: never on NVDA's main or speech thread. One per root, shared by every
	# Store instance for it: a synth switch creates a new Store while the old
	# driver's download thread may still be running.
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
		# Voices being installed, moved to voices/ when complete: a working copy is
		# never touched by a download that fails.
		self.incoming_dir = os.path.join(root, "incoming")
		self.runtime = os.path.join(root, f"onnxruntime-{ORT_VERSION}.dll")
		self.phonon_runtime = os.path.join(root, "phonon.dll")
		with open(CATALOG, encoding="utf-8") as f:
			data = json.load(f)
		self.languages = data["languages"]  # language code -> [keys], best first
		self.voices = data["voices"]  # key -> entry
		self.samples = data.get("samples", {})  # language code -> a sentence for Listen
		self._catalog_keys = frozenset(self.voices)
		self._catalog_languages = {k: list(v) for k, v in self.languages.items()}
		self._files_lock = self._lock_for_root(root)
		self._lock = threading.RLock()  # languages and voices; only ever held for a moment
		self._load_unlisted()

	def language_codes(self):
		"""A snapshot of the language codes, for sorting on another thread."""
		with self._lock:
			return list(self.languages)

	def voice_keys(self, code):
		with self._lock:
			return list(self.languages.get(code, ()))

	def _folders(self):
		"""The keys of the voices on disk, in the catalog or not."""
		return sorted(os.listdir(self.voices_dir)) if os.path.isdir(self.voices_dir) else []

	def _load_unlisted(self):
		"""Imported voices, and downloaded ones the catalog no longer has: they keep speaking."""
		for key in self._folders():
			if key in self.voices or not self.is_installed(key):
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
		with self._lock:
			self.voices[key] = entry
			keys = self.languages.setdefault(fam, [])
			if key not in keys:
				keys.append(key)

	def recommended(self, lang, hidden=()):
		"""The best graded voice of a language, from the engines not in hidden, as on Android."""
		for key in self.voice_keys(lang):
			entry = self.voices.get(key, {})
			if entry.get("kept") and engine(key, entry) not in hidden:
				return key
		return None

	def offered(self, lang, hidden):
		"""A language's voices to list: those of engines not in hidden, and every one on this computer."""
		return [
			key for key in self.voice_keys(lang)
			if engine(key, self.voices.get(key, {})) not in hidden or self.is_installed(key)
		]

	def short_list(self, keys, home=None):
		"""What the voice list opens with, as on Android: the five best graded, one of them from the
		home country where there is one, and every voice on this computer. All of keys (best first)
		when that would hide only one or two."""
		best = list(keys[:5])
		own = next((k for k in keys if home and k.split("-")[0].endswith("_" + home)), None)
		if own and own not in best:
			best[-1] = own
		short = [k for k in keys if k in best or self.is_installed(k)]
		return short if len(keys) - len(short) > 2 else list(keys)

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
		return [k for k in self._folders() if k in self.voices and self.is_installed(k)]

	def _is_imported(self, key):
		return os.path.isfile(os.path.join(self.voice_dir(key), "imported"))

	def _index(self, key):
		"""{the name a voice calls a file: its name in shared/}; raises when unreadable."""
		with open(os.path.join(self.voice_dir(key), "files.json"), encoding="utf-8") as f:
			index = json.load(f)
		if not isinstance(index, dict):
			raise ValueError(f"{key}: its file index is damaged")
		return index

	def outdated(self):
		"""Downloaded voices to download again: the catalog has other files for them now, or some are gone."""
		return [k for k in self.installed()
			if k in self._catalog_keys and not self._is_imported(k) and not self._is_current(k)]

	def _is_current(self, key):
		wanted = {md5 for _url, md5, _size, _name in self.files_of(key)}
		if key in _TASHKEEL_VOICES:
			wanted.add(_TASHKEEL_MD5)
		try:
			index = self._index(key)
			if "model.onnx.json" not in index:  # as add-on 1.0 and 1.1 wrote it
				wanted.discard(_digest(self.config_path(key), "md5"))
		except (OSError, ValueError):
			return False
		return wanted <= set(index.values()) and all(
			os.path.isfile(os.path.join(self.shared_dir, name)) for name in index.values())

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
		cap = max_bytes if max_bytes is not None else (size or 512 * 1024 * 1024)
		started = time.monotonic()
		done = 0
		digest = hashlib.md5()
		with discarded_on_error(_part_of(dest)) as part:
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
		return dest

	def find_phonon_runtime(self):
		"""Path to phonon.dll: downloaded in store root, or bundled beside x64/espeak-ng.dll."""
		for candidate in (getattr(self, "phonon_runtime", ""), os.path.join(_HERE, "x64", "phonon.dll")):
			if candidate and os.path.isfile(candidate):
				return candidate
		return None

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
		with discarded_on_error(fetch_zip_member(ORT_PACKAGE, ORT_MEMBER, self.runtime, progress, cancel, ORT_AT)) as part:
			if _digest(part, "sha256") != ORT_SHA256:
				raise IOError("ONNX Runtime download is damaged (checksum differs)")
			os.replace(part, self.runtime)
		return self.runtime

	def install(self, key, progress=None, cancel=None):
		"""Download a voice (and ONNX Runtime with the first one).

		progress(label, done, total) is called from this thread. A copy already
		installed keeps working until the new one is complete, and after a
		download that fails or is cancelled."""
		with self._files_lock:
			self.ensure_runtime(lambda d, t: progress and progress("ONNX Runtime", d, t), cancel)
			staging = os.path.join(self.incoming_dir, key)
			shutil.rmtree(staging, ignore_errors=True)
			os.makedirs(staging)
			try:
				links = self._download(key, os.path.join(staging, "model.onnx.json"), progress, cancel)
				_write_json_atomic(os.path.join(staging, "files.json"),
					{n: os.path.basename(p) for n, p in links.items()})
				open(os.path.join(staging, "installed"), "w").close()
				self._put_in_place(key, staging)
			finally:
				shutil.rmtree(staging, ignore_errors=True)

	def update(self, key, cancel=None):
		"""install(), unless the voice was deleted meanwhile."""
		with self._files_lock:
			if self.is_installed(key):
				self.install(key, cancel=cancel)

	def _put_in_place(self, key, staging):
		folder, old = self.voice_dir(key), staging + ".old"
		os.makedirs(self.voices_dir, exist_ok=True)
		shutil.rmtree(old, ignore_errors=True)
		if os.path.isdir(folder):
			_rename(folder, old)
		try:
			_rename(staging, folder)
		except OSError:
			if os.path.isdir(old):
				_rename(old, folder)
			raise
		shutil.rmtree(old, ignore_errors=True)

	def _download(self, key, config_path, progress, cancel):
		"""Every file of a voice into shared/, its config also to config_path; returns {name: path}.

		Catalog files come first, then the companions its config names (Kitten's
		style, Phonon's voice state, dictionaries), each MD5 once."""
		entry = self.voices[key]
		plan = [(url, md5, size or 0, "model.onnx.json" if name.endswith(".onnx.json") else "model.onnx")
			for url, md5, size, name in self.files_of(key)]
		if not any(name == "model.onnx.json" for _u, _m, _s, name in plan):
			raise IOError(f"{key}: the catalog lists no config file")
		# extra_files only gives the companions' names and sizes; where they
		# are hosted is in the voice's config, read below.
		sizes = {i["md5_digest"]: i.get("size_bytes", 0) for i in (entry.get("extra_files") or {}).values()}
		sizes.update({md5: size for _url, md5, size, _name in plan})
		# Files already in the shared store do not count.
		total = sum(size for md5, size in sizes.items() if not os.path.isfile(os.path.join(self.shared_dir, md5)))
		finished = 0
		links = {}

		def fetch(url, md5, size, name, max_bytes=None):
			nonlocal finished
			moved = 0  # what this file really transferred: 0 when it was here, all of it when it was damaged

			def track(done, _size):
				nonlocal moved
				moved = done
				if progress:
					progress(name, finished + done, max(total, finished + done, 1))

			links[name] = self._fetch(url, md5, size, track, cancel, max_bytes=max_bytes)
			finished += moved

		for url, md5, size, name in plan:
			fetch(url, md5, size, name)
		shutil.copyfile(links["model.onnx.json"], config_path)
		with open(config_path, encoding="utf-8") as f:
			companions = naturalImport.companions(json.load(f))
		for name, info in companions.items():
			md5, size = info["md5_digest"], info.get("size_bytes", 0)
			if md5 not in sizes and not os.path.isfile(os.path.join(self.shared_dir, md5)):
				total += size
			fetch(entry["base_url"] + info["path"], md5, size, name)
		if key in _TASHKEEL_VOICES:
			fetch(_TASHKEEL_URL, _TASHKEEL_MD5, 0, "barq.tash", max_bytes=_TASHKEEL_MAX_BYTES)
		if progress:
			progress("done", max(total, finished, 1), max(total, finished, 1))
		return links

	def path(self, key, name):
		"""The file a voice calls name (model.onnx, decoder.onnx, style.bin...)."""
		index = self._index(key)
		if name not in index:
			raise IOError(f"{key}: its file index is damaged (missing {name})")
		return os.path.join(self.shared_dir, index[name])

	def optional_path(self, key, name):
		"""Like path(), or a file inside the voice directory, or None if absent."""
		try:
			mapped = self._index(key).get(name)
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
		with discarded_on_error(_part_of(dest)) as part:
			shutil.copyfile(src_path, part)
			os.replace(part, dest)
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
		"""The key of an imported voice with these stored files, this language and this speaker of the model, or None."""
		def voice(config):
			return config.get("language"), config.get("default_speaker_id") or 0

		for key in self.installed():
			if not self._is_imported(key):
				continue
			try:
				if self._index(key) != names:
					continue
				with open(self.config_path(key), encoding="utf-8") as f:
					if voice(json.load(f)) == voice(cfg):
						return key
			except (OSError, ValueError, AttributeError):
				continue
		return None

	def _fetch_published(self, info):
		"""A file of our voice releases an imported voice needs and that was not picked with it."""
		path = info.get("path", "")
		if not re.fullmatch(r"[A-Za-z0-9._-]+/[A-Za-z0-9._-]+", path) or ".." in path:
			raise ValueError(f"its config names an unknown file: {path}")
		return self._fetch(self.RELEASES + path, info["md5_digest"], info.get("size_bytes", 0), None, None)

	def _store_import(self, found):
		onnx_src, cfg, by_name = found.model, found.config, found.files
		kind = cfg.get("phoneme_type", "espeak")
		if kind not in SUPPORTED_KINDS:
			raise naturalImport.Problem("unsupported", f"phoneme_type {kind}")
		if kind in ("espeak", "text", "lithuanian", "tiny_voca", "paradee") \
				and not isinstance(cfg.get("phoneme_id_map"), dict):
			raise naturalImport.Problem("unsupported", "no phoneme_id_map")
		if kind == "kitten" and not isinstance(cfg.get("kitten"), dict):
			raise naturalImport.Problem("unsupported", "no kitten block")
		if kind == "tiny_voca" and (cfg.get("espeak") or {}).get("voice") == "ja":
			comps = naturalImport.companions(cfg)
			reader = (cfg.get("tiny_voca") or {}).get("reader")
			if reader == "ja_yomi":
				for req in ("reading.onnx", "accent.onnx", "yomi.json"):
					if req not in comps:
						raise naturalImport.Problem("missing_file", file=req)
			elif "japanese.dic" not in comps:
				raise naturalImport.Problem("missing_file", file="japanese.dic")
		stem = os.path.basename(onnx_src or "voice.onnx")[:-5]
		lang_code = cfg.get("language", {}).get("code", "local") if isinstance(cfg.get("language"), dict) else "local"
		raw_key = found.key or (stem if "-" in stem else f"{lang_code}-{stem}-medium")
		key = re.sub(r"[^A-Za-z0-9._-]", "_", raw_key) or "local_voice"
		if not _VOICE_KEY_RE.match(key):
			raise ValueError(f"the file name {stem} cannot be used as a voice name")
		with self._files_lock:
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
				links = {"model.onnx": self._store_shared(onnx_src) if onnx_src else self._fetch_published(found.download)}
				config_companions = naturalImport.companions(cfg)
				comp_names = {"decoder.onnx", "tokens.txt", "tokenizer.json", "style.bin", "barq.tash", "tashkeel.ort"}
				comp_names.update(config_companions.keys())
				for comp in sorted(comp_names):
					src_comp = naturalImport.picked_companion(by_name, comp, config_companions.get(comp))
					if src_comp:
						links[comp] = self._store_shared(src_comp)
				# Kind-mandatory companions must be there, not silently omitted.
				for comp, info in config_companions.items():
					if comp not in links:
						if not info.get("path"):
							raise naturalImport.Problem("missing_file", file=comp)
						links[comp] = self._fetch_published(info)
				names = {n: os.path.basename(p) for n, p in links.items()}
				again = self._same_import(names, cfg)
				if again:  # the same files as before: no second copy in the list
					shutil.rmtree(folder, ignore_errors=True)
					return again, cfg
				_write_json_atomic(self.config_path(key), cfg)
				_write_json_atomic(os.path.join(folder, "files.json"), names)
				with open(os.path.join(folder, "imported"), "w", encoding="utf-8") as f:
					f.write(stem)
				open(os.path.join(folder, "installed"), "w").close()
				self._register_imported(key, cfg)
			except BaseException:
				shutil.rmtree(folder, ignore_errors=True)
				self._collect()  # its files are already in shared/
				raise
		return key, cfg

	def remove(self, key):
		"""Delete a voice, and shared files no other installed voice uses."""
		if not _VOICE_KEY_RE.match(key or ""):
			raise ValueError(f"bad voice key: {key}")
		with self._files_lock:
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
				with self._lock:
					fam = ((self.voices.pop(key, None) or {}).get("language") or {}).get("family", "")
					keys = self.languages.get(fam)
					if keys and key in keys:
						keys.remove(key)
						if not keys:
							self.languages.pop(fam, None)
			self._collect()

	# The Japanese voices' dictionary, which eSpeak reads kanji with too (KanjiReader on Android)
	RELEASES = "https://github.com/animeshahilya/sherpa-onnx-respin-syspin/releases/download/"
	KANJI = (RELEASES + "community-v1/japanese.dic",
		"1e50526628fdbfe2c429e13deff1a8d9", 13782160)
	keepKanji = False  # wanted without a Japanese voice

	def kanji(self):
		"""The dictionary's path, or None while it is not here."""
		_url, md5, size = self.KANJI
		path = os.path.join(self.shared_dir, md5)
		try:
			return path if os.path.getsize(path) == size else None
		except OSError:
			return None

	def fetch_kanji(self):
		"""Download the dictionary, unless it is here. Not on NVDA's main or speech thread."""
		with self._files_lock:
			if self.kanji() is None:
				self._fetch(*self.KANJI, None, None)

	def _collect(self):
		"""Delete the shared files no voice on disk uses. Call with _files_lock."""
		if not os.path.isdir(self.shared_dir):
			return
		try:
			used = {name for key in self._folders() if self.is_installed(key) for name in self._index(key).values()}
		except (OSError, ValueError):
			# Unreadable references: deleting now could take a file this voice
			# still uses. The next time the index is readable collects them.
			return
		if self.keepKanji:
			used.add(self.KANJI[1])
		for name in os.listdir(self.shared_dir):
			m = _SHARED_NAME_RE.match(name)
			if not m:
				continue
			path = os.path.join(self.shared_dir, name)
			if name.endswith((".part", ".tmp")):
				gone = _abandoned(path)
			elif name.endswith(".ort"):  # optimized for one version of ONNX Runtime
				gone = m[1] not in used or not name.startswith(f"{m[1]}.{ORT_VERSION}.")
			else:
				gone = m[1] not in used
			if gone:
				with contextlib.suppress(OSError):  # still loaded: next time
					os.remove(path)

	def collect(self):
		"""Delete files no voice uses any more, as after an update."""
		with self._files_lock:
			self._collect()

	def tidy(self):
		"""Clear what a download cut short by NVDA's end, or an older add-on, left behind."""
		with self._files_lock:
			if os.path.isdir(self.incoming_dir):
				for name in os.listdir(self.incoming_dir):
					key = name[:-4]
					if name.endswith(".old") and not self.is_installed(key):
						# NVDA ended between the two moves of an update.
						shutil.rmtree(self.voice_dir(key), ignore_errors=True)
						_rename(os.path.join(self.incoming_dir, name), self.voice_dir(key))
				shutil.rmtree(self.incoming_dir, ignore_errors=True)
			for key in self._folders():
				if not self.is_installed(key):
					shutil.rmtree(self.voice_dir(key), ignore_errors=True)
			self._collect()
			anything = any(self.is_installed(key) for key in self._folders())
			for name in os.listdir(self.root) if os.path.isdir(self.root) else ():
				path = os.path.join(self.root, name)
				if name.startswith("onnxruntime-") and (_abandoned(path) if name.endswith(".part") else
						name.endswith(".dll") and not (anything and path in (self.runtime, self.phonon_runtime))):
					with contextlib.suppress(OSError):
						os.remove(path)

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

		Takes no lock, so it works during a download. A cached file that is not
		MP3 audio (an error page, a captive portal) is fetched again."""
		url = self.voices[key].get("sample_url")
		if not url:
			return None
		folder = os.path.join(self.root, "samples")
		dest = os.path.join(folder, key + ".mp3")
		if os.path.isfile(dest) and self._looks_like_mp3(dest):
			return dest
		os.makedirs(folder, exist_ok=True)
		with discarded_on_error(_part_of(dest)) as part:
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
			try:
				os.replace(part, dest)
			except OSError:
				if not self._looks_like_mp3(dest):  # else another Listen got it first, and plays it
					raise
				os.remove(part)
		return dest

	def remove_all(self):
		"""Delete every voice. ONNX Runtime stays while loaded (Windows keeps a loaded DLL)."""
		with self._files_lock:
			for name in ("samples", "phraseCache", "incoming", "voices", "shared"):
				shutil.rmtree(os.path.join(self.root, name), ignore_errors=True)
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
			with self._lock:
				for key in [k for k in self.voices if k not in self._catalog_keys]:
					self.voices.pop(key, None)
				self.languages = {k: list(v) for k, v in self._catalog_languages.items()}
