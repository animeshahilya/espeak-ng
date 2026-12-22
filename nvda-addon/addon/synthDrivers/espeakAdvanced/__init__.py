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

import ctypes
import importlib.util
import json
import os
import threading
import time
import types
import unicodedata

from collections import OrderedDict

import addonHandler
from autoSettingsUtils.driverSetting import BooleanDriverSetting, DriverSetting, NumericDriverSetting
from logHandler import log
from speech.commands import (
	BreakCommand,
	CharacterModeCommand,
	IndexCommand,
	LangChangeCommand,
	PitchCommand,
	RateCommand,
	VolumeCommand,
)
from synthDriverHandler import StringParameterInfo
from synthDrivers import _espeak as _nvdaEngine
from synthDrivers import espeak as _nvdaDriver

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
# Held for a whole _speakPlan (the engine's speech thread) and by the
# betterPronunciation setter, whose setParameter reloads the engine's
# dictionaries: without it the settings thread can free a dictionary the
# speech thread is inside (use-after-free). The setter cancels first, so
# acquiring it waits at most one chunk render.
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


class _Player:
	"""NVDA's player for the engine copy, able to hold back "done speaking" and filter eSpeak audio.

	When a sequence mixes eSpeak and natural voices, eSpeak's callback ends
	each of its parts with player.idle() and an index of None, which NVDA takes
	as the end of speech; while held, those wait for the last part.
	"""

	def __init__(self, player, nv=None):
		self.real = player
		self.nv = nv
		self.hold = False
		self.bypass_optimizer = False
		self._profile = 0
		self._ao = None
		self._ao_rate = 0
		self._ao_profile = 0
		self._pending_ao = None

	def _ensure_ao(self, wpm, single_char):
		if self.nv is None or self._profile <= 0:
			self._close_ao()
			return
		open_fn = getattr(self.nv, "nv_audio_opt_open", None)
		reset_fn = getattr(self.nv, "nv_audio_opt_reset", None)
		if open_fn is None:
			return
		sr = getattr(self.real, "samplesPerSec", 22050) or 22050
		if self._ao is None or self._ao_rate != sr or self._ao_profile != self._profile:
			self._close_ao()
			self._ao = open_fn(int(sr), int(self._profile), int(wpm), int(bool(single_char)))
			self._ao_rate = sr
			self._ao_profile = self._profile
		elif reset_fn is not None:
			reset_fn(self._ao, int(wpm), int(bool(single_char)))

	def _close_ao(self):
		if self._ao is not None and self.nv is not None:
			close_fn = getattr(self.nv, "nv_audio_opt_close", None)
			if close_fn is not None:
				close_fn(self._ao)
		self._ao = None
		self._ao_rate = 0
		self._ao_profile = 0

	def prepare_utterance(self, profile_id, wpm, single_char):
		# Queue only: the native open/reset/close runs in apply_pending() on
		# the engine thread, where feed()/idle() also run. Opening or closing
		# the handle from NVDA's speech thread while the engine thread is
		# feeding the previous utterance through it would free it mid-use.
		self._pending_ao = (int(profile_id or 0), int(wpm), bool(single_char))

	def apply_pending(self):
		pending = getattr(self, "_pending_ao", None)
		if pending is None:
			return
		self._pending_ao = None
		self._profile, wpm, single_char = pending
		if self._profile > 0:
			self._ensure_ao(wpm, single_char)
		else:
			self._close_ao()

	def feed(self, data, size=None, onDone=None):
		# NVDA's eSpeak callback hands its samples as a pointer with their size in
		# bytes (and None to mark an index); natural voices feed bytes.
		n = (size if size is not None else len(data) if data else 0) // 2
		proc_fn = getattr(self.nv, "nv_audio_opt_process", None)
		if self._ao is not None and not self.bypass_optimizer and data and n and proc_fn is not None:
			arr = (ctypes.c_short * n).from_buffer_copy(ctypes.string_at(data, 2 * n))
			proc_fn(self._ao, arr, n)
			data, size = bytes(arr), None
		return self.real.feed(data, size=size, onDone=onDone)

	def idle(self):
		if not self.hold:
			if self._ao is not None and not self.bypass_optimizer and self.nv is not None:
				fin_fn = getattr(self.nv, "nv_audio_opt_finish", None)
				if fin_fn is not None:
					tail = (ctypes.c_short * 64)()
					n = fin_fn(self._ao, tail, 64)
					if n > 0:
						self.real.feed(bytes(memoryview(tail).cast("B")[: 2 * n]))
			self.real.idle()

	def __getattr__(self, name):
		return getattr(self.real, name)


