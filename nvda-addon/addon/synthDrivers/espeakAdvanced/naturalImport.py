# eSpeak NG Advanced for NVDA: voice files made elsewhere.
# Copyright (C) 2026 animeshahilya
# This file is covered by the GNU General Public License version 2 or later.
# See the file COPYING.txt for more details.

"""Reads the voice files people publish, as the Android app's VoiceImport does.

Known kinds, by what the files hold and not by their names: Piper voices (a
config with a phoneme_id_map), sherpa-onnx's Piper, Coqui and MMS voices
(tokens.txt, with the voice's facts in the model's metadata), tiny-voca
(a .json with its symbols), KittenTTS 2 (a voices .npz), Paradee (its config.json
helps) and Pocket TTS voices from its makers' "export-voice" (.safetensors). All
but Piper's get a config written for them; an exported Pocket voice also needs the model it speaks with, downloaded once. No NVDA imports and no ONNX Runtime: the model's
inputs and metadata are read straight from its protobuf.
"""

import ast
import hashlib
import json
import mmap
import os
import re
import struct
import zipfile

MAX_TOTAL = 512 * 1024 * 1024
MAX_FILE = 256 * 1024 * 1024
MAX_FILES = 64
MAX_JSON = 4 * 1024 * 1024
MAX_STATE = 32 * 1024 * 1024  # a minute of Pocket's prompt is about 25 MB; its whole model, no voice, over 70
_STATE = ".safetensors"
_KEPT = (".onnx", ".json", ".npz", ".bin", ".ort", ".dic", _STATE)
_MAPS = os.path.join(os.path.dirname(os.path.abspath(__file__)), "naturalImportMaps.json")
_INFERENCE = {"noise_scale": 0.667, "length_scale": 1.0, "noise_w": 0.8}
_TINY_VOCA = {"tokens", "stress", "voice", "speed", "pitch_shift", "pitch_range"}


class Problem(ValueError):
	"""Why files hold no voice for this add-on: the settings page has words for each code, as the app does."""

	def __init__(self, code, detail="", **names):
		super().__init__(f"{code} {detail or names or ''}".strip())
		self.code, self.names = code, names


class LanguageNeeded(ValueError):
	"""The files do not say which language the voice speaks: ask, and import again with it."""


class Found:
	"""A voice's files in this add-on's own layout."""

	def __init__(self, model, config, files, key=None, download=None):
		self.model, self.config, self.files, self.key = model, config, files, key
		self.download = download  # the model's {path, md5_digest, size_bytes} in our releases, when model is None


def unpack(paths, folder):
	"""The picked files, with a .zip or tar archive replaced by the voice files in it."""
	out, seen, total = [], set(), 0

	def keep(name, size, source):
		nonlocal total
		base = os.path.basename(name.replace("\\", "/"))
		if base.startswith(".") or not (base.lower().endswith(_KEPT) or base.lower() == "tokens.txt"):
			return  # espeak-ng-data, scripts, model cards
		if base.lower() in seen:
			raise Problem("several", f"{base} twice")
		seen.add(base.lower())
		if len(seen) > MAX_FILES or size > MAX_FILE or total + size > MAX_TOTAL:
			raise ValueError("the archive is too large to be a voice")
		total += size
		path = os.path.join(folder, base)
		left = size
		with source() as src, open(path, "wb") as dst:
			while left > 0:
				block = src.read(min(left, 1 << 20))
				if not block:
					raise ValueError("the archive is damaged")
				dst.write(block)
				left -= len(block)
		out.append(path)

	for path in paths:
		with open(path, "rb") as f:
			head = f.read(263)
		if head[:4] == b"PK\x03\x04" and not path.lower().endswith(".npz"):
			with zipfile.ZipFile(path) as z:
				for info in z.infolist():
					if not info.is_dir():
						keep(info.filename, info.file_size, lambda i=info: z.open(i))
		elif head[:3] == b"BZh" or head[:2] == b"\x1f\x8b" or head[257:262] == b"ustar":
			import tarfile  # here: an older NVDA may not have it, and its settings page loads this file

			with tarfile.open(path, "r|*") as t:
				for info in t:
					if info.isfile():
						keep(info.name, info.size, lambda i=info: t.extractfile(i))
		else:
			base = os.path.basename(path).lower()
			if base in seen:
				raise Problem("several", f"{base} twice")
			seen.add(base)
			out.append(path)
	return out


