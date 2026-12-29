"""Build this fork's eSpeak NG for the NVDA add-on (Windows, Visual Studio).

Compiles the voice data once and the engine DLL for 64-bit NVDA (2026.1 and
later) and 32-bit NVDA (older releases), then copies them into the add-on:

	addon/synthDrivers/espeak-ng-data/           the data, laid out as NVDA's own
	addon/synthDrivers/espeakAdvanced/x64/espeak-ng.dll
	addon/synthDrivers/espeakAdvanced/x86/espeak-ng.dll

Run it before `scons`. Needs Visual Studio (or its Build Tools) with the C
compiler, and CMake.
"""

import glob
import html
import json
import os
import re
import shutil
import subprocess
import sys
import urllib.parse

HERE = os.path.dirname(os.path.abspath(__file__))
REPO = os.path.dirname(HERE)
BUILD = os.path.join(REPO, "build-nvda")
DRIVERS = os.path.join(HERE, "addon", "synthDrivers")
PACKAGE = os.path.join(DRIVERS, "espeakAdvanced")


def find_vcvarsall():
	vswhere = os.path.expandvars(r"%ProgramFiles(x86)%\Microsoft Visual Studio\Installer\vswhere.exe")
	if os.path.exists(vswhere):
		path = subprocess.run(
			[vswhere, "-latest", "-products", "*", "-property", "installationPath"],
			capture_output=True,
			text=True,
		).stdout.strip()
		candidate = os.path.join(path, "VC", "Auxiliary", "Build", "vcvarsall.bat")
		if path and os.path.exists(candidate):
			return candidate
	sys.exit("Visual Studio with the C++ tools was not found (vswhere.exe found no installation).")


def run_in_vs(vcvarsall, arch, commands):
	"""Run commands in one cmd.exe that has the arch's compiler environment."""
	# A batch file, because cmd /c mangles a command line with several quoted paths.
	os.makedirs(BUILD, exist_ok=True)
	batch = os.path.join(BUILD, f"build-{arch}.bat")
	with open(batch, "w") as f:
		f.write("@echo off\r\n")
		for line in [f'call "{vcvarsall}" {arch} >nul'] + commands:
			f.write(f"{line} || exit /b 1\r\n")
	subprocess.run(["cmd", "/d", "/c", batch], check=True)


def copy_cpp_library(vcvarsall):
	"""msvcp140_1.dll, which ONNX Runtime needs and NVDA does not ship (natural._load_cpp_library)."""
	redist = os.path.join(os.path.dirname(vcvarsall), "..", "..", "Redist", "MSVC")
	found = glob.glob(os.path.join(redist, "*", "x64", "Microsoft.VC*.CRT", "msvcp140_1.dll"))
	if not found:
		sys.exit("msvcp140_1.dll was not found: install the Visual C++ redistributables with Visual Studio.")
	shutil.copy2(max(found), os.path.join(PACKAGE, "x64"))


def build_data(vcvarsall):
	out = os.path.join(BUILD, "data")
	run_in_vs(vcvarsall, "x64", [
		f'cmake -S "{REPO}" -B "{out}" -G "NMake Makefiles" -DCMAKE_BUILD_TYPE=Release -DENABLE_TESTS=OFF',
		f'cmake --build "{out}" --target data',
	])
	return os.path.join(out, "espeak-ng-data")


def fetch_ort_headers():
	"""ONNX Runtime's C API headers from the NuGet package the add-on downloads its DLL from.

	Each header is SHA-256-pinned and re-verified on every run: a truncated
	corrupt cached header (non-zero size) used to pass the existence check
	forever and break the C build confusingly."""
	sys.path.insert(0, PACKAGE)
	import naturalStore

	include = os.path.join(BUILD, f"ort-{naturalStore.ORT_VERSION}-include")
	import hashlib

	def ok(name):
		path = os.path.join(include, name)
		try:
			if os.path.getsize(path) == 0:
				return False
			with open(path, "rb") as f:
				return hashlib.sha256(f.read()).hexdigest() == ORT_HEADER_SHA256[name]
		except OSError:
			return False

	missing = [name for name in ORT_HEADERS if not ok(name)]
	if missing:
		os.makedirs(include, exist_ok=True)
		for name in missing:
			dest = os.path.join(include, name)
			with naturalStore.discarded_on_error(naturalStore.fetch_zip_member(
					naturalStore.ORT_PACKAGE, "build/native/include/" + name, dest)) as part:
				with open(part, "rb") as f:
					digest = hashlib.sha256(f.read()).hexdigest()
				if digest != ORT_HEADER_SHA256[name]:
					sys.exit(f"{name} from the ONNX Runtime package does not match its pinned hash")
				os.replace(part, dest)
	return include


