# eSpeak NG Advanced for NVDA
# Copyright (C) 2026 animeshahilya
# This file is covered by the GNU General Public License version 2 or later.
# See the file COPYING.txt for more details.

"""eSpeak NG Advanced: the eSpeak NG fork's engine and voice data in NVDA.

The driver is NVDA's own eSpeak NG driver, run on this add-on's engine. NVDA's
``synthDrivers._espeak`` and ``synthDrivers.espeak`` modules are executed again
as private copies, and the copies are pointed at the add-on's DLL and data. So
speech, settings, indexing, language switching and SSML behave exactly as with
NVDA's built-in eSpeak NG, and the driver follows NVDA's own changes from one
release to the next; only the engine and its pronunciation data differ.
NVDA's built-in eSpeak NG keeps working and is not touched.
"""

import contextlib
import ctypes
import functools
import importlib.util
import json
import os
import threading
import time
import types
import unicodedata

from collections import OrderedDict, deque

import addonHandler
from autoSettingsUtils.driverSetting import BooleanDriverSetting, DriverSetting, NumericDriverSetting
from logHandler import log
from speech.commands import (
	BreakCommand,
	CharacterModeCommand,
	EndUtteranceCommand,
	IndexCommand,
	LangChangeCommand,
	PitchCommand,
	RateCommand,
	SynthParamCommand,
	VolumeCommand,
)
from synthDriverHandler import StringParameterInfo
from synthDrivers import _espeak as _nvdaEngine
from synthDrivers import espeak as _nvdaDriver

from . import naturalText

addonHandler.initTranslation()

_PACKAGE_DIR = os.path.dirname(os.path.abspath(__file__))
# The add-on's root: like NVDA's program folder, it has synthDrivers/espeak-ng-data.
_ADDON_DIR = os.path.dirname(os.path.dirname(_PACKAGE_DIR))
_ARCH = "x64" if ctypes.sizeof(ctypes.c_void_p) == 8 else "x86"
_DLL_PATH = os.path.join(_PACKAGE_DIR, _ARCH, "espeak-ng.dll")


def _privateCopy(module: types.ModuleType) -> types.ModuleType:
	"""Execute a module's code again as a new module with its own globals."""
	spec = importlib.util.spec_from_loader(module.__name__, module.__spec__.loader, origin=module.__spec__.origin)
	copy = importlib.util.module_from_spec(spec)
	spec.loader.exec_module(copy)
	return copy


class _AddonDll:
	"""Stands in for ctypes.cdll in the engine copy: always loads this add-on's DLL."""

	@staticmethod
	def LoadLibrary(_path):
		return ctypes.cdll.LoadLibrary(_DLL_PATH)


_engine = _privateCopy(_nvdaEngine)
# NVDA's engine module finds the DLL, data and variants under globalVars.appDir;
# the copy finds them in the add-on instead.
_engine.globalVars = types.SimpleNamespace(appDir=_ADDON_DIR)
_engine.cdll = _AddonDll

_driver = _privateCopy(_nvdaDriver)
_driver._espeak = _engine


_ESPEAK_OPTIONS = 8  # espeakOPTIONS, a fork parameter (speak_lib.h)
_SMOOTH_HARMONICS = 1  # its bit 0: smoother harmonics (wavegen.c)
_BETTER_PRONUNCIATION = 2  # its bit 1: load "<language>-better" dictionaries
_ESPEAK_PAUSE_SCALE = 11  # espeakPAUSESCALE (speak_lib.h): 50..100+ percent

# Natural voices need ONNX Runtime's 64-bit DLL: 64-bit NVDA (2026.1 and later) only.
NATURAL = _ARCH == "x64"
_ESPEAK_DEFAULT_WPM = 175
SWITCHING_SENSITIVITIES = ("words", "phrases", "sentences")
AUDIO_OPTIMIZER_PROFILES = OrderedDict([
	("off", 0),
	("gentle", 1),
	("balanced", 2),
	("full", 3),
])
_AUDIO_OPTIMIZER_LABELS = {
	"off": lambda: _("Off"),
	"gentle": lambda: _("Gentle"),
	"balanced": lambda: _("Balanced"),
	"full": lambda: _("Full"),
}


_RETRY_SECONDS = 60
# How long speech waits for a voice that is still loading, from when the voice was
# asked for; then eSpeak NG reads. As on Android: longer with eSpeak turned off.
_LOAD_WAIT = 1.2
_LOAD_WAIT_NATURAL_ONLY = 5.0
# _ssml swaps the engine copy's speak() to capture SSML; the panel's Listen
# (wx thread) and speak planning (NVDA speech thread) must not interleave
# inside one swap, or _engine.speak stays bound to a dead capture list.
_SSML_LOCK = threading.Lock()
# Settings saves come from the panel thread and from download-finished
# callbacks; serialize them and write atomically (see _saveNaturalSettings).
# Mutations take it too (reentrant), so a dump never iterates a dict another
# thread is changing.
_SETTINGS_LOCK = threading.RLock()
# The speech generation (cancel counter): bumped by cancel() from any thread
# (Ctrl on the speech thread, settings setters on the wx thread). Without a
# lock two concurrent cancels can lose an increment.
_GEN_LOCK = threading.Lock()
# Held for a whole _speakPlan (the engine's speech thread), by what may not
# happen under one: taking the driver off the engine, and new script languages.
_SPEAK_LOCK = threading.Lock()
# Speaking styles: multipliers of a voice's noise_scale and noise_w (Android's piper_style).
STYLES = {"steady": (0.5, 0.5), "natural": (1.0, 1.0), "lively": (1.3, 1.25)}
# A voice's own speed, percent of the shared one (Android's piper_speed_values).
VOICE_SPEEDS = (60, 75, 90, 100, 110, 125, 150)
_JOINERS = "\u200c\u200d"


def _isLoneCharacter(text):
	"""One character, as when reading by character; an Indic syllable (a
	consonant with its vowel sign, or a conjunct) counts as one. eSpeak NG reads these."""
	letters, joined = 0, False
	for ch in text.strip():
		if "\U0001f3fb" <= ch <= "\U0001f3ff":
			# An emoji skin-tone modifier belongs to the letter before it.
			continue
		if ch in _JOINERS or unicodedata.category(ch).startswith("M"):
			# A virama (halant) or joiner binds the next letter into this one.
			joined = ch in _JOINERS or "VIRAMA" in unicodedata.name(ch, "")
			continue
		if not joined:
			letters += 1
			if letters > 1:
				return False
		joined = False
	# letters == 0: a lone combining mark (a matra read on its own), which
	# eSpeak names and a natural voice garbles.
	return letters <= 1


def _words(sequence):
	return [x for x in sequence if isinstance(x, str) and x.strip()]


def _continues(entries, i):
	"""Whether more words follow a natural text at once."""
	return i + 1 < len(entries) and entries[i + 1][0] == "text" and bool(entries[i + 1][1].strip())