def _fields(data, at, end):
	"""A protobuf message's (field number, value) pairs; bytes fields as (start, end)."""
	def varint(i):
		value = shift = 0
		while True:
			b = data[i]
			i += 1
			value |= (b & 0x7F) << shift
			if b < 0x80:
				return value, i
			shift += 7

	while at < end:
		tag, at = varint(at)
		kind = tag & 7
		if kind == 0:
			value, at = varint(at)
		elif kind == 2:
			size, at = varint(at)
			value = (at, at + size)
			at += size
		elif kind in (1, 5):
			value, at = None, at + (8 if kind == 1 else 4)
		else:
			raise ValueError("the .onnx file is damaged")
		if at > end:
			raise ValueError("the .onnx file is damaged or incomplete")
		yield tag >> 3, value


def model_facts(path):
	"""(input names, output names, metadata) of an ONNX model, without loading it."""
	inputs, outputs, weights, meta = [], [], set(), {}
	try:
		with open(path, "rb") as f, mmap.mmap(f.fileno(), 0, access=mmap.ACCESS_READ) as data:
			def text(span):
				return data[span[0]:span[1]].decode("utf-8", "replace")

			def name(span, field):
				return next((text(v) for n, v in _fields(data, *span) if n == field), "")

			for number, value in _fields(data, 0, len(data)):
				if number == 7 and isinstance(value, tuple):  # graph
					for n, v in _fields(data, *value):
						if n == 11:
							inputs.append(name(v, 1))
						elif n == 12:
							outputs.append(name(v, 1))
						elif n == 5:
							weights.add(name(v, 8))
				elif number == 14 and isinstance(value, tuple):  # metadata_props
					pair = dict(_fields(data, *value))
					if 1 in pair:
						meta[text(pair[1])] = text(pair[2]) if 2 in pair else ""
	except (IndexError, TypeError, ValueError, OSError) as e:
		raise ValueError(f"{os.path.basename(path)} is not a usable ONNX model: {e}") from e
	if not inputs:
		raise ValueError(f"{os.path.basename(path)} is not an ONNX model")
	return [i for i in inputs if i not in weights], outputs, meta


def _maps():
	with open(_MAPS, encoding="utf-8") as f:
		return json.load(f)


# Languages

_EXTENSION = re.compile(r"(?i)(\.tar)?\.(bz2|gz|tgz|zip|tar|onnx|json|npz|safetensors)$")
_PREFIX = re.compile(
	r"^(vits|piper|coqui|mimic3|mms|sherpa-onnx|kitten[-_]tts([-_]2)?([-_](nano|mini|pico))?|tiny[-_]voca|voices)[-_]")
_LANG = re.compile(r"^([a-z]{2,3})(?:_([A-Z]{2}))?[-_](.+)$")
_QUALITY = re.compile(r"[-_](x_low|low|medium|high|int8|int4|fp16|onnx)$")


def _stripped(pattern, s):
	while True:
		t = pattern.sub("", s)
		if t == s:
			return s
		s = t


def hint(name, languages):
	"""What a file name says: "tiny-voca-pt-br.onnx" -> ("pt", "BR", ""). languages: code -> English name."""
	s = _stripped(_PREFIX, _stripped(_EXTENSION, os.path.basename(name)))
	family = region = None
	m = _LANG.match(s)
	if m and two_letter(m.group(1)) in languages:
		family, region, s = two_letter(m.group(1)), m.group(2), m.group(3)
		if region is None and re.fullmatch(r"(?i)br|pt|us|gb", s):
			region, s = s.upper(), ""
	elif re.fullmatch("[a-z]{2,3}", s) and two_letter(s) in languages:
		family, s = two_letter(s), ""
	else:
		by_name = {v.lower(): k for k, v in languages.items()}
		family = next((by_name[w] for w in re.split("[^a-z]+", s.lower()) if len(w) > 3 and w in by_name), None)
	slug = re.sub("[^a-z0-9]+", "_", _stripped(_QUALITY, s).lower()).strip("_")
	return family, region, "" if slug in ("model", "int4", "int8") else slug