class _Plan:
	"""One speech sequence as parts: eSpeak SSML strings and natural voice lists."""

	def __init__(self, generation):
		self.generation = generation
		self.parts = []


class SynthDriver(_driver.SynthDriver):
	name = "espeakAdvanced"
	# Product name; not translated.
	description = "eSpeak NG Advanced"

	supportedSettings = _driver.SynthDriver.supportedSettings + (
		BooleanDriverSetting(
			"betterPronunciation",
			# Translators: a checkbox in NVDA's voice settings for eSpeak NG Advanced.
			# On, languages such as Dutch, Swedish, Polish and Russian use newer word
			# fixes from eSpeak NG contributors; off reads exactly as NVDA's eSpeak NG.
			_("&Better pronunciation"),
			defaultVal=False,
		),
		BooleanDriverSetting(
			"smoothHarmonics",
			# Translators: a checkbox in NVDA's voice settings for smoother eSpeak harmonics.
			_("Smoother &harmonics"),
			availableInSettingsRing=True,
			defaultVal=False,
		),
		NumericDriverSetting(
			"pauseScale",
			# Translators: reading pace (pause length multiplier in percent) in NVDA's voice settings.
			_("Reading &pace (pause length %)"),
			minVal=50,
			maxVal=100,
			normalStep=5,
			largeStep=10,
			availableInSettingsRing=True,
			defaultVal=100,
		),
		DriverSetting(
			"audioOptimizer",
			# Translators: audio conditioning profile for eSpeak voices.
			_("&Audio enhancer"),
			availableInSettingsRing=True,
			defaultVal="off",
		),
		BooleanDriverSetting(
			"phrasePauses",
			# Translators: insert short pauses before phrase starters in long unpunctuated English/Hindi text.
			_("Pause before &phrases"),
			defaultVal=False,
		),
		BooleanDriverSetting(
			"hinglish",
			# Translators: read Romanized Hindi typed in Latin letters with Hindi pronunciation.
			_("Read Romanized &Hindi (Hinglish)"),
			defaultVal=False,
		),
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
	_naturalVoices = False
	_natural = None

	def __init__(self):
		# Before super(): the base class may apply saved settings through the
		# setters below, and those call cancel(), which bumps _generation.
		self._generation = 0
		self._driverTerminated = False
		super().__init__()
		if NATURAL:
			from . import natural, naturalStore
			import globalVars

			self._naturalModule = natural
			self._store = naturalStore.Store(os.path.join(globalVars.appArgs.configPath, "espeakAdvanced"))
			try:
				self._natural = natural.Engine(_engine.espeakDLL, self._store)
			except AttributeError:
				# A DLL without natural voices: eSpeak NG alone, as before.
				log.error("eSpeak NG Advanced: this engine has no natural voices", exc_info=True)
				return
			self._failed = {}  # voice key -> when it last failed to load
			self._configs = {}
			# Settings first, patching second: a malformed settings file must
			# not leave the shared engine copy half-patched (wrapped player
			# with no _speak replacement, stale bound callbacks on the next
			# activation).
			self._loadNaturalSettings()
			patched = []
			try:
				self._player = _engine.player = _Player(_engine.player, self._natural.nv)
				patched.append("player")
				self._onIndex = _engine.onIndexReached
				_engine.onIndexReached = self._heldIndex
				patched.append("index")
				self._espeakSpeak = _engine._speak
				# _engine.speak queues _speak and stop() drops queued _speak calls: a
				# plan queued as _speak is dropped by a cancel like any utterance.
				_engine._speak = self._speakPlan
				patched.append("speak")
				from . import naturalPanel

				naturalPanel.register(self)
				patched.append("panel")
			except Exception:
				log.error("eSpeak NG Advanced: could not install natural voices; eSpeak NG alone", exc_info=True)
				if "panel" in patched:
					try:
						naturalPanel.unregister()
					except Exception:
						pass
				if "speak" in patched:
					_engine._speak = self._espeakSpeak
				if "index" in patched:
					_engine.onIndexReached = self._onIndex
				if "player" in patched:
					self._player._close_ao()
					if _engine.player is self._player:
						_engine.player = self._player.real
				self._natural = None

	def _currentGeneration(self):
		with _GEN_LOCK:
			return self._generation

	def _generationChanged(self, generation):
		return generation is not None and generation != self._currentGeneration()

	def terminate(self):
		if getattr(self, "_driverTerminated", False):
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
				from . import naturalPanel

				try:
					naturalPanel.unregister()
				except Exception:
					log.error("eSpeak NG Advanced: panel unregister failed", exc_info=True)
				# Undo the patches on the shared engine copy, or the next
				# activation wraps them again (another layer per switch) and
				# its callbacks chain onto this dead driver instance. Under
				# _SPEAK_LOCK so the engine thread is not inside feed() when
				# the optimizer handle closes; identity-guarded so a stale
				# terminate cannot clobber a newer driver's patches.
				with _SPEAK_LOCK:
					if getattr(_engine, "_speak", None) == self._speakPlan:
						_engine._speak = self._espeakSpeak
					if getattr(_engine, "onIndexReached", None) == self._heldIndex:
						_engine.onIndexReached = self._onIndex
					player = getattr(self, "_player", None)
					if player is not None:
						player._close_ao()
						if _engine.player is player:
							_engine.player = player.real
						player.hold = False
		finally:
			try:
				super().terminate()
			finally:
				if self._natural is not None:
					self._natural.unload(terminating=True)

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

		self._assigned = {k: v for k, v in dict_field("assigned").items() if v in self._store.voices}
		self._naturalVoices = bool(data.get("enabled"))
		# As on Android: speaking style, switching to other languages' natural voices,
		# global natural speed, lone-char eSpeak routing, switching sensitivity,
		# script language overrides, per-language mixed behavior, per-voice speed and speaker.
		self._style = data.get("style") if data.get("style") in STYLES else "natural"
		self._switchLanguages = data.get("switchLanguages", True) is not False
		ns = data.get("naturalSpeed", 100)
		self._naturalSpeed = ns if ns in VOICE_SPEEDS else 100
		self._espeakForCharacters = data.get("espeakForCharacters", True) is not False
		sens = data.get("switchingSensitivity", "words")
		self._switchingSensitivity = sens if sens in SWITCHING_SENSITIVITIES else "words"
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
		hidden = data.get("hiddenEngines")
		self._hiddenEngines = [e for e in hidden if isinstance(e, str)] if isinstance(hidden, list) else []
		self._applyScriptLanguages()
		self.preload()

	def _applyScriptLanguages(self):
		nat = getattr(self, "_natural", None)
		if nat is None:
			return
		fn = getattr(nat.nv, "nv_set_script_language", None)
		if fn is None:
			return
		defaults = (
			"latin", "hi", "bn", "ar", "cyr", "he", "el", "te", "or", "zh", "ja", "eth",
		)
		choices = getattr(self, "_scriptLanguages", {}) or {}
		with _SPEAK_LOCK:
			for sk in defaults:
				try:
					fn(sk.encode("ascii"), str(choices.get(sk) or "").encode("ascii", "ignore"))
				except Exception:
					log.error(f"eSpeak NG Advanced: script language {sk} failed", exc_info=True)

	def _saveNaturalSettings(self):
		# Locked and atomic (tmp + replace): two saves racing (panel toggle
		# vs a download finishing) once tore the file, and the loader then
		# silently dropped every assignment.
		with _SETTINGS_LOCK:
			os.makedirs(self._store.root, exist_ok=True)
			tmp = self._settingsPath() + ".tmp"
			with open(tmp, "w", encoding="utf-8") as f:
				json.dump({
					"enabled": self._naturalVoices,
					"assigned": self._assigned,
					"style": self._style,
					"switchLanguages": self._switchLanguages,
					"naturalSpeed": self._naturalSpeed,
					"espeakForCharacters": self._espeakForCharacters,
					"switchingSensitivity": self._switchingSensitivity,
					"scriptLanguages": self._scriptLanguages,
					"whenMixed": self._whenMixed,
					"voiceSpeed": self._voiceSpeed,
					"speaker": self._speaker,
					"hiddenEngines": self._hiddenEngines,
					"naturalOnly": self._naturalOnly,
				}, f, indent="\t")
			os.replace(tmp, self._settingsPath())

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
			if name == "scriptLanguages" and hasattr(self, "_applyScriptLanguages"):
				# Applying reloads switch translators under _SPEAK_LOCK;
				# cancel first so the wait is at most one chunk render.
				self.cancel()
				self._applyScriptLanguages()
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

	def assigned(self):
		return dict(self._assigned)

	def preload(self):
		"""Load the chosen voices in the background, so the first words are not late."""
		if not (self._naturalVoices and self._assigned):
			return
		keys = [k for k in self._assigned.values() if self._store.is_installed(k)]

		def load():
			for key in keys[: self._natural.KEEP]:
				try:
					self._natural.voice(key)
				except Exception:
					self._failed[key] = time.monotonic()
					log.error(f"Natural voice {key} failed to load", exc_info=True)

		threading.Thread(target=load, name="espeakAdvanced.preload", daemon=True).start()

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
			with _SPEAK_LOCK:
				# A timed-out unload (terminate racing a preload) may have marked
				# the engine terminated; re-enabling natural voices revives it.
				self._natural.revive()
			self.preload()
		elif self._natural is not None:
			# Cancel first, so unload never closes voices under a render.
			self.cancel()
			with _SPEAK_LOCK:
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
				self._configs[key] = False
		return self._configs[key]

	# Speech

	def _preprocessSequence(self, speechSequence):
		if not (self._hinglish or self._phrasePauses) or not hasattr(self, "_naturalModule"):
			return speechSequence
		natural = self._naturalModule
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
					item = natural.hinglish_process(item)
				if self._phrasePauses:
					item = natural.phrase_pauses(item, lang)
			out.append(item)
		return out

	def _preparePlayerOptimizer(self, speechSequence):
		if not hasattr(self, "_player"):
			return
		profile = AUDIO_OPTIMIZER_PROFILES.get(getattr(self, "_audioOptimizer", "off"), 0)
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
		"""Split a speech sequence by who reads each part, keeping its commands in order."""
		natural = self._naturalModule
		plan = _Plan(self._currentGeneration() if generation is None else generation)
		espeak = []  # the eSpeak part being built: NVDA speech items
		espeakLang = [None]
		# natural parts: [key, [("text", s, eSpeak's SSML for s, mods) | ("index", n) | ("break", ms)]]
		spoken = []
		lastNaturalLang = [None]
		lastNaturalMods = [None]
		lastNaturalText = [None]
		language = None
		characters = False
		# "Natural voices only": never while eSpeak is the default voice.
		only = getattr(self, "_naturalOnly", False) and self.naturalOnlyAllowed()
		prosody = {}

		def flushEspeak():
			if any(isinstance(x, (str, IndexCommand, BreakCommand))
					or type(x).__name__ in ("PhonemeCommand", "BeepCommand", "WaveFileCommand") for x in espeak):
				plan.parts.append(self._ssml(espeakLang[0], espeak))
			espeak.clear()

		def toEspeak(lang, item):
			if espeak and espeakLang[0] != lang:
				flushEspeak()
			if not espeak:
				if prosody:
					espeak.extend(prosody.values())
				if characters and not isinstance(item, CharacterModeCommand):
					espeak.append(CharacterModeCommand(True))
			espeakLang[0] = lang
			espeak.append(item)

		def toNatural(key, lang, text):
			flushEspeak()
			mods = tuple(prosody[k].multiplier if k in prosody else 1.0 for k in ("pitch", "rate", "volume"))
			samePart = bool(spoken and plan.parts and plan.parts[-1] is spoken[-1] and spoken[-1][0] == key)
			if (samePart and spoken[-1][1] and spoken[-1][1][-1][0] == "text"
					and lastNaturalLang[0] == lang and lastNaturalMods[0] == mods):
				merged = lastNaturalText[0] + text
				spoken[-1][1][-1] = ("text", merged, self._ssml(lang, list(prosody.values()) + [merged]), mods)
				lastNaturalText[0] = merged
				return
			# eSpeak reads it instead if the voice fails; made here, on NVDA's thread.
			entry = ("text", text, self._ssml(lang, list(prosody.values()) + [text]), mods)
			if not samePart:
				spoken.append([key, []])
				plan.parts.append(spoken[-1])
			spoken[-1][1].append(entry)
			lastNaturalLang[0] = lang
			lastNaturalMods[0] = mods
			lastNaturalText[0] = text

		def current():
			"""Who the next command goes with: the part being built."""
			return "espeak" if espeak or not (plan.parts and isinstance(plan.parts[-1], list)) else "natural"

		for item in sequence:
			if isinstance(item, LangChangeCommand):
				language = item.lang
			elif isinstance(item, CharacterModeCommand):
				characters = item.state
				if espeak or not only:
					toEspeak(language, item)
			elif isinstance(item, (PitchCommand, RateCommand, VolumeCommand)):
				if item.multiplier == 1:
					prosody.pop(item.settingName, None)
				else:
					prosody[item.settingName] = item
				if espeak:
					toEspeak(espeakLang[0], item)
			elif isinstance(item, str):
				base = language or self._language
				if characters and not only:
					toEspeak(language, item)
					continue
				if not item.strip():
					if current() == "natural" and spoken and spoken[-1][1] and spoken[-1][1][-1][0] == "text":
						# Attach the whitespace to the previous natural entry:
						# a standalone blank entry would be skipped at playback
						# and the two chunks would run together with no gap.
						prev = spoken[-1][1][-1]
						spoken[-1][1][-1] = ("text", prev[1] + item, prev[2], prev[3])
						lastNaturalText[0] = prev[1] + item
					elif current() == "natural" and spoken:
						toNatural(spoken[-1][0], lastNaturalLang[0], item)
					else:
						toEspeak(espeakLang[0] if espeak else language, item)
					continue
				if not only and getattr(self, "_espeakForCharacters", True) and _isLoneCharacter(item):
					toEspeak(language, item)
					continue
				if only and _isLoneCharacter(item) and not any(ch.isalnum() for ch in item):
					toEspeak(language, item)  # a mark or symbol by itself: a natural voice has no sound for it
					continue
				base_key = self._voiceFor(base)
				letters_only = bool(base_key and self._readsLetters(base_key))
				runs = natural.script_runs(
					natural.separate_indic_sentences(item),
					base,
					sensitivity=getattr(self, "_switchingSensitivity", "words"),
					script_choices=getattr(self, "_scriptLanguages", None),
					letters_only=letters_only,
				)
				when_mixed = getattr(self, "_whenMixed", {}) or {}
				base_fam = natural.family(base)
				for runLang, text in runs:
					same = runLang == base_fam
					if same:
						key = self._voiceFor(runLang)
					else:
						mixed_rule = when_mixed.get(runLang, "")
						if only and mixed_rule == "espeak":
							mixed_rule = ""
						if mixed_rule == "espeak":
							key = None
						elif mixed_rule == "surrounding":
							# A letter voice cannot read the foreign run; fall
							# back to the usual rule (its own natural voice).
							key = base_key if not letters_only else (
								self._voiceFor(runLang) if self._switchLanguages else None)
						elif mixed_rule:
							key = self._keyUsable(mixed_rule) or self._voiceFor(runLang)
						else:
							key = self._voiceFor(runLang) if self._switchLanguages else None
					if key is None and only and not letters_only:
						key = base_key
					lang = language if same else runLang
					if key is None:
						# A run in another script with no natural voice: eSpeak in its
						# language when the text around it is natural, else as before.
						toEspeak(lang if base_key else language, text)
					elif self._readsLetters(key) and natural.naturalText.number_words(runLang) is None:
						for digits, piece in natural.digit_runs(text):
							if digits:
								toEspeak(lang, piece)
							else:
								toNatural(key, lang, piece)
					else:
						toNatural(key, lang, text)
			elif isinstance(item, IndexCommand):
				if current() == "natural":
					plan.parts[-1][1].append(("index", item.index))
				else:
					toEspeak(espeakLang[0] if espeak else language, item)
			elif isinstance(item, BreakCommand) and current() == "natural":
				plan.parts[-1][1].append(("break", item.time))
			else:
				toEspeak(espeakLang[0] if espeak else language, item)
		flushEspeak()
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
		player = getattr(self, "_player", None)
		if player is not None:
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

		if player is None:
			player = self._player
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
					self._speakNatural(part[0], part[1], stopped)
				except Exception:
					# One bad part must not swallow the rest of the utterance
					# or the done signal: fall back to each entry's SSML.
					log.error("eSpeak NG Advanced: a speech part failed; eSpeak reads instead", exc_info=True)
					if isinstance(part, list):
						for entry in part[1]:
							if entry[0] == "text" and str(entry[1]).strip() and not stopped():
								hold, player.hold = player.hold, True
								player.bypass_optimizer = False
								try:
									self._espeakSpeak(entry[2])
								except Exception:
									log.error("eSpeak NG Advanced: fallback speech failed", exc_info=True)
								finally:
									player.hold = hold
									player.bypass_optimizer = False
			if not stopped() and plan.parts and not isinstance(plan.parts[-1], str):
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

	def _speakNatural(self, key, entries, stopped):
		rate = _engine.getParameter(_engine.espeakRATE, 1)
		speed = max(0.3, rate / _ESPEAK_DEFAULT_WPM)
		pitch = self.pitch
		# NVDA's 40-50 (eSpeak's own range of defaults) keep the voice's own pitch.
		pitchFactor = 2 ** ((pitch - 40) / 100) if pitch < 40 else 2 ** ((pitch - 50) / 100) if pitch > 50 else 1.0
		volume = max(0, self.volume) / 100
		voiceSpeed = speed * (self._voiceSpeed.get(key) or getattr(self, "_naturalSpeed", 100)) / 100
		player = self._player.real
		outRate = player.samplesPerSec
		pauseScale = getattr(self, "_pauseScale", 100)
		failed = False
		for idx, (kind, value, *rest) in enumerate(entries):
			if stopped():
				return
			if kind == "index":
				try:
					player.feed(b"", onDone=lambda index=value: self._onIndex(index))
				except Exception:
					log.error("eSpeak NG Advanced: index callback failed", exc_info=True)
			elif kind == "break":
				try:
					player.feed(bytes(2 * int(outRate * value / 1000)))
				except Exception:
					log.error("eSpeak NG Advanced: break feed failed", exc_info=True)
			else:
				if not str(value).strip():
					continue
				fallback = rest[0]
				p_mult, r_mult, v_mult = rest[1] if len(rest) > 1 else (1.0, 1.0, 1.0)
				entrySpeed = max(0.25, voiceSpeed * r_mult)
				entryPitch = max(0.25, min(4.0, pitchFactor * p_mult))
				entryVolume = max(0.0, volume * v_mult)
				cont = (idx + 1 < len(entries) and entries[idx + 1][0] == "text"
					and bool(str(entries[idx + 1][1]).strip()))
				extra = (cont,) if (cont or pauseScale != 100) else ()
				kw = {"pause_scale": pauseScale} if pauseScale != 100 else {}
				if failed:
					# This voice already failed in this part: read the rest
					# with eSpeak instead of retrying it per entry.
					hold, self._player.hold = self._player.hold, True
					try:
						self._espeakSpeak(fallback)
					finally:
						self._player.hold = hold
					_engine.isSpeaking = True
					continue
				self._player.bypass_optimizer = True
				try:
					self._natural.speak(key, value, outRate, entrySpeed, entryPitch, entryVolume, player.feed, stopped,
						STYLES[self._style], self._speaker.get(key), *extra, **kw)
				except self._naturalModule.Stopped:
					return
				except Exception:
					if stopped():
						return
					failed = True
					log.error(f"Natural voice {key} failed; eSpeak reads instead", exc_info=True)
					self._failed[key] = time.monotonic()
					# eSpeak's own "done" would end the sequence here: hold it.
					hold, self._player.hold = self._player.hold, True
					self._player.bypass_optimizer = False
					try:
						self._espeakSpeak(fallback)
					finally:
						self._player.hold = hold
					_engine.isSpeaking = True
				finally:
					self._player.bypass_optimizer = False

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
		plan.parts.append([key, [("text", text, ssml)]])
		self._failed.pop(key, None)
		self._preparePlayerOptimizer([text])
		with _SSML_LOCK:
			_engine.speak(plan)

	def cancel(self):
		with _GEN_LOCK:
			self._generation += 1
		super().cancel()
		if getattr(self, "_natural", None) is not None:
			self._natural.stop()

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
		# The engine reloads the loaded dictionaries when this bit changes:
		# never with the speech thread inside a lookup (use-after-free).
		# Cancel first so the lock wait is bounded by one chunk render,
		# as Android's setValue does under its synthesis lock.
		self.cancel()
		with _SPEAK_LOCK:
			self._applyEspeakOptions()

	def _get_smoothHarmonics(self) -> bool:
		return self._smoothHarmonics

	def _set_smoothHarmonics(self, value: bool):
		if bool(value) == self._smoothHarmonics:
			return
		self._smoothHarmonics = bool(value)
		self.cancel()
		with _SPEAK_LOCK:
			self._applyEspeakOptions()

	def _get_pauseScale(self) -> int:
		return self._pauseScale

	def _set_pauseScale(self, value: int):
		val = max(50, min(100, int(value)))
		if val == self._pauseScale:
			return
		self._pauseScale = val
		# No _SPEAK_LOCK: the native setter only writes one int
		# (option_pause_scale); nothing is freed or reloaded, so taking the
		# lock here would only freeze this thread for a whole utterance.
		_engine.setParameter(_ESPEAK_PAUSE_SCALE, val, 0)

	def _get_audioOptimizer(self) -> str:
		return self._audioOptimizer

	def _set_audioOptimizer(self, value: str):
		self._audioOptimizer = value if value in AUDIO_OPTIMIZER_PROFILES else "off"

	def _get_availableAudioOptimizers(self) -> OrderedDict:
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

	@classmethod
	def check(cls):
		return os.path.isfile(_DLL_PATH) and os.path.isdir(
			os.path.join(_ADDON_DIR, "synthDrivers", "espeak-ng-data"),
		)