ORT_HEADERS = ("onnxruntime_c_api.h", "onnxruntime_error_code.h", "onnxruntime_ep_c_api.h")
# SHA-256 of those headers in Microsoft's ONNX Runtime 1.32.0 NuGet package
# (verified against a fresh download when pinned).
ORT_HEADER_SHA256 = {
	"onnxruntime_c_api.h": "46b146f79b611682cff95e000a3f9b58983e7a915687159e12d0e9a29f0d948c",
	"onnxruntime_error_code.h": "6690bf0df3f7a7a9c4f38597dc3232042e432b48ea166cb5672f72a49d32b742",
	"onnxruntime_ep_c_api.h": "2e6c2de471dedfda120e8579c4a5e23052a4883d45ce8848c40dd0f5b7f896a1",
}


def pe_machine(path):
	"""The PE Machine field of a DLL (0x8664 x64, 0x14c x86), or 0."""
	try:
		with open(path, "rb") as f:
			head = f.read(4096)
		if head[:2] != b"MZ" or len(head) < 0x40:
			return 0
		offset = int.from_bytes(head[0x3C:0x40], "little")
		if offset + 6 > len(head) or head[offset:offset + 4] != b"PE\0\0":
			return 0
		return int.from_bytes(head[offset + 4:offset + 6], "little")
	except OSError:
		return 0


def build_dll(vcvarsall, arch, ort_include=None):
	out = os.path.join(BUILD, arch)
	natural = f' -DORT_INCLUDE="{ort_include}"' if ort_include else ""
	run_in_vs(vcvarsall, arch, [
		f'cmake -S "{os.path.join(HERE, "engine")}" -B "{out}" -G "NMake Makefiles" -DCMAKE_BUILD_TYPE=Release{natural}',
		f'cmake --build "{out}" --target espeak-ng',
	])
	want_machine = 0x8664 if arch == "x64" else 0x14C
	# Not by age: with nothing to recompile, a good DLL keeps its old date.
	found = [p for p in glob.glob(os.path.join(out, "**", "espeak-ng.dll"), recursive=True)
		if pe_machine(p) == want_machine]
	if not found:
		sys.exit(f"espeak-ng.dll was not built for {arch}")
	# Newest wins: a stray older DLL under the build dir is never packaged.
	return max(found, key=os.path.getmtime)


PIPER_ASSETS = os.path.join(REPO, "android", "assets", "piper")
# Beside the kept voices, as in the Android app: English tiny-voca.
EXTRA_KEYS = {"en": ["en_US-tiny_voca_f2-medium", "en_US-tiny_voca_m2-medium"]}
KINDS = ("espeak", "text", "lithuanian", "kitten", "paradee", "tiny_voca", "pocket")
ONLY_KEPT = {"ur"}


# Android resource folders for languages whose code differs there.
ANDROID_RES = {"en": "values", "id": "values-in", "no": "values-nb"}


def sample_text(lang, language):
	"""The Android app's "sample of text spoken in <language>" in that language (Listen)."""
	res = os.path.join(REPO, "android", "res")
	path = os.path.join(res, ANDROID_RES.get(lang, f"values-{lang}"), "strings.xml")
	if not os.path.exists(path):
		path = os.path.join(res, f"values-b+{lang}", "strings.xml")  # three-letter codes: ckb, bho...
	native = language.get("name_native") or language.get("name_english") or lang
	try:
		with open(path, encoding="utf-8") as f:
			m = re.search(r'<string name="sample_text"[^>]*>(.*?)</string>', f.read())
	except OSError:
		m = None
	if not m:
		return native
	text = html.unescape(m.group(1).replace("\\'", "'").replace('\\"', '"'))
	return text.replace("%1$s", native).replace("%s", native)


PIPER_REPO = "https://huggingface.co/rhasspy/piper-voices/resolve/main/"
PIPER_SAMPLES = "https://rhasspy.github.io/piper-samples/samples/"
EXTRA_SAMPLES = "https://github.com/animeshahilya/sherpa-onnx-respin-syspin/releases/download/samples-v1/"
DEFAULT_SPEAKER = {
	"af_ZA-google-medium": 7,
	"ku_TR-berfin_renas-medium": 1,
	"si_LK-google-medium": 1,
}