# ISO 639-3 -> 639-1 for the languages eSpeak reads (MMS voices and sherpa-onnx say "hin").
_ISO3 = dict(p.split(":") for p in (
	"afr:af amh:am ara:ar asm:as aze:az bak:ba bel:be ben:bn bos:bs bul:bg cat:ca ces:cs chv:cv cym:cy dan:da deu:de"
	" ell:el eng:en epo:eo est:et eus:eu fao:fo fas:fa fin:fi fra:fr gle:ga gla:gd guj:gu heb:he hin:hi hrv:hr hun:hu"
	" hye:hy ind:id isl:is ita:it jpn:ja kan:kn kat:ka kaz:kk kir:ky kor:ko kur:ku lav:lv lit:lt ltz:lb mal:ml mar:mr"
	" mkd:mk mlt:mt mya:my nep:ne nld:nl nob:no nor:no ori:or pan:pa pol:pl por:pt ron:ro rus:ru sin:si slk:sk slv:sl"
	" snd:sd spa:es sqi:sq srp:sr swa:sw swe:sv tam:ta tat:tt tel:te tha:th tur:tr uig:ug ukr:uk urd:ur uzb:uz vie:vi"
	" zho:zh").split())


def two_letter(code):
	return {"nb": "no", "cmn": "zh"}.get(code) or _ISO3.get(code, code)


def _language(names, declared, chosen, languages):
	"""(family, region, slug) from what the files declare, their names, else the user's choice."""
	family = region = None
	slug = ""
	for text in declared:
		if not isinstance(text, str) or not text.strip():
			continue
		m = re.fullmatch(r"([a-z]{2,3})(?:[-_]([A-Za-z]{2}))?", text.strip())
		if m and two_letter(m.group(1)) in languages:
			family, region = two_letter(m.group(1)), (m.group(2) or "").upper() or None
			if region:
				break
		elif family is None:
			family = next((k for k, v in languages.items() if v.lower() == text.strip().lower()), None)
	for name in names:
		f, r, s = hint(name, languages)
		if family is None:
			family, region = f, r
		slug = slug or s
	if family is None:
		if not chosen:
			raise LanguageNeeded("Which language does this voice speak?")
		family = chosen
	return family, region, slug


def _espeak_voice(family, region, brazilian):
	if family == "en":
		return "en-gb" if region == "GB" else "en-us"
	if family in ("no", "zh"):
		return {"no": "nb", "zh": "cmn"}[family]
	if family == "pt":
		return "pt-br" if region == "BR" or region is None and brazilian else "pt"
	return family


def _finish(config, family, region, slug, name, languages):
	if config.get("espeak", {}).get("voice") == "pt-br":
		region = "BR"
	code = f"{family}_{region}" if region else family
	config["language"] = {"code": code, "family": family, "region": region or "",
		"name_english": languages.get(family, family)}
	config.setdefault("dataset", slug or name)
	config["audio"]["quality"] = "imported"
	config.setdefault("inference", dict(_INFERENCE))
	return f"{code}-{slug or name}-imported"


def _speakers(config, names):
	config["num_speakers"] = max(1, len(names))
	config["default_speaker_id"] = 0
	config["speaker_id_map"] = {n: i for i, n in enumerate(names) if not n.isdigit()}


# tiny-voca

def is_ja_yomi_symbols(symbols):
	return {"N", "cl", "ky", "ch", "ts"} <= set(symbols)


def tiny_voca_symbols(data):
	"""A tiny-voca voice's symbol -> id, from any of the ways its makers write them; else None."""
	ids = None
	if isinstance(data, dict):
		if isinstance(data.get("vocab"), dict):
			ids = data["vocab"]
		else:
			data = data.get("symbols")
	if isinstance(data, list):
		if all(isinstance(s, str) for s in data):
			ids = {s: i for i, s in enumerate(data)}
		elif all(isinstance(s, dict) and "symbol" in s and "id" in s for s in data):
			ids = {s["symbol"]: s["id"] for s in data}
	if not ids or not all(isinstance(v, int) for v in ids.values()):
		return None
	s = set(ids)
	if not {"<pad>", "<bos>", "<eos>", "<sp>"} <= s:
		return None
	return ids if ("." in s or ("_" in s and is_ja_yomi_symbols(s))) else None