@contextlib.contextmanager
def _noDevice():
	try:
		yield
	except OSError:
		log.debugWarning("eSpeak NG Advanced: no sound device", exc_info=True)


def _outputDevice():
	"""The sound device chosen in NVDA's settings: an endpoint id, or a word for the default one."""
	import config

	for section in ("audio", "speech"):  # in "speech" before NVDA 2025.1
		try:
			return config.conf[section]["outputDevice"]
		except KeyError:
			pass
	return ""


class _Player:
	"""NVDA's player for the engine copy, able to hold back "done speaking" and filter eSpeak audio.

	When a sequence mixes eSpeak and natural voices, eSpeak's callback ends
	each of its parts with player.idle() and an index of None, which NVDA takes
	as the end of speech; while held, those wait for the last part.

	NVDA's player raises when Windows has no sound device, or loses it (headphones
	unplugged, a remote session ending). Then speech goes on unheard: an error would be
	taken for a fault of the natural voice. NVDA's player also loses the indexes of what it
	could not play, and NVDA waits for each of them, silent even once there is a device
	again: they are reported at the end of the speech.

	When the device changes, NVDA's player opens the new one but keeps its stream on the old
	one. Headphones that come back meanwhile then refuse every new stream, so NVDA and other
	programs stay silent (NVDA issue 21374). So this one stops NVDA's player before it gets to
	that, lets it go with its stream, and makes a new one for the next audio. The silence with
	which NVDA keeps the device awake is such a player too, and starts anew as well.
	"""

	def __init__(self, player, dll=None):
		self.real = player  # None while there is no device
		self.samplesPerSec = getattr(player, "samplesPerSec", None)
		self._dll = None  # the engine, once it watches the device
		self._seen = 0  # the device change that self.real belongs to
		self._using = threading.RLock()  # held while self.real plays, and to replace it
		self._retry = 0.0  # when to ask again for a device that would not open
		self._closed = False
		self.nv = None  # the engine with the enhancer, once there is one
		self.hold = False
		self.bypass_optimizer = False
		self._profile = 0
		self._ao = None  # the open enhancer, and (rate, profile) it was opened for
		self._ao_opened = None
		self._pending_ao = None
		self._due = []  # onDone functions of what has not been heard yet
		if dll is not None and "Winmm" not in type(player).__name__:  # NVDA 2024.1 to 2024.4 with WASAPI off
			self._watchDevice(dll)

	def _watchDevice(self, dll):
		try:
			error = dll.nv_watch_output(ctypes.c_wchar_p(_outputDevice()))
		except Exception as e:
			error = e
		if error:
			log.debugWarning(f"eSpeak NG Advanced: the sound device is not watched: {error}")
			return
		self._make = functools.partial(
			type(self.real), channels=1, samplesPerSec=self.samplesPerSec, bitsPerSample=16)
		self._dll, self._seen = dll, dll.nv_output_changes()
		threading.Thread(target=self._leaveOldDevice, name="eSpeak NG Advanced sound device", daemon=True).start()

	def _leaveOldDevice(self):
		"""At a device change, at once: a feed() waiting for room would soon open the new device itself."""
		seen = self._seen
		ctypes.windll.ole32.CoInitializeEx(None, 0)  # a thread that opens streams
		while True:
			seen = self._dll.nv_wait_output_change(seen)
			if self._closed:
				return
			try:
				self._call("stop")
				with self._using:
					if seen != self._seen:
						self._letGo()
				self._renewSilence()
			except Exception:
				log.error("eSpeak NG Advanced: leaving the old sound device failed", exc_info=True)

	def _letGo(self):
		"""Under _using: NVDA's player goes, and its stream with it."""
		self._call("stop")
		self.real = None
		for done in list(self._due):  # their audio went with it
			done()

	@staticmethod
	def _renewSilence():
		import NVDAHelper
		import nvwave

		lib = getattr(nvwave, "wasapi", None) or NVDAHelper.localLib
		device = getattr(nvwave.WavePlayer, "_silenceDevice", None)
		if device is None:
			return
		try:
			lib.wasSilence_terminate()
			lib.wasSilence_init(device)
		except Exception:  # no device: the next player made starts it
			nvwave.WavePlayer._silenceDevice = None
			log.debugWarning("eSpeak NG Advanced: no device to keep awake", exc_info=True)

	def _followDevice(self):
		"""Under _using: a new player when the device changed, or when there was none."""
		if self._dll is None:
			return
		changes = self._dll.nv_output_changes()
		if changes != self._seen:
			self._letGo()
			self._seen, self._retry = changes, 0.0
		if self.real is None and time.monotonic() >= self._retry:
			self._retry = time.monotonic() + 0.25
			with _noDevice():
				self.real = self._make(outputDevice=_outputDevice())

	def _ensure_ao(self, wpm, single_char):
		rate = self.samplesPerSec
		if self._ao is None or self._ao_opened != (rate, self._profile):
			self._close_ao()
			self._ao = self.nv.nv_audio_opt_open(rate, self._profile, wpm, int(single_char))
			self._ao_opened = (rate, self._profile)
		else:
			self.nv.nv_audio_opt_reset(self._ao, wpm, int(single_char))

	def _close_ao(self):
		if self._ao is not None:
			self.nv.nv_audio_opt_close(self._ao)
			self._ao = None

	def prepare_utterance(self, profile_id, wpm, single_char):
		# Queue only: the native open/reset/close runs in apply_pending() on
		# the engine thread, where feed()/idle() also run. Opening or closing
		# the handle from NVDA's speech thread while the engine thread is
		# feeding the previous utterance through it would free it mid-use.
		self._pending_ao = (int(profile_id or 0), int(wpm), bool(single_char))

	def apply_pending(self):
		if self._pending_ao is None:
			return
		(self._profile, wpm, single_char), self._pending_ao = self._pending_ao, None
		if self._profile > 0:
			self._ensure_ao(wpm, single_char)
		else:
			self._close_ao()

	def feed(self, data, size=None, onDone=None):
		# NVDA's eSpeak callback hands its samples as a pointer with their size in
		# bytes (and None to mark an index); natural voices feed bytes.
		n = (size if size is not None else len(data) if data else 0) // 2
		if self._ao is not None and not self.bypass_optimizer and data and n:
			arr = (ctypes.c_short * n).from_buffer_copy(ctypes.string_at(data, 2 * n))
			self.nv.nv_audio_opt_process(self._ao, arr, n)
			data, size = bytes(arr), None
		self.play(data, size=size, onDone=onDone)

	def play(self, data, size=None, onDone=None):
		"""Past the enhancer, which is for eSpeak alone."""
		with self._using:
			self._followDevice()  # first: it reports what is due
			done = None
			if onDone:
				def done():
					due = self._due  # stop() puts a new list there, on NVDA's main thread
					if done in due:
						due.remove(done)
						onDone()
				self._due.append(done)
			if self.real is not None:
				with _noDevice():
					self.real.feed(data, size=size, onDone=done)

	def _call(self, method, *args):
		real = self.real
		if real is not None:
			with _noDevice():
				getattr(real, method)(*args)

	def idle(self):
		if not self.hold:
			if self._ao is not None and not self.bypass_optimizer:
				tail = (ctypes.c_short * 64)()
				n = self.nv.nv_audio_opt_finish(self._ao, tail, 64)
				if n > 0:
					self.play(bytes(memoryview(tail).cast("B")[: 2 * n]))
			with self._using:
				self._call("idle")
			for done in list(self._due):
				done()

	def stop(self):
		self._due = []
		self._call("stop")

	def pause(self, switch):
		self._call("pause", switch)

	def close(self):
		self._closed = True
		if self._dll is not None:
			self._dll.nv_output_changed()  # ends _leaveOldDevice
		self._call("close")

	def __getattr__(self, name):
		return getattr(self.real, name)


