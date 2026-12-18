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
import shutil
import socket
import struct
import threading
import time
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
# Where ORT_MEMBER's deflated bytes sit in that package (start, length, method): read
# straight away instead of the zip index, which took four ~1.2 s requests to nuget.org.
ORT_AT = (171375657, 7192376, zipfile.ZIP_DEFLATED)

_HERE = os.path.dirname(os.path.abspath(__file__))
CATALOG = os.path.join(_HERE, "naturalVoices.json")
_USER_AGENT = "eSpeakNGAdvanced-NVDA"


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
	addresses = list(found.get(socket.AF_INET6) or ()) + list(found.get(socket.AF_INET) or ())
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
	zip's index is read first."""
	if at is None:
		raw = _RangeFile(url)
		with zipfile.ZipFile(io.BufferedReader(raw, 1 << 16)) as z:
			info = z.getinfo(member)
		# The member's own bytes: local header, then compressed data.
		with _open(url, info.header_offset, info.header_offset + 29) as r:
			head = r.read()
		name_len, extra_len = struct.unpack("<HH", head[26:30])
		at = (info.header_offset + 30 + name_len + extra_len, info.compress_size, info.compress_type)
	start, length, method = at
	data = _fetch_range(url, start, length, progress, cancel)
	part = dest + ".part"
	try:
		with open(part, "wb") as out:
			out.write(zlib.decompress(bytes(data), -15) if method == zipfile.ZIP_DEFLATED else data)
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
			# Re-verify on reuse: the name is the checksum, but a file
			# truncated or corrupted on disk (bit rot, antivirus) otherwise
			# failed every load of every voice sharing it, forever.
			try:
				if _digest(dest, "md5") == md5 and (not size or os.path.getsize(dest) == size):
					return dest
			except OSError:
				pass  # fall through and fetch it again
		part = dest + ".part"
		done = 0
		digest = hashlib.md5()
		try:
			with _open(url) as r, open(part, "wb") as out:
				while True:
					if cancel is not None and cancel.is_set():
						raise Cancelled()
					block = r.read(1 << 16)
					if not block:
						break
					out.write(block)
					digest.update(block)
					done += len(block)
					if size and done > size:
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
			os.remove(self.runtime)
		os.makedirs(self.root, exist_ok=True)
		part = fetch_zip_member(ORT_PACKAGE, ORT_MEMBER, self.runtime, progress, cancel, ORT_AT)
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
				try:
					with open(os.path.join(self.voice_dir(other), "files.json"), encoding="utf-8") as f:
						used.update(json.load(f).values())
				except (OSError, ValueError):
					# Unreadable references: deleting shared files now could
					# take a file this voice still uses. Leave them; the
					# next remove with a readable index collects them.
					return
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
		# Locked, capped and cleaned up: two Listen clicks used to write the
		# same .part at once (corrupt MP3) and a trickling endpoint filled
		# the disk with no bound.
		with self._lock:
			if not os.path.isfile(dest):
				os.makedirs(folder, exist_ok=True)
				part = dest + ".part"
				try:
					done = 0
					with _open(url) as r, open(part, "wb") as out:
						while True:
							block = r.read(1 << 16)
							if not block:
								break
							done += len(block)
							if done > 20 * 1024 * 1024:
								raise IOError(f"{url}: sample larger than 20 MB")
							out.write(block)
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