def respell(voice, symbols, maps):
	"""(replace, fallback): eSpeak's sounds in the symbols a tiny-voca voice has."""
	keys = sorted((s for s in symbols if not s.startswith("<")), key=len, reverse=True)

	def known(text):
		while text:
			k = next((k for k in keys if text.startswith(k)), None)
			if k is None:
				return False
			text = text[len(k):]
		return True

	replace = {a: b for a, b in (maps["by_voice"].get(voice) or {}).items() if known(b)}
	fallback = {}
	for a, nearest in maps["nearest"].items():
		if a in symbols or a in replace:
			continue
		b = next((b for b in nearest if known(b)), None)
		if b is None:
			continue
		# Part of a longer symbol ("ɑ" of "ɑː"): only where that did not match
		if any(a in k for k in keys):
			if len(a) == 1 and b in symbols:
				fallback[a] = b
		else:
			replace[a] = b
	for a in [a for a in replace if len(a) == 1 and any(a in k and k != a for k in keys) and a not in symbols]:
		b = replace.pop(a)
		if b in symbols:
			fallback[a] = b
	return replace, fallback


def _tiny_voca(model, names, jsons, inputs, chosen, languages):
	extra = set(inputs) - _TINY_VOCA - {"pitch_offset"}
	if extra:
		raise Problem("unsupported", f"inputs {sorted(extra)}")
	symbols = next((s for s in map(tiny_voca_symbols, jsons) if s), None)
	if symbols is None:
		raise Problem("no_config", file=os.path.basename(model))

	def said(*fields):
		for d in jsons:
			if isinstance(d, dict):
				for part in (d, d.get("config"), d.get("model")):
					for f in fields:
						if isinstance(part, dict) and part.get(f):
							yield part[f]

	family, region, slug = _language(names, [v for f in ("locale", "language", "espeak_voice") for v in said(f)],
		chosen, languages)
	voice = _espeak_voice(family, region, "tʃ" in symbols)
	maps = _maps()
	ids = {s: [i] for s, i in symbols.items()}
	ja_yomi = family == "ja" and is_ja_yomi_symbols(symbols)
	if ja_yomi:
		close_id = ids["_"] if "_" in ids else ids["<sp>"]
		ids.update({".": close_id, ",": close_id, "ɴ": ids["N"]})
		tv = {"reader": "ja_yomi", "replace": {}, "fallback": {}, "stress": False, "files": maps["ja_yomi_files"]}
	elif family == "ja":
		# Japanese symbols are what the dictionary's kana become (japanese.c): nothing to respell
		tv = {"replace": {}, "fallback": {}, "stress": True, "files": maps["japanese_files"]}
	else:
		replace, fallback = respell(voice, symbols, maps)
		if "," not in ids and ("_" in ids or "<sp>" in ids):
			ids[","] = ids.get("_") or ids["<sp>"]
		tv = {"replace": replace, "fallback": fallback, "stress": True}
	pitch_offset = next(said("pitch_offset"), None)
	if isinstance(pitch_offset, (int, float)) and not isinstance(pitch_offset, bool):
		tv["pitch_offset"] = float(pitch_offset)
	ids.update({"_": ids["<pad>"], "^": ids["<bos>"], "$": ids["<eos>"]})
	config = {"phoneme_type": "tiny_voca", "espeak": {"voice": voice}, "phoneme_id_map": ids,
		"audio": {"sample_rate": next(said("sample_rate"), 24000)}, "hop_length": next(said("hop"), 256),
		"tiny_voca": tv}
	_speakers(config, [str(n) for n in next((v for v in said("voices", "speakers") if isinstance(v, list)), [])])
	key = _finish(config, family, region, slug, "tiny_voca", languages)
	return Found(model, config, {}, key)