class _Plan:
	"""One speech sequence as parts: eSpeak SSML strings and natural voice lists."""

	def __init__(self, generation):
		self.generation = generation
		self.parts = []
		self.wait = _LOAD_WAIT  # how long it waits for a voice that is loading


class _PlanBuilder:
	"""Splits a speech sequence by who reads each part, keeping its commands in order.

	Adds to plan.parts, for eSpeak, the SSML NVDA's own driver would send, and for a
	natural voice [voice key, [("text", s, eSpeak's SSML for s, prosody) | ("index", n) | ("break", ms)]].
	"""

	def __init__(self, driver, plan):
		self.driver, self.parts = driver, plan.parts
		self.natural = driver._naturalModule
		self.language = None
		self.characters = False
		self.prosody = {}
		self.espeak = []  # the eSpeak part being built: NVDA speech items, in espeakLanguage
		self.espeakLanguage = None
		self.naturalLanguage = None  # of the last natural text
		# "Natural voices only": never while eSpeak is the default voice.
		self.only = driver._naturalOnly and driver.naturalOnlyAllowed()

	def add(self, item):
		if isinstance(item, LangChangeCommand):
			self.language = item.lang
		elif isinstance(item, CharacterModeCommand):
			self.characters = item.state
			if self.espeak:  # a part that starts later opens with it (_toEspeak)
				self._toEspeak(self.espeakLanguage, item)
		elif isinstance(item, (PitchCommand, RateCommand, VolumeCommand)):
			if item.multiplier == 1:
				self.prosody.pop(item.settingName, None)
			else:
				self.prosody[item.settingName] = item
			if self.espeak:
				self._toEspeak(self.espeakLanguage, item)
		elif isinstance(item, str):
			self._addText(item)
		elif isinstance(item, IndexCommand) and self._naturalSpeaking():
			self.parts[-1][1].append(("index", item.index))
		elif isinstance(item, BreakCommand) and self._naturalSpeaking():
			self.parts[-1][1].append(("break", item.time))
		else:
			self._toSameEspeak(item)

	def flushEspeak(self):
		if any(isinstance(x, (str, IndexCommand, BreakCommand))
				or type(x).__name__ in ("PhonemeCommand", "BeepCommand", "WaveFileCommand") for x in self.espeak):
			self.parts.append(self.driver._ssml(self.espeakLanguage, self.espeak))
		self.espeak.clear()

	def _naturalSpeaking(self):
		"""Whether the part being built, which the next command goes with, is a natural voice's."""
		return not self.espeak and bool(self.parts) and isinstance(self.parts[-1], list)

	def _toEspeak(self, language, item):
		if self.espeak and self.espeakLanguage != language:
			self.flushEspeak()
		if not self.espeak:
			self.espeak.extend(self.prosody.values())
			if self.characters and not isinstance(item, CharacterModeCommand):
				self.espeak.append(CharacterModeCommand(True))
		self.espeakLanguage = language
		self.espeak.append(item)

	def _toSameEspeak(self, item):
		self._toEspeak(self.espeakLanguage if self.espeak else self.language, item)

	def _toNatural(self, key, language, text):
		self.flushEspeak()
		if not (self._naturalSpeaking() and self.parts[-1][0] == key):
			self.parts.append([key, []])
		entries = self.parts[-1][1]
		mods = tuple(self.prosody[k].multiplier if k in self.prosody else 1.0 for k in ("pitch", "rate", "volume"))
		if entries and entries[-1][0] == "text" and self.naturalLanguage == language and entries[-1][3] == mods:
			text = entries.pop()[1] + text
		# eSpeak reads the SSML instead if the voice fails; made here, on NVDA's thread.
		entries.append(("text", text, self.driver._ssml(language, [*self.prosody.values(), text]), mods))
		self.naturalLanguage = language

	def _addBlank(self, item):
		if not self._naturalSpeaking():
			self._toSameEspeak(item)
			return
		key, entries = self.parts[-1]
		if entries and entries[-1][0] == "text":
			# Attach the whitespace to the previous natural entry: a standalone
			# blank entry would be skipped at playback and the two chunks would
			# run together with no gap.
			kind, text, ssml, mods = entries[-1]
			entries[-1] = (kind, text + item, ssml, mods)
		else:
			self._toNatural(key, self.naturalLanguage, item)

	def _addText(self, item):
		driver, natural = self.driver, self.natural
		if not item.strip():
			if self.characters and not self.only:
				self._toEspeak(self.language, item)  # its name
			else:
				self._addBlank(item)
			return
		# NVDA sends typed and spelled letters in character mode, which is eSpeak's to read
		# unless the user gave single letters to the natural voice. eSpeak always names a mark
		# or symbol by itself: a natural voice has no sound for it.
		if _isLoneCharacter(item):
			toEspeak = not any(ch.isalnum() for ch in item) or (driver._espeakForCharacters and not self.only)
		else:
			toEspeak = self.characters and not self.only
		if toEspeak:
			self._toEspeak(self.language, item)
			return
		base = self.language or driver._language
		baseKey = driver._voiceFor(base)
		lettersOnly = bool(baseKey and driver._readsLetters(baseKey))
		for runLanguage, text in natural.script_runs(
			natural.separate_indic_sentences(item), base, sensitivity=driver._switchingSensitivity,
			script_choices=driver._scriptLanguages, letters_only=lettersOnly,
			detect_latin=driver._detectLatin,
		):
			same = runLanguage == natural.family(base)
			key = driver._voiceFor(runLanguage) if same else self._foreignVoice(runLanguage, baseKey, lettersOnly)
			if key is None and self.only and not lettersOnly:
				key = baseKey
			language = self.language if same else runLanguage
			if key is None:
				# A run in another script with no natural voice: eSpeak in its
				# language when the text around it is natural, else as before.
				self._toEspeak(language if baseKey else self.language, text)
			elif driver._readsLetters(key) and natural.naturalText.number_words(runLanguage) is None:
				for digits, piece in natural.digit_runs(text):
					if digits:
						self._toEspeak(language, piece)
					else:
						self._toNatural(key, language, piece)
			else:
				self._toNatural(key, language, text)

	def _foreignVoice(self, language, baseKey, lettersOnly):
		"""The voice for a run in another language than the text around it; None: eSpeak."""
		driver = self.driver
		rule = driver._whenMixed.get(language, "")
		if rule == "espeak" and not self.only:
			return None
		if rule == "surrounding" and not lettersOnly:  # a letter voice cannot read another script
			return baseKey
		if rule not in ("", "espeak", "surrounding"):
			return driver._keyUsable(rule) or driver._voiceFor(language)
		return driver._voiceFor(language) if driver._switchLanguages else None