def sample_url(key, entry):
	"""A recording of the voice, as the Android app plays before download (PiperCatalog.CatalogVoice.sampleUrl).

	The sample directory comes from the voice's own model file (the catalog
	file whose name carries the key), never an arbitrary first .onnx; a
	bare file name has no sample directory, so there is no recording."""
	onnxs = sorted(p for p in entry.get("files", {}) if p.endswith(".onnx"))
	if not onnxs:
		return None
	main = next((p for p in onnxs if key in p.rsplit("/", 1)[-1]), onnxs[0])
	directory = main.rsplit("/", 1)[0] if "/" in main else ""
	if entry["base_url"].startswith("https://huggingface.co/rhasspy/piper-voices/"):
		if not directory:
			return None
		spk = DEFAULT_SPEAKER.get(key, 0)
		return urllib.parse.quote(PIPER_SAMPLES + directory + f"/speaker_{spk}.mp3", safe=":/")
	if entry["base_url"] != PIPER_REPO:
		return EXTRA_SAMPLES + urllib.parse.quote(key, safe="") + ".mp3"
	if not directory:
		return None
	return urllib.parse.quote(PIPER_SAMPLES + directory + "/speaker_0.mp3", safe=":/")


def drop_missing_samples(voices, known):
	"""Drop sample URLs that answer 404 (a newly added voice may have no
	recording yet); inconclusive answers (offline, timeouts) keep the URL.
	known: the URLs of the last build, not asked again (a published recording stays)."""
	import urllib.error
	import urllib.request
	from concurrent.futures import ThreadPoolExecutor

	def is_missing(url):
		req = urllib.request.Request(url, method="HEAD", headers={"User-Agent": "eSpeakNGAdvanced-build"})
		try:
			with urllib.request.urlopen(req, timeout=10) as r:
				return r.status == 404
		except urllib.error.HTTPError as e:
			return e.code == 404
		except Exception:
			return False

	with_url = [v for v in voices.values() if v.get("sample_url") and v["sample_url"] not in known]
	if not with_url:
		return
	try:
		with ThreadPoolExecutor(max_workers=16) as pool:
			missing = list(pool.map(lambda v: is_missing(v["sample_url"]), with_url))
	except Exception:
		return
	for voice, is_missing in zip(with_url, missing):
		if is_missing:
			voice["sample_url"] = None


def write_catalog():
	"""naturalVoices.json: all Android catalog voices, graded kept ones first per language."""
	def load(name, folder=PIPER_ASSETS):
		with open(os.path.join(folder, name), encoding="utf-8") as f:
			return json.load(f)

	# Pocket has a list of its own here: the app's names the files for an engine the add-on does not have.
	entries = {**load("extra_voices.json"), **load("pocket_voices.json", os.path.dirname(os.path.abspath(__file__)))}
	tones = load("voice_tone.json")
	kept = load("kept_voices.json")
	kept_set = {k for keys in kept.values() for k in keys}
	languages, voices = {}, {}

	def add_entry(lang, key):
		entry = entries.get(key)
		if entry is None:
			# A kept/extra voice that vanished from the catalogs is a build
			# error, not a silent omission from the add-on.
			sys.exit(f"voice {key} is listed for {lang} but missing from the Android catalogs")
		for field in ("language", "base_url", "files"):
			if field not in entry:
				sys.exit(f"voice {key} has no {field} in the Android catalogs")
		family = (entry.get("language") or {}).get("family", "")
		if family and family != lang:
			sys.exit(f"voice {key} is listed under {lang} but its family is {family}")
		v = {k: entry[k] for k in ("language", "base_url", "source", "license", "files") if k in entry}
		if "extra_files" in entry:
			v["extra_files"] = entry["extra_files"]
		v["sample_url"] = sample_url(key, entry)
		v["kept"] = key in kept_set
		if key in tones:
			v["tone"] = tones[key]
		voices[key] = v
		languages.setdefault(lang, [])
		if key not in languages[lang]:
			languages[lang].append(key)

	for lang, keys in kept.items():
		for key in keys + EXTRA_KEYS.get(lang, []):
			add_entry(lang, key)
	for key in sorted(entries):
		if key in voices:
			continue
		lang = (entries[key].get("language") or {}).get("family", "")
		if not lang:
			continue
		if lang in ONLY_KEPT and key not in kept_set:
			continue
		add_entry(lang, key)
	dest = os.path.join(PACKAGE, "naturalVoices.json")
	known = set()
	if os.path.exists(dest):
		with open(dest, encoding="utf-8") as f:
			known = {v.get("sample_url") for v in json.load(f)["voices"].values()}
	drop_missing_samples(voices, known)
	samples = {lang: sample_text(lang, voices[keys[0]]["language"]) for lang, keys in languages.items() if keys}
	tmp = dest + ".tmp"
	with open(tmp, "w", encoding="utf-8", newline="\n") as f:
		json.dump(
			{"languages": languages, "voices": voices, "samples": samples},
			f, ensure_ascii=False, indent="\t", sort_keys=True,
		)
		f.write("\n")
	os.replace(tmp, dest)
	write_import_maps()
	return len(voices)