# KittenTTS 2

def read_styles(path):
	"""[(voice name, its raw float32 table)] of a Kitten voices .npz, and the rows of each."""
	out, rows = [], None
	try:
		with zipfile.ZipFile(path) as z:
			for info in z.infolist():
				if not info.filename.endswith(".npy") or info.file_size > 8 * 1024 * 1024 or len(out) >= 64:
					continue
				data = z.read(info)
				wide = 2 if data[6] == 1 else 4
				start = 8 + wide + int.from_bytes(data[8:8 + wide], "little")
				head = ast.literal_eval(data[8 + wide:start].decode("latin-1").strip())
				shape = head["shape"]
				if data[:6] != b"\x93NUMPY" or head["descr"] != "<f4" or head["fortran_order"] \
						or len(shape) != 2 or shape[1] != 256 or rows not in (None, shape[0]) \
						or len(data) - start != shape[0] * 1024:
					raise ValueError("its tables are not Kitten 2's")
				rows = shape[0]
				out.append((info.filename[:-4], data[start:]))
	except (zipfile.BadZipFile, ValueError, KeyError, IndexError, SyntaxError) as e:
		raise Problem("unsupported", f"{os.path.basename(path)}: {e}") from e
	if not out:
		raise Problem("unsupported", f"no voices in {os.path.basename(path)}")
	return out, rows


def _misaki_ids(jsons, maps, end):
	"""The ids Kitten and Paradee share, from the vocab picked with the model (vocab.json, a config, a tokenizer.json)."""
	vocab = maps["kitten_vocab"]
	for d in jsons:
		if isinstance(d, dict):
			tokenizer = d.get("model")
			for v in (d, d.get("vocab"), tokenizer.get("vocab") if isinstance(tokenizer, dict) else None):
				if isinstance(v, dict) and isinstance(v.get("ˈ"), int):
					vocab = v
	ids = {k: [v] for k, v in vocab.items() if isinstance(v, int)}
	ids.update({"_": [0], "^": [0], "$": [end]})
	return ids


def _kitten(model, names, jsons, packs, outputs, chosen, languages, folder):
	if "durations" not in outputs:
		raise Problem("other_kind", kind="Kitten TTS 0.x")
	if len(packs) != 1:
		raise Problem("several" if packs else "kitten_voices")
	family, region, slug = _language([os.path.basename(packs[0]), *names], [], chosen, languages)
	maps = _maps()
	styles, rows = read_styles(packs[0])
	style = os.path.join(folder, "style.bin")
	md5, size = hashlib.md5(), 0
	with open(style, "wb") as f:
		for _name, table in styles:
			f.write(table)
			md5.update(table)
			size += len(table)
	ids = _misaki_ids(jsons, maps, 10)
	folds = maps["kitten_replace"]
	config = {"phoneme_type": "kitten", "espeak": {"voice": _espeak_voice(family, region, True)},
		"phoneme_id_map": ids, "audio": {"sample_rate": 24000}, "hop_length": 600,
		"kitten": {"rows": rows, "dim": 256, "replace": folds.get(family, folds[""]),
			"files": {"style.bin": {"path": "", "size_bytes": size, "md5_digest": md5.hexdigest()}}}}
	_speakers(config, [n for n, _t in styles])
	key = _finish(config, family, region, "" if slug in ("nano", "mini", "pico") else slug, "kitten", languages)
	return Found(model, config, {"style.bin": style}, key)


# Paradee