class SynthDriver(_driver.SynthDriver):
	name = "espeakAdvanced"
	# Product name; not translated.
	description = "eSpeak NG Advanced"

	supportedSettings = _driver.SynthDriver.supportedSettings + (
		# The order they are listed in: pauses, words, sound. Shortcut letters only where
		# one is free: NVDA's own controls on that page leave F, J, K, Q, W and Y.
		NumericDriverSetting(
			"pauseScale",
			# Translators: how long pauses are, in percent, in NVDA's voice settings.
			_("Pause length (%)"),
			minVal=50,
			maxVal=100,
			normalStep=5,
			largeStep=10,
			availableInSettingsRing=True,
			defaultVal=100,
		),
		BooleanDriverSetting(
			"phrasePauses",
			# Translators: insert short pauses before phrase starters in long unpunctuated English/Hindi text.
			_("Pause be&fore phrases"),
			defaultVal=False,
		),
		BooleanDriverSetting(
			"betterPronunciation",
			# Translators: a checkbox in NVDA's voice settings for eSpeak NG Advanced.
			# On, languages such as Dutch, Swedish, Polish and Russian use newer word
			# fixes from eSpeak NG contributors; off reads exactly as NVDA's eSpeak NG.
			_("Better pronunciation"),
			defaultVal=False,
		),
		BooleanDriverSetting(
			"hinglish",
			# Translators: read Romanized Hindi typed in Latin letters with Hindi pronunciation.
			_("Read Hinglish (Hindi t&yped in English letters)"),
			defaultVal=False,
		),
		# In the natural voices' part of the engine, as the dictionary is theirs.
		*([BooleanDriverSetting(
			"readKanji",
			# Translators: a checkbox in NVDA's voice settings: eSpeak reads Japanese words written
			# in kanji instead of saying "Chinese letter". Turning it on downloads a dictionary (14 MB).
			_("Read &Japanese kanji (downloads 14 MB)"),
			defaultVal=False,
		)] if NATURAL else []),
		BooleanDriverSetting(
			"smoothHarmonics",
			# Translators: a checkbox in NVDA's voice settings: a softer, less buzzy eSpeak voice.
			_("Smoother sound"),
			availableInSettingsRing=True,
			defaultVal=False,
		),
		# It runs in the natural voices' part of the engine.
		*([DriverSetting(
			"audioOptimizer",
			# Translators: audio conditioning profile for eSpeak voices.
			_("Sound enhancement"),
			availableInSettingsRing=True,
			defaultVal="off",
		)] if NATURAL else []),
	)
	# Natural voices are switched on and chosen in their own settings panel and
	# saved beside the voices, not with NVDA's voice settings: the Voice panel
	# would save its own (older) copy of a switch over the panel's change.

	_betterPronunciation = False
	_smoothHarmonics = False
	_pauseScale = 100
	_audioOptimizer = "off"
	_phrasePauses = False
	_hinglish = False
	_readKanji = False
	_naturalVoices = False
	_natural = None
	_updater = None
	_mayWrite = True
	_player = None
	_driverTerminated = False
	# The panel's choices, before its settings are read
	_switchLanguages = True
	_naturalSpeed = 100
	_espeakForCharacters = True
	_fullerSound = True
	_switchingSensitivity = "words"
	_detectLatin = False
	_scriptLanguages = {}
	_whenMixed = {}
	_naturalOnly = False
	_updateVoices = True

	def __init__(self):
		# Before super(): the base class may apply saved settings through the
		# setters below, and those call cancel(), which bumps _generation.
		self._generation = 0
		self._failed = {}  # voice key -> when it last failed
		self._configs = {}  # voice key -> whether it reads letters
		self._assigned = {}
		self._queued = deque()  # (words, first natural part) of what NVDA has yet to hand over
		super().__init__()
		self._player = _engine.player = _Player(_engine.player, _engine.espeakDLL)
		if NATURAL:
			try:
				self._startNatural()
			except Exception:
				log.error("eSpeak NG Advanced: natural voices are off; eSpeak NG alone", exc_info=True)
				self._restoreEngine()
				self._natural = None

	def _startNatural(self):
		import globalVars
		import NVDAState
		from speech.extensions import pre_speechQueued
		from . import natural, naturalPanel, naturalStore, naturalUpdate

		self._naturalModule = natural
		self._store = naturalStore.Store(os.path.join(globalVars.appArgs.configPath, "espeakAdvanced"))
		# On the sign-in and other secure screens nothing is written or downloaded.
		self._mayWrite = NVDAState.shouldWriteToDisk()
		self._natural = natural.Engine(_engine.espeakDLL, self._store, keep_phrases=self._mayWrite)
		# Before the engine copy is touched: a fault up to here leaves plain eSpeak NG.
		self._loadNaturalSettings()
		self._player.nv = self._natural.nv
		self._onIndex = _engine.onIndexReached
		_engine.onIndexReached = self._heldIndex
		self._espeakSpeak = _engine._speak
		# _engine.speak queues _speak and stop() drops queued _speak calls: a
		# plan queued as _speak is dropped by a cancel like any utterance.
		_engine._speak = self._speakPlan
		naturalPanel.register(self)
		self._updater = naturalUpdate.Updater(self._store, lambda key: self.voiceChanged(key, wait=True))
		if self._mayWrite:
			self._updater.start()
		self._fetchKanji()
		pre_speechQueued.register(self._onSpeechQueued)

	def _restoreEngine(self):
		"""Undo what _startNatural changed on the shared engine copy, or the next
		driver wraps it again and its callbacks chain onto this dead one. Under
		_SPEAK_LOCK: the engine's thread must not be inside feed() when the
		enhancer closes. Only what is still this driver's own."""
		player = self._player
		if player is None:
			return
		with _SPEAK_LOCK:
			if _engine._speak == self._speakPlan:
				_engine._speak = self._espeakSpeak
			if _engine.onIndexReached == self._heldIndex:
				_engine.onIndexReached = self._onIndex
			player._close_ao()
			player.hold = False

	def _currentGeneration(self):
		with _GEN_LOCK:
			return self._generation

	def _generationChanged(self, generation):
		return generation is not None and generation != self._currentGeneration()

	def terminate(self):
		if self._driverTerminated:
			return
		self._driverTerminated = True
		# Stop speech first: _speakPlan checks the generation between parts
		# and natural.stop() ends a render in progress, so the patches below
		# come off with no utterance in flight.
		try:
			self.cancel()
		except Exception:
			log.error("eSpeak NG Advanced: cancel during terminate failed", exc_info=True)
		try:
			if self._natural is not None:
				from speech.extensions import pre_speechQueued
				from . import naturalPanel

				self._updater.stop()
				pre_speechQueued.unregister(self._onSpeechQueued)
				try:
					naturalPanel.unregister()
				except Exception:
					log.error("eSpeak NG Advanced: panel unregister failed", exc_info=True)
		finally:
			try:
				super().terminate()
			finally:
				if self._natural is not None:
					self._restoreEngine()  # after: it ends through _Player too
					self._natural.unload(terminating=True)

	# What NVDA will say next

	def _onSpeechQueued(self, speechSequence):
		"""NVDA hands over one utterance at a time, when the one before has been heard, and a
		natural voice then needs its time to start. What waits in NVDA's queue is noted here, on
		NVDA's main thread, so that its first words are rendered while the last ones play."""
		if not (self._naturalVoices and self._assigned and _engine.bgQueue.unfinished_tasks) or len(self._queued) >= 20:
			return  # nothing speaks: it is handed over at once
		try:
			utterance = []
			for item in [*speechSequence, EndUtteranceCommand()]:
				if not isinstance(item, EndUtteranceCommand):
					utterance.append(item)
				elif words := _words(utterance):
					first = next((p for p in self._plan(self._preprocessSequence(
						[x for x in utterance if isinstance(x, (str, SynthParamCommand, IndexCommand, BreakCommand))],
					)).parts if isinstance(p, list)), None)
					self._queued.append((words, first))
					utterance = []
		except Exception:
			log.error("eSpeak NG Advanced: looking ahead failed", exc_info=True)

	def _handedOver(self, speechSequence):
		"""This is spoken now: it waits no longer, nor does what came before it."""
		words = _words(speechSequence)
		for i, (queued, _first) in enumerate(list(self._queued)):
			if queued == words:
				for _ in range(i + 1):
					self._queued.popleft()
				return
		self._queued.clear()  # NVDA cut its texts up differently: what is noted would never come

	def _upcoming(self, parts, at, entry):
		"""The natural text after entry number entry of parts[at], as Engine.prepare() takes it, or None."""
		later = [(parts[at][0], parts[at][1], entry + 1)] + [(p[0], p[1], 0) for p in parts[at + 1:] if isinstance(p, list)]
		later += [(first[0], first[1], 0) for _words, first in list(self._queued) if first]
		for key, entries, start in later:
			for i in range(start, len(entries)):
				if entries[i][0] == "text" and entries[i][1].strip():
					return (key, entries[i][1], self._speedOf(key, entries[i][3][1]), *self._mannerOf(key), _continues(entries, i))
		return None

	def _speedOf(self, key, rateBy):
		speed = max(0.3, _engine.getParameter(_engine.espeakRATE, 1) / _ESPEAK_DEFAULT_WPM)
		return max(0.25, speed * (self._voiceSpeed.get(key) or self._naturalSpeed) / 100 * rateBy)

	def _mannerOf(self, key):
		return STYLES[self._style], self._speaker.get(key)

	# Natural voice settings, beside the voices: on or off, and
	# {language family: voice key}.

	def _settingsPath(self):
		return os.path.join(self._store.root, "settings.json")

	def _loadNaturalSettings(self):
		try:
			with open(self._settingsPath(), encoding="utf-8") as f:
				data = json.load(f)
		except (OSError, ValueError):
			data = {}
		if not isinstance(data, dict):
			data = {}

		def dict_field(name):
			value = data.get(name)
			return value if isinstance(value, dict) else {}

		def one_of(name, choices, default):
			# A list or an object cannot be looked up in a dict; no choice is one.
			value = data.get(name)
			return value if isinstance(value, (str, int)) and value in choices else default

		self._assigned = {k: v for k, v in dict_field("assigned").items()
			if isinstance(v, str) and v in self._store.voices}
		self._naturalVoices = bool(data.get("enabled"))
		# As on Android: speaking style, switching to other languages' natural voices,
		# global natural speed, lone-char eSpeak routing, switching sensitivity,
		# script language overrides, per-language mixed behavior, per-voice speed and speaker.
		self._style = one_of("style", STYLES, "natural")
		self._switchLanguages = data.get("switchLanguages", True) is not False
		self._naturalSpeed = one_of("naturalSpeed", VOICE_SPEEDS, 100)
		self._espeakForCharacters = data.get("espeakForCharacters", True) is not False
		self._fullerSound = data.get("fullerSound", True) is not False
		self._switchingSensitivity = one_of("switchingSensitivity", SWITCHING_SENSITIVITIES, "words")
		self._detectLatin = data.get("detectLatin") is True
		self._scriptLanguages = {
			str(k): str(v) for k, v in dict_field("scriptLanguages").items()
			if v and str(v).isascii()
		}
		self._whenMixed = {
			str(k): str(v) for k, v in dict_field("whenMixed").items() if v
		}
		self._voiceSpeed = {k: v for k, v in dict_field("voiceSpeed").items()
			if k in self._store.voices and v in VOICE_SPEEDS}
		self._speaker = {k: v for k, v in dict_field("speaker").items()
			if k in self._store.voices and isinstance(v, int) and not isinstance(v, bool) and v >= 0}
		self._naturalOnly = data.get("naturalOnly") is True
		self._updateVoices = data.get("updateVoices") is not False
		quick = data.get("quickBigVoices")
		self._quickBigVoices = quick if isinstance(quick, bool) else self._naturalModule.plenty_of_memory()
		self._natural.unpack_large(self._quickBigVoices)
		hidden = data.get("hiddenEngines")
		self._hiddenEngines = [e for e in hidden if isinstance(e, str)] if isinstance(hidden, list) else []
		self._shortLists = data.get("shortLists") is not False
		self._applyScriptLanguages()
		self.preload()

	def _applyScriptLanguages(self):
		if self._natural is None:
			return
		defaults = (
			"latin", "hi", "bn", "ar", "cyr", "he", "el", "te", "or", "zh", "ja", "eth",
		)
		with _SPEAK_LOCK:
			for sk in defaults:
				try:
					self._natural.nv.nv_set_script_language(
						sk.encode("ascii"), (self._scriptLanguages.get(sk) or "").encode("ascii", "ignore"))
				except Exception:
					log.error(f"eSpeak NG Advanced: script language {sk} failed", exc_info=True)

	def _saveNaturalSettings(self):
		# Locked and atomic (tmp + replace): two saves racing (panel toggle
		# vs a download finishing) once tore the file, and the loader then
		# silently dropped every assignment.
		if not self._mayWrite:
			return
		with _SETTINGS_LOCK:
			self._writeNaturalSettings({
				"enabled": self._naturalVoices,
				"assigned": self._assigned,
				"style": self._style,
				"switchLanguages": self._switchLanguages,
				"naturalSpeed": self._naturalSpeed,
				"espeakForCharacters": self._espeakForCharacters,
				"fullerSound": self._fullerSound,
				"switchingSensitivity": self._switchingSensitivity,
				"detectLatin": self._detectLatin,
				"scriptLanguages": self._scriptLanguages,
				"whenMixed": self._whenMixed,
				"voiceSpeed": self._voiceSpeed,
				"speaker": self._speaker,
				"hiddenEngines": self._hiddenEngines,
				"shortLists": self._shortLists,
				"naturalOnly": self._naturalOnly,
				"updateVoices": self._updateVoices,
				"quickBigVoices": self._quickBigVoices,
			})

	def _writeNaturalSettings(self, settings):
		tmp = self._settingsPath() + ".tmp"
		for attempt in range(5):
			try:
				os.makedirs(self._store.root, exist_ok=True)
				with open(tmp, "w", encoding="utf-8") as f:
					json.dump(settings, f, indent="\t")
				os.replace(tmp, self._settingsPath())
				return
			except OSError:  # a backup or an antivirus has it open for a moment, or the disk is full
				if attempt == 4:
					# The choice holds until NVDA ends, and is saved with the next one.
					log.error("eSpeak NG Advanced: the natural voice settings were not saved", exc_info=True)
				else:
					time.sleep(0.02)

	def naturalOption(self, name):
		"""style, switchLanguages, hiddenEngines (list), voiceSpeed (dict) or speaker (dict): the panel's choices."""
		value = getattr(self, "_" + name)
		return dict(value) if isinstance(value, dict) else value

	def setNaturalOption(self, name, value, key=None):
		"""Set a choice; with key, a per-voice one (None removes it: the default)."""
		# Mutation and save under one lock: another thread's dump must not
		# iterate a dict this thread is changing.
		with _SETTINGS_LOCK:
			if key is None:
				setattr(self, "_" + name, value)
			else:
				table = getattr(self, "_" + name)
				if value is None:
					table.pop(key, None)
				else:
					table[key] = value
			if name == "quickBigVoices":
				self._natural.unpack_large(value)
			if name == "scriptLanguages":
				_engine._execWhenDone(self._applyScriptLanguages)
			self._saveNaturalSettings()

	def assign(self, language, key):
		"""Give a language a natural voice (None: eSpeak reads it)."""
		with _SETTINGS_LOCK:
			if key:
				self._assigned[language] = key
				self._failed.pop(key, None)
			else:
				self._assigned.pop(language, None)
			self._saveNaturalSettings()
		self.preload()

	def unassign(self, languages):
		"""eSpeak reads these languages: their voices are being deleted. Loads nothing, or the
		voices next in line would load just then, and could not be deleted with the rest."""
		with _SETTINGS_LOCK:
			for language in languages:
				self._assigned.pop(language, None)
			self._saveNaturalSettings()

	def assigned(self):
		return dict(self._assigned)

	def preload(self):
		"""Load the chosen voices in the background, so the first words are not late."""
		if not (self._naturalVoices and self._assigned):
			return
		own = self._assigned.get(self._naturalModule.family(self._language))
		# The voice NVDA itself speaks with comes first: its words come first.
		keys = sorted({k for k in self._assigned.values() if self._store.is_installed(k)}, key=lambda k: k != own)
		for key in keys[: self._natural.KEEP]:
			self._natural.load(key).voice.add_done_callback(lambda voice, key=key: self._noteFailure(key, voice.exception()))

	def _noteFailure(self, key, error):
		"""A voice failed to load or to speak: it rests, and NVDA says so the first time."""
		if error is None or isinstance(error, self._naturalModule.NotLoaded):
			return
		log.error(f"Natural voice {key} failed; eSpeak reads instead", exc_info=error)
		if key not in self._failed:
			import queueHandler
			import ui
			from .naturalPanel import _voiceName

			# Not wx.CallAfter: a voice may fail before NVDA has its wx.App.
			queueHandler.queueFunction(queueHandler.eventQueue, ui.message, _(
				# Translators: said when a natural voice does not work. {voice}: its name.
				"The natural voice {voice} does not work, so eSpeak NG reads instead. "
				"If this happens again, delete the voice and download it again.",
			).format(voice=_voiceName(key)))
		self._failed[key] = time.monotonic()

	def voiceChanged(self, key, wait=False):
		"""A voice was downloaded again or deleted: forget what was known of it, and read its files again."""
		self._configs.pop(key, None)
		self._failed.pop(key, None)
		load = self._natural.reload(key)
		if wait and load is not None:
			load.voice.result()

	def setUpdateVoices(self, value):
		self.setNaturalOption("updateVoices", bool(value))
		if self._mayWrite:
			self._updater.start(delay=0) if value else self._updater.stop()

	def _get_naturalVoices(self) -> bool:
		return self._naturalVoices

	def _set_naturalVoices(self, value: bool):
		value = bool(value) and self._natural is not None
		if value == self._naturalVoices:
			return
		with _SETTINGS_LOCK:
			self._naturalVoices = value
			self._saveNaturalSettings()
		if value:
			self._natural.revive()
			self.preload()
		elif self._natural is not None:
			_engine._execWhenDone(self._unloadIfOff)

	def _unloadIfOff(self):
		if not self._naturalVoices:  # else they were switched on again meanwhile
			self._natural.unload(terminating=True)

	def _keyUsable(self, key):
		"""An installed voice not resting after a load failure, or None."""
		if not key or not self._store.is_installed(key):
			return None
		# A voice that failed to load waits a minute before it is tried again.
		failed = self._failed.get(key)
		return None if failed and time.monotonic() - failed < _RETRY_SECONDS else key

	def _voiceFor(self, language):
		"""The installed natural voice chosen for a language, or None."""
		return self._keyUsable(self._assigned.get(self._naturalModule.family(language)))

	def languageIsSupported(self, lang):
		"""NVDA says "not supported" before text in other languages: not for one a natural voice reads."""
		return super().languageIsSupported(lang) or (self._naturalVoices and self._voiceFor(lang) is not None)

	def naturalOnlyAllowed(self):
		"""Whether a natural voice, not eSpeak, reads the synthesizer's own language."""
		return self._voiceFor(self._language) is not None

	def _readsLetters(self, key):
		if key not in self._configs:
			try:
				self._configs[key] = self._naturalModule.Config(
					key, self._store.config_path(key)).reads_letters
			except Exception:
				# A missing/corrupt config (partial delete, antivirus):
				# mark the voice failed so _voiceFor rests it, and treat it
				# as a phoneme voice - its load will fail into eSpeak fallback.
				log.error(f"Natural voice {key} has an unreadable config", exc_info=True)
				self._failed[key] = time.monotonic()
				return False
		return self._configs[key]

	# Speech

	def _preprocessSequence(self, speechSequence):
		if self._readKanji:
			speechSequence = self._kanjiAsKana(speechSequence)
		if not (self._hinglish or self._phrasePauses):
			return speechSequence
		lang = self._language
		chars = False
		out = []
		for item in speechSequence:
			if isinstance(item, LangChangeCommand):
				lang = item.lang or self._language
			elif isinstance(item, CharacterModeCommand):
				chars = item.state
			elif isinstance(item, str) and not chars:
				if self._hinglish:
					item = naturalText.HinglishReader.process(item)
				if self._phrasePauses:
					item = naturalText.phrase_pauses(item, lang)
			out.append(item)
		return out

	def _kanjiAsKana(self, speechSequence):
		"""Japanese as the kana eSpeak can read, each piece in Japanese; a natural voice reads kanji itself."""
		dictionary = self._store.kanji() if self._natural is not None else None
		if dictionary is None or (self._naturalVoices and self._voiceFor("ja")):
			return speechSequence
		natural = self._naturalModule
		lang = self._language
		out = []
		for item in speechSequence:
			if isinstance(item, LangChangeCommand):
				lang = item.lang or self._language
			if not isinstance(item, str) or item.isascii():
				out.append(item)
				continue
			for runLanguage, text in natural.script_runs(item, lang):
				if runLanguage != "ja":
					out.append(text)
				elif natural.family(lang) == "ja":
					out.append(natural.kana(self._natural.nv, dictionary, text))
				else:
					out += [LangChangeCommand("ja"), natural.kana(self._natural.nv, dictionary, text), LangChangeCommand(lang)]
		return out

	def _fetchKanji(self):
		"""Get the dictionary in the background while the setting is on."""
		if self._natural is None:
			return  # still starting: _startNatural calls again
		self._store.keepKanji = self._readKanji
		if not (self._readKanji and self._mayWrite) or self._store.kanji() is not None:
			return

		def fetch():
			import ui
			import wx

			try:
				self._store.fetch_kanji()
				# Translators: said when the dictionary for reading Japanese kanji has been downloaded.
				message = _("Japanese kanji are now read")
			except Exception:
				log.error("eSpeak NG Advanced: the Japanese dictionary was not downloaded", exc_info=True)
				# Translators: said when the dictionary for reading Japanese kanji could not be downloaded.
				message = _("The Japanese dictionary could not be downloaded. It will be tried again later.")
			if not self._driverTerminated:
				wx.CallAfter(ui.message, message)

		threading.Thread(target=fetch, name="espeakAdvancedKanji", daemon=True).start()

	def _preparePlayerOptimizer(self, speechSequence):
		if self._player is None:
			return
		profile = AUDIO_OPTIMIZER_PROFILES.get(self._audioOptimizer, 0)
		if profile <= 0:
			self._player.prepare_utterance(0, _ESPEAK_DEFAULT_WPM, False)
			return
		strs = [x for x in speechSequence if isinstance(x, str) and x.strip()]
		single = len(strs) == 1 and _isLoneCharacter(strs[0])
		rate = _engine.getParameter(_engine.espeakRATE, 1)
		self._player.prepare_utterance(profile, rate, single)

	def speak(self, speechSequence):
		# Capture the generation first: a cancel landing during planning must
		# drop this utterance, not be adopted as its generation (finding from
		# the audit: the snapshot used to happen inside _plan).
		generation = self._currentGeneration()
		self._handedOver(speechSequence)
		try:
			self._preparePlayerOptimizer(speechSequence)
			seq = self._preprocessSequence(speechSequence)
		except Exception:
			log.error("eSpeak NG Advanced: preparing speech failed, eSpeak reads instead", exc_info=True)
			if not self._generationChanged(generation):
				with _SSML_LOCK:
					super().speak(speechSequence)
			return
		if not (self._naturalVoices and self._assigned):
			# The leaf call into the engine copy takes _SSML_LOCK: _ssml()
			# swaps _engine.speak to capture, and an utterance queued during
			# that swap would land in the capture list and be lost.
			with _SSML_LOCK:
				return super().speak(seq)
		try:
			plan = self._plan(seq, generation)
		except Exception:
			# Planning must never escape speak(): NVDA would drop the
			# utterance (or worse). eSpeak reads the sequence as without
			# natural voices.
			log.error("eSpeak NG Advanced: planning failed, eSpeak reads instead", exc_info=True)
			if not self._generationChanged(generation):
				with _SSML_LOCK:
					super().speak(seq)
			return
		if all(isinstance(p, str) for p in plan.parts):
			# No natural voice reads any of it: exactly as without them.
			if not self._generationChanged(generation):
				with _SSML_LOCK:
					super().speak(seq)
			return
		if self._generationChanged(generation):
			return
		with _SSML_LOCK:
			_engine.speak(plan)

	def _plan(self, sequence, generation=None):
		plan = _Plan(self._currentGeneration() if generation is None else generation)
		builder = _PlanBuilder(self, plan)
		for item in sequence:
			builder.add(item)
		builder.flushEspeak()
		if builder.only:
			plan.wait = _LOAD_WAIT_NATURAL_ONLY
		return plan

	def _ssml(self, language, items):
		"""The SSML NVDA's own driver makes for these items (its speak(), captured)."""
		captured = []
		with _SSML_LOCK:
			speak = _engine.speak
			_engine.speak = captured.append
			try:
				prefix = [LangChangeCommand(language)] if language else []
				super().speak(prefix + list(items))
			finally:
				_engine.speak = speak
		return "".join(captured)

	def _heldIndex(self, index):
		if index is None and self._player.hold:
			return
		self._onIndex(index)

	def _speakPlan(self, plan):
		with _SPEAK_LOCK:
			self._speakPlanLocked(plan)

	def _speakPlanLocked(self, plan):
		"""Runs on the engine's background thread, in order with other speech."""
		player = self._player
		# The optimizer's native open/reset/close happens here, on the
		# feeding thread, before this utterance's first sample.
		try:
			player.apply_pending()
		except Exception:
			log.error("eSpeak NG Advanced: audio enhancer prepare failed", exc_info=True)
		if isinstance(plan, str):
			return self._espeakSpeak(plan)
		generation = plan.generation

		def stopped():
			return self._generationChanged(generation)

		failed = False  # the last part, whose end is the end of speech
		try:
			for i, part in enumerate(plan.parts):
				if stopped():
					return
				last = i == len(plan.parts) - 1
				player.hold = not last
				try:
					if isinstance(part, str):
						self._espeakSpeak(part)
						continue
					_engine.isSpeaking = True
					self._speakNatural(part[0], part[1], stopped, plan.wait, functools.partial(self._upcoming, plan.parts, i))
				except Exception:
					# One bad part must not swallow the rest of the utterance
					# or the done signal: fall back to each entry's SSML.
					log.error("eSpeak NG Advanced: a speech part failed; eSpeak reads instead", exc_info=True)
					failed = last
					if isinstance(part, list):
						for entry in part[1]:
							if entry[0] == "text" and entry[1].strip() and not stopped():
								try:
									self._espeakReads(entry[2])
								except Exception:
									log.error("eSpeak NG Advanced: fallback speech failed", exc_info=True)
			if not stopped() and plan.parts and (failed or not isinstance(plan.parts[-1], str)):
				player.hold = False
				# Through the wrapper, so the optimizer's fade tail flushes.
				player.idle()
				_engine.isSpeaking = False
				self._onIndex(None)
		finally:
			player.hold = False
			if plan.parts and any(not isinstance(p, str) for p in plan.parts):
				# A natural part ended (or escaped): never leave the engine
				# believing it is still speaking, even when an eSpeak part
				# was meant to follow it.
				_engine.isSpeaking = False

	def _speakNatural(self, key, entries, stopped, wait=_LOAD_WAIT, upcoming=lambda entry: None):
		pitch = self.pitch
		# NVDA's 40-50 (eSpeak's own range of defaults) keep the voice's own pitch.
		pitchFactor = 2 ** ((pitch - 40) / 100) if pitch < 40 else 2 ** ((pitch - 50) / 100) if pitch > 50 else 1.0
		volume = max(0, self.volume) / 100
		player = self._player
		outRate = player.samplesPerSec
		failed = False
		for idx, (kind, value, *rest) in enumerate(entries):
			if stopped():
				return
			if kind == "index":
				try:
					player.play(b"", onDone=lambda index=value: self._onIndex(index))
				except Exception:
					log.error("eSpeak NG Advanced: index callback failed", exc_info=True)
			elif kind == "break":
				try:
					player.play(bytes(2 * int(outRate * value / 1000)))
				except Exception:
					log.error("eSpeak NG Advanced: break feed failed", exc_info=True)
			elif value.strip():
				ssml, (pitchBy, rateBy, volumeBy) = rest
				if not failed:
					self._player.bypass_optimizer = True
					try:
						self._natural.speak(key, value, outRate, self._speedOf(key, rateBy),
							max(0.25, min(4.0, pitchFactor * pitchBy)), max(0.0, volume * volumeBy), player.play, stopped,
							*self._mannerOf(key), continuation=_continues(entries, idx), pause_scale=self._pauseScale, wait=wait,
							fuller=self._fullerSound, upcoming=functools.partial(upcoming, idx))
						continue
					except self._naturalModule.Stopped:
						return
					except self._naturalModule.NotLoaded:
						failed = True  # for this part only: it goes on loading
					except Exception as e:
						if stopped():
							return
						# eSpeak reads the rest of this part too, instead of
						# the voice being tried again for every entry.
						failed = True
						self._noteFailure(key, e)
					finally:
						self._player.bypass_optimizer = False
				if stopped():
					return
				self._espeakReads(ssml)
				_engine.isSpeaking = True

	def _espeakReads(self, ssml):
		"""eSpeak reads what a natural voice could not. Its own "done" would end the sequence here: held."""
		hold, self._player.hold = self._player.hold, True
		self._player.bypass_optimizer = False
		try:
			self._espeakSpeak(ssml)
		finally:
			self._player.hold = hold

	def preview(self, key, language, text):
		"""Read text with a natural voice now, in use or not (the panel's Listen)."""
		if self._natural is None:
			return
		import speech

		try:
			# Build before cancelling: a failed build must not cut off
			# whatever is speaking now and then preview nothing.
			ssml = self._ssml(language, [text])
		except Exception:
			log.error("eSpeak NG Advanced: preview SSML failed", exc_info=True)
			return
		speech.cancelSpeech()
		# Synchronous too: cancelSpeech() is queued on the speech thread, and
		# its own drop must not swallow the preview queued after it.
		self.cancel()
		plan = _Plan(self._currentGeneration())
		plan.wait = None  # Listen is for this voice: never eSpeak instead
		plan.parts.append([key, [("text", text, ssml, (1.0, 1.0, 1.0))]])
		self._failed.pop(key, None)
		self._preparePlayerOptimizer([text])
		with _SSML_LOCK:
			_engine.speak(plan)

	def cancel(self):
		with _GEN_LOCK:
			self._generation += 1
		self._queued.clear()
		try:
			super().cancel()
		finally:
			if self._natural is not None:
				self._natural.stop()

	# A setting never cancels speech by itself: NVDA would go on waiting for the end of
	# what was cut off, and say nothing until the next key. NVDA's own _execWhenDone (its
	# setParameter uses it too) applies it between two utterances, on the speech thread:
	# also what the engine needs, as it reloads its dictionaries for some of them.

	def _applyEspeakOptions(self):
		opts = (_SMOOTH_HARMONICS if self._smoothHarmonics else 0) | (
			_BETTER_PRONUNCIATION if self._betterPronunciation else 0
		)
		_engine.setParameter(_ESPEAK_OPTIONS, opts, 0)

	def _get_betterPronunciation(self) -> bool:
		return self._betterPronunciation

	def _set_betterPronunciation(self, value: bool):
		if bool(value) == self._betterPronunciation:
			return
		self._betterPronunciation = bool(value)
		self._applyEspeakOptions()

	def _get_smoothHarmonics(self) -> bool:
		return self._smoothHarmonics

	def _set_smoothHarmonics(self, value: bool):
		if bool(value) == self._smoothHarmonics:
			return
		self._smoothHarmonics = bool(value)
		self._applyEspeakOptions()

	def _get_pauseScale(self) -> int:
		return self._pauseScale

	def _set_pauseScale(self, value: int):
		val = max(50, min(100, int(value)))
		if val == self._pauseScale:
			return
		self._pauseScale = val
		_engine.setParameter(_ESPEAK_PAUSE_SCALE, val, 0)

	def _get_audioOptimizer(self) -> str:
		return self._audioOptimizer

	def _set_audioOptimizer(self, value: str):
		self._audioOptimizer = value if value in AUDIO_OPTIMIZER_PROFILES else "off"

	# NVDA looks it up as id.capitalize() + 's', which makes the O small.
	def _get_availableAudiooptimizers(self) -> OrderedDict:
		return OrderedDict(
			(k, StringParameterInfo(k, lbl()))
			for k, lbl in _AUDIO_OPTIMIZER_LABELS.items()
		)

	def _get_phrasePauses(self) -> bool:
		return self._phrasePauses

	def _set_phrasePauses(self, value: bool):
		self._phrasePauses = bool(value)

	def _get_hinglish(self) -> bool:
		return self._hinglish

	def _set_hinglish(self, value: bool):
		self._hinglish = bool(value)

	def _get_readKanji(self) -> bool:
		return self._readKanji

	def _set_readKanji(self, value: bool):
		if bool(value) != self._readKanji:
			self._readKanji = bool(value)
			self._fetchKanji()

	@classmethod
	def check(cls):
		return os.path.isfile(_DLL_PATH) and os.path.isdir(
			os.path.join(_ADDON_DIR, "synthDrivers", "espeak-ng-data"),
		)