def write_import_maps():
	"""naturalImportMaps.json: the app's import_maps.json plus the languages eSpeak reads."""
	with open(os.path.join(REPO, "android", "assets", "piper", "import_maps.json"), encoding="utf-8") as f:
		maps = json.load(f)
	maps.pop("about")
	found = []
	for folder, _dirs, files in os.walk(os.path.join(REPO, "espeak-ng-data", "lang")):
		for name in files:
			with open(os.path.join(folder, name), encoding="utf-8") as f:
				text = f.read()
			code = re.search(r"^language\s+([a-z]{2,3})\b(?!-)", text, re.M)
			title = re.search(r"^name\s+(.+)", text, re.M)
			if code and title and code[1] != "xex":  # a test voice
				found.append(({"nb": "no", "cmn": "zh"}.get(code[1], code[1]), title[1].strip()))
	names = {}
	for code, title in sorted(found, key=lambda v: (len(v[0]), v)):
		# "Greek", and "Greek (Ancient)" for the second language of that name
		short = title.split("(")[0].strip()
		names.setdefault(code, title if short in names.values() else short)
	maps["languages"] = names
	with open(os.path.join(PACKAGE, "naturalImportMaps.json"), "w", encoding="utf-8", newline="\n") as f:
		json.dump(maps, f, ensure_ascii=False, sort_keys=True)
		f.write("\n")


def main():
	print(f"Natural voices: {write_catalog()}")
	vcvarsall = find_vcvarsall()
	data = build_data(vcvarsall)
	target = os.path.join(DRIVERS, "espeak-ng-data")
	# Build the whole data tree beside the target and swap it in: an
	# interrupted copy must never leave a half-copied tree to be packaged.
	staging = target + ".staging"
	shutil.rmtree(staging, ignore_errors=True)
	shutil.copytree(data, staging)
	android_data = os.path.join(REPO, "android", "data")
	for sub in ("numbers", "lithuanian", "hinglish"):
		src_sub = os.path.join(android_data, sub)
		if not os.path.isdir(src_sub):
			shutil.rmtree(staging, ignore_errors=True)
			sys.exit(f"required Android data is missing: {src_sub}")
		shutil.copytree(src_sub, os.path.join(staging, sub), dirs_exist_ok=True)
	backup = target + ".old"
	shutil.rmtree(backup, ignore_errors=True)
	if os.path.exists(target):
		try:
			os.rename(target, backup)
		except OSError:
			shutil.rmtree(staging, ignore_errors=True)
			sys.exit(f"Cannot clear {target} (NVDA running with the add-on installed?): "
				"close NVDA and re-run")
	os.rename(staging, target)
	shutil.rmtree(backup, ignore_errors=True)
	# Natural voices are for 64-bit NVDA only (ONNX Runtime's x64 DLL).
	ort_include = fetch_ort_headers()
	for arch, folder in (("x64", "x64"), ("x86", "x86")):
		dll = build_dll(vcvarsall, arch, ort_include if arch == "x64" else None)
		os.makedirs(os.path.join(PACKAGE, folder), exist_ok=True)
		dest_dll = os.path.join(PACKAGE, folder, "espeak-ng.dll")
		tmp_dll = dest_dll + ".tmp"
		shutil.copy2(dll, tmp_dll)
		os.replace(tmp_dll, dest_dll)
		print(f"{folder}: {dll}")
	copy_cpp_library(vcvarsall)
	print(f"Data: {target}")


if __name__ == "__main__":
	main()