def _paradee(model, names, jsons, several, chosen, languages):
	maps = _maps()
	dicts = [d for d in jsons if isinstance(d, dict)]
	teacher = next((d["teacher_voice"] for d in dicts if isinstance(d.get("teacher_voice"), str)), None)
	voices = next((d["voices"] for d in dicts if isinstance(d.get("voices"), list)), [teacher] if teacher else [])
	voices = [str(v) for v in voices]
	said = next((d["languages"] for d in dicts if isinstance(d.get("languages"), dict)), {})
	# What the config says, else the first letter of a Kokoro name ("pf_dora" speaks Brazilian Portuguese)
	spoken = [str(said.get(v) or (maps["kokoro_languages"].get(v[0], "") if re.match("[a-z][fm]_.", v) else ""))
		for v in voices]
	families = {code.split("-")[0] for code in spoken}
	shared = spoken[0] if len(set(spoken)) == 1 else families.pop() if len(families) == 1 else ""
	family, region, slug = _language(names, [shared], chosen, languages)
	ids = _misaki_ids(jsons, maps, 0)
	for symbol, i in maps["paradee_symbols"].get(family, {}).items():
		ids.setdefault(symbol, [i])
	config = {"phoneme_type": "paradee", "espeak": {"voice": _espeak_voice(family, region, True)},
		"phoneme_id_map": ids, "audio": {"sample_rate": 24000}, "hop_length": 600, "paradee": {}}
	# One voice unless the model is told which: its config may list every voice its maker published (Paradee-8M-PtBr)
	_speakers(config, voices if several else [])
	if several:  # a model of several languages starts with a voice of the chosen one
		config["default_speaker_id"] = next((i for i, code in enumerate(spoken) if code.split("-")[0] == family), 0)
	return Found(model, config, {}, _finish(config, family, region, slug, "paradee", languages))


# Pocket TTS: a voice from "pocket-tts export-voice"

def pocket_state(data, pocket):
	"""voice.bin from an exported voice: the model's memory after hearing the speaker, float16.

	One ".../layers.N.self_attn/cache" table per layer [2, 1, positions, heads, size], of
	which "offset" positions are filled, as the app's VoiceImport.pocketState."""
	refused = Problem("pocket_other", model=pocket["model"])
	try:
		length, = struct.unpack_from("<Q", data)
		head = json.loads(data[8:8 + length])
		start = 8 + length
		layers = {}
		for name in head:
			m = re.search(r"layers\.(\d{1,3})\.self_attn/cache$", name)
			if m:
				layers[int(m[1])] = name
		if len(layers) != pocket["layers"]:
			raise refused
		out, filled = [], None
		per_position = pocket["heads"] * pocket["head_dim"]
		for _n, name in sorted(layers.items()):
			info = head[name]
			positions = info["shape"][2]
			kind, width = {"F32": ("f", 4), "F16": ("e", 2)}[info["dtype"]]
			used, = struct.unpack_from("<q", data, start + head[name[:-5] + "offset"]["data_offsets"][0])
			if info["shape"] != [2, 1, positions, pocket["heads"], pocket["head_dim"]] \
					or not 1 <= used <= positions or filled not in (None, used):
				raise refused
			filled = used
			count = used * per_position
			for kv in range(2):
				at = start + info["data_offsets"][0] + kv * positions * per_position * width
				values = struct.unpack_from(f"<{count}{kind}", data, at)
				if not all(-65504 <= v <= 65504 for v in values):
					raise refused
				out.append(struct.pack(f"<{count}e", *values))
		return b"".join(out)
	except (struct.error, ValueError, KeyError, IndexError, TypeError, OverflowError) as e:
		if e is refused:
			raise
		raise refused from e


def _pocket(path, folder):
	pocket = _maps()["pocket"]
	size = os.path.getsize(path)
	with open(path, "rb") as f:
		state = pocket_state(f.read() if size <= MAX_STATE else b"", pocket)
	voice = os.path.join(folder, "voice.bin")
	with open(voice, "wb") as f:
		f.write(state)
	# All of the file's name is the voice's ("german_teacher" speaks English too)
	slug = re.sub("[^a-z0-9]+", "_", os.path.basename(path)[:-len(_STATE)].lower()).strip("_") or "voice"
	config = {"phoneme_type": "pocket", "audio": {"sample_rate": pocket["sample_rate"]},
		"pocket": {"voice": slug, "model": pocket["model"], "files": {**pocket["files"],
			"voice.bin": {"path": "", "size_bytes": len(state), "md5_digest": hashlib.md5(state).hexdigest()}}}}
	_speakers(config, [])
	key = _finish(config, "en", "US", slug, "voice", {"en": "English"})
	return Found(None, config, {"voice.bin": voice}, key, download=pocket["onnx"])


# sherpa-onnx: tokens.txt and the model's metadata

def _tokens(model, names, path, meta, chosen, languages):
	if meta.get("model_type", "vits") != "vits":
		raise Problem("other_kind", kind=meta["model_type"])
	if not meta.get("sample_rate", "").isdigit():
		raise Problem("unsupported", "no sample_rate")
	ids = {}
	with open(path, encoding="utf-8") as f:
		for line in f.read().split("\n"):
			symbol, space, number = line.replace("\r", "").rpartition(" ")
			if space and number.strip().isdigit():
				ids[symbol or " "] = [int(number)]
	declared = [meta.get("language", "")]
	config = {"audio": {"sample_rate": int(meta["sample_rate"])}}
	if meta.get("comment") == "piper" or meta.get("has_espeak") == "1":
		voice = meta.get("voice", "")
		if not voice or not {"_", "^", "$"} <= set(ids):
			raise Problem("unsupported", "tokens.txt is not a Piper voice's")
		config.update(phoneme_type="espeak", espeak={"voice": voice})
		declared.append(voice.split("-")[0])
	elif meta.get("frontend") == "characters" and meta.get("add_blank") == "1":
		blank = [int(meta.get("blank_id") or 0)]
		ids = {k: v for k, v in ids.items() if not re.fullmatch("<.+>", k)}
		ids.update({"_": blank, "^": blank, "$": blank})
		config["phoneme_type"] = "text"
	else:
		raise Problem("unsupported", f"frontend {meta.get('frontend')}")
	config["phoneme_id_map"] = ids
	config["num_speakers"] = max(1, int(meta.get("n_speakers") or 1))
	family, region, slug = _language(names, declared, chosen, languages)
	key = _finish(config, family, region, slug, "mms" if meta.get("comment") == "mms" else "voice", languages)
	return Found(model, config, {}, key)


def voices(paths, folder):
	"""The picked files as [(what was picked, its files, a folder for new ones)], one per voice.

	An archive that holds a whole voice stands alone; among the other files every
	model with its own config ("x.onnx" and "x.onnx.json") is a voice, as in the
	Android app (VoiceImport.separate)."""
	out, loose, picked = [], [], []

	def subfolder():
		path = os.path.join(folder, str(len(os.listdir(folder))))
		os.mkdir(path)
		return path

	def separate(files, source):
		states = [p for p in files if p.lower().endswith(_STATE)]
		for p in states:  # each is a Pocket voice
			out.append(([p], [p], subfolder()))
		files = [p for p in files if p not in states]
		if states and not files:
			return
		by_name = {os.path.basename(p).lower(): p for p in files}
		pairs = [(m, by_name.get(os.path.basename(m).lower() + ".json")) for m in files if m.lower().endswith(".onnx")]
		pairs = [(m, c) for m, c in pairs if c and _is_config(_read_json(c))]
		if len(pairs) < 2:
			out.append((source, files, subfolder()))
			return
		used = {p for pair in pairs for p in pair}
		for m, c in pairs:
			own = [p for n, info in companions(_read_json(c)).items() if (p := picked_companion(by_name, n, info))]
			used.update(own)
			out.append(([m], [m, c] + own, subfolder()))
		rest = [p for p in files if p not in used]
		if any(p.lower().endswith(".onnx") or _is_config(_read_json(p)) for p in rest):
			out.append((rest, rest, subfolder()))

	for path in paths:
		got = unpack([path], subfolder())
		if got != [path] and (any(p.lower().endswith(".onnx") for p in got) and len(got) > 1
				or any(p.lower().endswith(_STATE) for p in got)):
			separate(got, [path])
		elif not got and len(paths) > 1:
			out.append(([path], [], subfolder()))  # nothing of a voice in it: find says so
		else:
			loose += got
			picked.append(path)
	names = [os.path.basename(p).lower() for p in loose]
	for name in names:
		if names.count(name) > 1:
			raise Problem("several", f"{name} twice")
	if loose or not out:
		separate(loose, picked)
	return out


def _read_json(path):
	if not path.lower().endswith(".json") or os.path.getsize(path) > MAX_JSON:
		return None
	try:
		with open(path, encoding="utf-8") as f:
			return json.load(f)
	except (ValueError, OSError):
		return None


def companions(config):
	"""A config's files beside the model (Pocket's, Kitten's style, the Japanese dictionary): {name: info}."""
	files = (config.get("pocket") or config.get("kitten") or config.get("tiny_voca") or {}).get("files")
	return files if isinstance(files, dict) else {}


def picked_companion(by_name, name, info):
	"""A companion among the picked files (lower-case name -> path), under its own name or its published one."""
	published = os.path.basename((info or {}).get("path") or "")
	return by_name.get(name.lower()) or by_name.get(published.lower() or name.lower())


def _is_config(data):
	return isinstance(data, dict) and any(
		isinstance(data.get(f), dict) for f in ("phoneme_id_map", "pocket", "kitten"))


def find(paths, picked, folder, languages, chosen=None):
	"""The voice in these files (unpacked): Found, its config written where it has none."""
	states = [p for p in paths if p.lower().endswith(_STATE)]
	if states:
		return _pocket(states[0], folder)
	by_name = {os.path.basename(p).lower(): p for p in paths}
	models = [p for p in paths if p.lower().endswith(".onnx")
		and os.path.basename(p).lower() not in ("decoder.onnx", "reading.onnx", "accent.onnx")]
	jsons = {}
	for p in paths:
		if p.lower().endswith(".json") and os.path.getsize(p) <= MAX_JSON:
			try:
				with open(p, encoding="utf-8") as f:
					jsons[p] = json.load(f)
			except (ValueError, OSError):
				pass
	if not models:
		raise Problem("only_config" if any(_is_config(d) or tiny_voca_symbols(d) for d in jsons.values()) else "no_model")
	own = [m for m in models if _is_config(jsons.get(by_name.get(os.path.basename(m).lower() + ".json")))]
	if len(own) > 1:
		raise Problem("several")
	model_candidates = [m for m in models if os.path.basename(m).lower() != "vocoder.onnx"] or models
	model = own[0] if own else max(model_candidates, key=os.path.getsize)
	configs = [by_name[os.path.basename(model).lower() + ".json"]] if own else [p for p, d in jsons.items() if _is_config(d)]
	if len(configs) > 1:
		raise Problem("several")
	if configs:
		key = None
		if not own:  # one model of many voices ("pocket-flow.onnx"): the config's name is the voice's
			family, region, slug = hint(configs[0], languages)
			if family and slug:
				key = f"{family}_{region}-{slug}-imported" if region else f"{family}-{slug}-imported"
		return Found(model, jsons[configs[0]], by_name, key)
	inputs, outputs, meta = model_facts(model)
	names = [os.path.basename(model), os.path.basename(picked[0])] if len(picked) == 1 else [os.path.basename(model)]
	kitten = {"input_ids", "style", "speed"} == set(inputs)
	paradee = {"input_ids", "speed"} == set(inputs) - {"voice"}
	if len(models) > 1 and (kitten or paradee or _TINY_VOCA <= set(inputs)):
		if _TINY_VOCA <= set(inputs) and "vocoder.onnx" in by_name:
			raise Problem("unsupported", "separate vocoder.onnx is not supported yet")
		raise Problem("several")
	if kitten:
		return _kitten(model, names, list(jsons.values()), [p for p in paths if p.lower().endswith(".npz")], outputs, chosen, languages, folder)
	if paradee:
		return _paradee(model, names, list(jsons.values()), "voice" in inputs, chosen, languages)
	if _TINY_VOCA <= set(inputs):
		return _tiny_voca(model, names, jsons.values(), inputs, chosen, languages)
	if not ({"input", "input_lengths", "scales"} <= set(inputs) or {"x", "x_length", "noise_scale"} <= set(inputs)):
		raise Problem("unsupported", f"inputs {inputs}")
	if "tokens.txt" not in by_name:
		raise Problem("no_config", file=os.path.basename(model))
	return _tokens(model, names, by_name["tokens.txt"], meta, chosen, languages)
