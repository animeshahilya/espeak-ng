# eSpeak NG Advanced for NVDA: the natural voices settings panel.
# Copyright (C) 2026 animeshahilya
# This file is covered by the GNU General Public License version 2 or later.
# See the file COPYING.txt for more details.

"""NVDA settings -> Natural voices (eSpeak NG Advanced): switch natural voices
on, and per language download a voice, listen to it and choose it (or eSpeak NG).
Always listed (globalPlugins/espeakAdvanced.py); while another synthesizer speaks
it says how to get here. NVDA's built-in eSpeak NG is not affected.

Downloads run apart from the panel: closing NVDA's settings does not stop one,
and NVDA says when it has finished.
"""

import ctypes
import errno
import functools
import http.client
import re
import threading
import urllib.error
from collections import Counter

import addonHandler
import gui
import languageHandler
import ui
import wx
from gui import guiHelper
from gui.settingsDialogs import NVDASettingsDialog, SettingsPanel
from gui.nvdaControls import CustomCheckListBox
from logHandler import log

from . import NATURAL
from .naturalStore import ENGINES, is_for_long_reading

addonHandler.initTranslation()

_PRODUCT = "eSpeak NG Advanced"
_driver = None
_panel = None  # the panel on screen, if any
_download = None  # the download running, if any
_import_seq = 0  # bumped on unregister: completions from before it are stale


class _Download:
	def __init__(self, key, code):
		self.key, self.code = key, code
		self.update = _driver._store.is_installed(key)  # a newer copy of a voice already here
		self.cancel = threading.Event()
		self.percent = 0


def addPage():
	if NaturalVoicesPanel not in NVDASettingsDialog.categoryClasses:
		NVDASettingsDialog.categoryClasses.append(NaturalVoicesPanel)


def removePage():
	if NaturalVoicesPanel in NVDASettingsDialog.categoryClasses:
		NVDASettingsDialog.categoryClasses.remove(NaturalVoicesPanel)


def register(driver):
	global _driver
	_driver = driver


def unregister():
	global _driver, _import_seq
	_driver = None
	_import_seq += 1
	if _download is not None:
		_download.cancel.set()
	panel = _livePanel()
	if panel is not None:
		panel._listenGen += 1
		panel._importing = False
	_stopRecording()


# Words of voice names not simply capitalized; the app's list (PiperVoiceConfig.NAME_WORDS).
_NAME_WORDS = {w.lower(): w for w in (
	"MMS", "TTS", "KSS", "NST", "DFKI", "UPC", "BU", "MC", "HFC", "ISSAI", "VAIS1000", "CV30FD02",
	"MLS", "UPMC", "VCTK", "RDH", "LJSpeech", "ClArTTS",
)}
_NAME_WORDS.update({
	"graubuenden": "Graub\u00fcnden", "zuerich": "Z\u00fcrich", "female": "Woman", "male": "Man",
	"gwryw": "Man", "gogleddol": "North Wales",
})


def _voiceName(key):
	"""'Kitten Ananya' from 'hi_IN-kitten_ananya-medium', 'Tiny Voca Woman' from 'fr_FR-tiny_voca_f-medium'."""
	parts = key.split("-")

	def word(i, w):
		speaker = re.fullmatch(r"([fm])0*(\d*)", w) if i else None
		if speaker:
			return " ".join(filter(None, ("Woman" if speaker[1] == "f" else "Man", speaker[2])))
		return _NAME_WORDS.get(w) or w.capitalize()

	return " ".join(word(i, w) for i, w in enumerate((parts[1] if len(parts) > 2 else key).split("_")))


def _speakerName(name, number):
	"""A speaker's own name, "Man" for "M"; None for one that is only an id (Common Voice's have 128 digits), as in the app."""
	if not name or name == str(number) or len(name) > 32 or re.fullmatch("[0-9a-fA-F]{12,}", name):
		return None
	return {"f": "Woman", "m": "Man"}.get(name.lower()) or _voiceName(f"x-{name}-x")


def _languageName(code):
	if code == "ku":  # Windows calls it Central Kurdish, which is "ckb"
		# Translators: a language in the natural voices panel: Kurdish as spoken in Turkey (Kurmanji).
		return _("Kurdish (Kurmanji)")
	name = languageHandler.getLanguageDescription(code)
	if not name and _driver is not None:
		name = _driver._store.language_name(code)
	return name or code


def _byName(codes, name=_languageName):
	"""Language codes in the order Windows sorts their names: \u00c1rabe among the A's, not after Z."""
	compare = ctypes.windll.kernel32.CompareStringEx
	return sorted(codes, key=functools.cmp_to_key(
		lambda a, b: compare(None, 1, name(a), -1, name(b), -1, None, None, None) - 2))  # 1: ignore case


def _countries(keys):
	"""{voice: its country, in Windows' language} for the ones not from the country most of keys come from."""
	languages = {key: _driver._store.voices.get(key, {}).get("language") or {} for key in keys}
	regions = Counter(lang.get("region") for lang in languages.values() if lang.get("region"))
	if len(regions) < 2:
		return {}
	usual = max(regions, key=lambda r: (regions[r], r.lower() == languages[keys[0]].get("family")))
	found = {}
	for key, lang in languages.items():
		region = lang.get("region")
		if region and region != usual:
			name = ctypes.create_unicode_buffer(128)
			ctypes.windll.kernel32.GetLocaleInfoEx(f"{lang.get('family')}-{region}", 6, name, 128)  # 6: LOCALE_SLOCALIZEDCOUNTRYNAME
			found[key] = name.value or lang.get("country_english") or region
	return found


# Why files were not imported, in the app's words; {file}: a file name, {kind}, {model}: names.
_IMPORT_PROBLEMS = {
	"no_model": lambda: _("No voice model (.onnx file) in what you picked."),
	"only_config": lambda: _("This is only the voice's settings file. Pick its .onnx file together with it."),
	"no_config": lambda: _("{file} needs its settings file, {file}.json (or tokens.txt). Pick both files together."),
	"several": lambda: _("These files hold more than one voice, and it is not clear which files belong together. Import them one voice at a time."),
	"other_kind": lambda: _("{kind} voices can't be used here. Piper, Coqui VITS, MMS, Tiny Voca, Paradee, Kitten TTS 2 and Pocket TTS voices can."),
	"unsupported": lambda: _("This kind of voice is not supported. Piper, Coqui VITS, MMS, Tiny Voca, Paradee, Kitten TTS 2 and Pocket TTS voices are."),
	"kitten_voices": lambda: _("A Kitten voice needs its voices file (its name starts with voices_ and ends with .npz). Pick both files together."),
	"missing_file": lambda: _("The voice needs {file} beside its model. Pick both files together."),
	"pocket_other": lambda: _("This is not a voice for the Pocket model used here. Export it with Pocket TTS for the model {model}."),
}


def _checkInternet():
	# Translators: why a download failed.
	return _("Check your internet connection and try again.")


def _reason(error, otherwise):
	"""Why something failed, as a sentence for the user (the log has the error itself); otherwise: when nothing better is known."""
	if isinstance(error, naturalImport.Problem):
		return _IMPORT_PROBLEMS[error.code]().format(**error.names)
	while error is not None:
		if getattr(error, "errno", None) == errno.ENOSPC or getattr(error, "winerror", None) in (39, 112):
			# Translators: why a voice was not downloaded or imported.
			return _("There is not enough free space on the disk.")
		if isinstance(error, PermissionError):
			# Translators: why a voice was not downloaded, imported or deleted.
			return _("Windows did not allow a file to be changed. Restart NVDA and try again.")
		if isinstance(error, (urllib.error.URLError, ConnectionError, TimeoutError, http.client.HTTPException)) \
				and not isinstance(getattr(error, "reason", None), PermissionError):
			return _checkInternet()
		error = error.__cause__
	return otherwise


def _livePanel():
	"""The panel, unless NVDA's settings were closed (a destroyed wx window is false)."""
	return _panel if _panel else None


def _startDownload(key, code):
	global _download
	driver = _driver
	download = _download = _Download(key, code)
	store = driver._store
	size = max(1, round(store.download_bytes(key) / 1e6))
	# Translators: said when a natural voice download starts. {voice}: a voice name.
	ui.message(_(
		"Downloading {voice}, {size} MB. You can close NVDA's settings; NVDA says when it is ready.",
	).format(voice=_voiceName(key), size=size))

	def progress(name, done, total):
		percent = int(100 * done / total) if total else 0
		if percent != download.percent:
			download.percent = percent
			wx.CallAfter(_showProgress)

	def run():
		error = None
		try:
			store.install(key, progress, download.cancel)
		except Exception as e:
			if download.cancel.is_set():
				# Translators: reported when a natural voice download was cancelled.
				error = _("Download cancelled")
			else:
				log.error(f"Natural voice {key} download failed", exc_info=True)
				# Translators: reported when a natural voice download failed.
				error = _("{voice} did not download. {reason}").format(
					voice=_voiceName(key), reason=_reason(e, _checkInternet()))
		# The state change happens in _finishDownload, on the wx thread: this
		# worker must not assign/enable on a driver a synth switch may have
		# terminated between the install finishing and here.
		wx.CallAfter(_finishDownload, error, driver, download)

	threading.Thread(target=run, name="espeakAdvanced.download", daemon=True).start()
	_showProgress()


def _finishInstall(driver, download):
	"""After a download: a language without a voice gets this one, and natural voices go on."""
	key, code = download.key, download.code
	if _driver is driver:
		driver.voiceChanged(key)
	if download.update:  # it reads what it read before
		# Translators: reported when a newer version of a natural voice has downloaded.
		return _("{voice} updated").format(voice=_voiceName(key))
	if _driver is not driver:  # another synthesizer meanwhile: the voice is just kept
		# Translators: reported when a natural voice has downloaded.
		return _("{voice} downloaded").format(voice=_voiceName(key))
	if code not in driver.assigned():
		driver.assign(code, key)
	if driver.assigned().get(code) == key and not driver.naturalVoices:
		driver.naturalVoices = True
	if driver.assigned().get(code) == key:
		# Translators: reported when a natural voice has downloaded and now reads its language.
		return _("{voice} downloaded. It now reads {language}.").format(
			voice=_voiceName(key), language=_languageName(code))
	return _("{voice} downloaded").format(voice=_voiceName(key))


def _showProgress():
	panel = _livePanel()
	if panel and _download:
		# Translators: download progress in the natural voices panel.
		panel.status.SetLabel(_("Downloading {voice}: {percent}%").format(
			voice=_voiceName(_download.key), percent=_download.percent))
		panel.progress.SetValue(_download.percent)
	if panel and panel.progress.IsShown() != bool(_download):
		panel.progress.Show(bool(_download))
		panel._sendLayoutUpdatedEvent()


def _finishDownload(error, driver, download):
	global _download
	_download = None
	# wx thread: only now may the driver be touched, and only if it is still
	# the current synthesizer.
	message = error if error is not None else _finishInstall(driver, download)
	panel = _livePanel()
	if panel and _driver:
		_showProgress()
		panel._refresh()
		panel.status.SetLabel(message)
	ui.message(message)


def _deleteVoices(keys, key, remove, done, failed):
	"""Closes keys (the voice key, or every one when None) and runs remove, off the wx thread: a voice that is
	loading or speaking is waited for. Then the panel says how it went."""
	driver = _driver
	previous = {code: chosen for code, chosen in driver.assigned().items() if key in (None, chosen)}
	driver.unassign(previous)

	def finished(message, deleted):
		if deleted and _driver is driver:
			for gone in keys:
				driver.voiceChanged(gone)
		if not deleted and _driver is driver:
			for code, chosen in previous.items():
				if driver._store.is_installed(chosen):
					driver.assign(code, chosen)
		panel = _livePanel()
		if panel is not None:
			panel._refresh()
			panel._say(message)

	def work():
		try:
			driver._natural.unload_and_wait(key)
			remove()
			message, deleted = done, True
		except Exception as e:
			log.error("Deleting natural voices failed", exc_info=True)
			# Translators: why voices could not be deleted.
			message, deleted = f"{failed} " + _reason(e, _("Restart NVDA and try again.")), False
		wx.CallAfter(finished, message, deleted)

	threading.Thread(target=work, name="espeakAdvanced.delete", daemon=True).start()


def _needsDriver(handler):
	"""Buttons do nothing once another synthesizer took over while the panel was open."""
	@functools.wraps(handler)
	def wrapper(self, *args):
		if _driver is None:
			# Translators: said when the natural voices panel is used after switching synthesizer.
			ui.message(_("Choose {product} as the synthesizer to use its natural voices").format(product=_PRODUCT))
			return
		return handler(self, *args)
	return wrapper


# Speaking styles and voice speeds, worded as on Android. Functions: translated
# when the panel is built, after NVDA's language is set.
STYLE_LABELS = {
	# Translators: a speaking style of natural voices.
	"steady": lambda: _("Steady: even and clear, fewer glitches"),
	# Translators: a speaking style of natural voices (the default).
	"natural": lambda: _("Natural: as the voice was made"),
	# Translators: a speaking style of natural voices.
	"lively": lambda: _("Lively: more varied tone and rhythm"),
}
from . import SWITCHING_SENSITIVITIES, VOICE_SPEEDS as SPEEDS  # noqa: E402
from . import naturalImport  # noqa: E402
SPEED_LABELS = {
	# Translators: a natural voice's speed, compared with eSpeak NG at the same rate.
	60: lambda: _("Much slower than eSpeak"),
	# Translators: a natural voice's speed, compared with eSpeak NG at the same rate.
	75: lambda: _("Slower than eSpeak"),
	# Translators: a natural voice's speed, compared with eSpeak NG at the same rate.
	90: lambda: _("A little slower than eSpeak"),
	# Translators: a natural voice's speed, compared with eSpeak NG at the same rate (the default).
	100: lambda: _("Same as eSpeak"),
	# Translators: a natural voice's speed, compared with eSpeak NG at the same rate.
	110: lambda: _("A little faster than eSpeak"),
	# Translators: a natural voice's speed, compared with eSpeak NG at the same rate.
	125: lambda: _("Faster than eSpeak"),
	# Translators: a natural voice's speed, compared with eSpeak NG at the same rate.
	150: lambda: _("Much faster than eSpeak"),
}
SENSITIVITY_LABELS = {
	"words": lambda: _("Every word (default)"),
	"phrases": lambda: _("Phrases (2+ words)"),
	"sentences": lambda: _("Whole sentences"),
}
WHEN_MIXED_CHOICES = (
	("", lambda: _("Its usual voice")),
	("espeak", lambda: _("eSpeak")),
	("surrounding", lambda: _("The surrounding voice (no switch)")),
)
SCRIPT_CHOICES = (
	("latin", lambda: _("Latin script"), (("en-gb", "English (GB)"), ("en-in", "English (India)"), ("en-us", "English (US)"))),
	("hi", lambda: _("Devanagari"), (("hi", "Hindi"), ("mr", "Marathi"), ("ne", "Nepali"), ("kok", "Konkani"))),
	("bn", lambda: _("Bengali"), (("bn", "Bengali"), ("as", "Assamese"), ("bpy", "Bishnupriya Manipuri"), ("mni", "Manipuri"))),
	("ar", lambda: _("Arabic"), (("ar", "Arabic"), ("ur", "Urdu"), ("fa", "Persian"), ("ps", "Pashto"), ("sd", "Sindhi"), ("ckb", "Central Kurdish"), ("ug", "Uyghur"))),
	("cyr", lambda: _("Cyrillic"), (("ru", "Russian"), ("uk", "Ukrainian"), ("be", "Belarusian"), ("bg", "Bulgarian"), ("mk", "Macedonian"), ("sr", "Serbian"))),
	("el", lambda: _("Greek"), (("el", "Greek"), ("grc", "Ancient Greek"))),
	("zh", lambda: _("Han (Chinese)"), (("cmn", "Mandarin"), ("yue", "Cantonese"))),
	("eth", lambda: _("Ethiopic"), (("am", "Amharic"), ("ti", "Tigrinya"))),
)


def _group(parent, helper, label):
	"""A titled group: NVDA says its name on entering it. (the parent of its controls, their helper)"""
	sizer = wx.StaticBoxSizer(wx.VERTICAL, parent, label=label)
	box = sizer.GetStaticBox()
	group = guiHelper.BoxSizerHelper(box, sizer=sizer)
	helper.addItem(group)
	return box, group


class _MixedOptionsDialog(wx.Dialog):
	"""Mixed-language sensitivity, script overrides, and per-language handling."""

	def __init__(self, parent, lang_code):
		super().__init__(parent, title=_("Mixed-language options"))
		helper = guiHelper.BoxSizerHelper(self, orientation=wx.VERTICAL)
		self.sensitivity = helper.addLabeledControl(
			_("Switch language &for:"),
			wx.Choice,
			choices=[SENSITIVITY_LABELS[k]() for k in SWITCHING_SENSITIVITIES],
		)
		cur_sens = _driver.naturalOption("switchingSensitivity")
		self.sensitivity.SetSelection(
			SWITCHING_SENSITIVITIES.index(cur_sens) if cur_sens in SWITCHING_SENSITIVITIES else 0
		)
		self.detectLatin = helper.addItem(wx.CheckBox(
			# Translators: a checkbox in the mixed-language options: read phrases of these languages with their own voices.
			self, label=_("Spanish, French, German, Italian and Portuguese &phrases")))
		self.detectLatin.SetValue(_driver.naturalOption("detectLatin"))
		# Translators: a group in the mixed-language options: what reads one language's words inside other text.
		box, group = _group(self, helper, _("Words of one language inside other text"))
		self._languages = _byName(_driver._store.language_codes())
		self.language = group.addLabeledControl(
			# Translators: label of a language list.
			_("&Language:"), wx.Choice, choices=[_languageName(c) for c in self._languages])
		self.language.SetSelection(self._languages.index(lang_code) if lang_code in self._languages else 0)
		self.whenMixed = group.addLabeledControl(
			# Translators: what reads the words of the language chosen above when they are inside other text.
			_("Read its words &with:"), wx.Choice, choices=[label() for _value, label in WHEN_MIXED_CHOICES])
		self._mixed = _driver.naturalOption("whenMixed")  # a copy, saved with OK
		self.language.Bind(wx.EVT_CHOICE, lambda e: self._showLanguage())
		self.whenMixed.Bind(wx.EVT_CHOICE, self._onWhenMixed)
		self._showLanguage()
		# Translators: a group in the mixed-language options: the language each script is read in.
		box, group = _group(self, helper, _("Language for each script"))
		self._scripts = _driver.naturalOption("scriptLanguages")
		self._scriptCtrls = {}
		for sk, sk_label, opts in SCRIPT_CHOICES:
			choices = [_("eSpeak default")] + [
				languageHandler.getLanguageDescription(v.replace("-", "_")) or lbl for v, lbl in opts]
			ctrl = group.addLabeledControl(sk_label() + ":", wx.Choice, choices=choices)
			vals = [""] + [v for v, _lbl in opts]
			cur = self._scripts.get(sk, "")
			ctrl.SetSelection(vals.index(cur) if cur in vals else 0)
			self._scriptCtrls[sk] = (ctrl, vals)
		helper.addDialogDismissButtons(self.CreateButtonSizer(wx.OK | wx.CANCEL))
		self.SetSizerAndFit(helper.sizer)
		self.CenterOnParent()

	def _showLanguage(self):
		value = self._mixed.get(self._languages[self.language.GetSelection()], "")
		values = [v for v, _label in WHEN_MIXED_CHOICES]
		self.whenMixed.SetSelection(values.index(value) if value in values else 0)

	def _onWhenMixed(self, event):
		self._mixed[self._languages[self.language.GetSelection()]] = WHEN_MIXED_CHOICES[self.whenMixed.GetSelection()][0]

	def apply(self):
		_driver.setNaturalOption("switchingSensitivity", SWITCHING_SENSITIVITIES[self.sensitivity.GetSelection()])
		_driver.setNaturalOption("detectLatin", self.detectLatin.GetValue())
		saved = _driver.naturalOption("whenMixed")
		for code, value in self._mixed.items():
			if value != saved.get(code, ""):
				_driver.setNaturalOption("whenMixed", value or None, code)
		for sk, (ctrl, vals) in self._scriptCtrls.items():
			chosen = vals[ctrl.GetSelection()]
			if chosen != self._scripts.get(sk, ""):  # each change stops speech and reloads languages
				_driver.setNaturalOption("scriptLanguages", chosen or None, sk)


class _EnginesDialog(wx.Dialog):
	"""Which voice engines the voice list offers."""

	def __init__(self, parent):
		# Translators: title of a dialog opened from the natural voices panel.
		super().__init__(parent, title=_("Voice engines"))
		helper = guiHelper.BoxSizerHelper(self, orientation=wx.VERTICAL)
		text = helper.addItem(wx.StaticText(self, label=_(
			# Translators: help in the voice engines dialog. The names are voice engines.
			"Voices of an engine you turn off leave the voice list. Voices you already have keep "
			"speaking. Piper has the most languages. Tiny Voca and Paradee are quick and clear. "
			"Kitten and Pocket sound more expressive but start slower. Kokoro is for long reading, "
			"such as books: natural, but a big download and slower to start. Kale has studio voices "
			"with character, such as newsreaders and a film trailer narrator. SYSPIN and Rasa are for "
			"Indian languages.",
		)))
		text.Wrap(self.FromDIP(480))
		self.engines = helper.addLabeledControl(
			# Translators: label of the check list in the voice engines dialog.
			_("&Engines in the voice list:"), CustomCheckListBox, choices=list(ENGINES.values()),
		)
		hidden = _driver.naturalOption("hiddenEngines")
		self.engines.CheckedItems = [i for i, e in enumerate(ENGINES) if e not in hidden]
		self.engines.SetSelection(0)
		self.short = helper.addItem(wx.CheckBox(self, label=_(
			# Translators: a checkbox in the voice engines dialog.
			"&Short voice list: the five best voices and the ones you have, the rest under a button",
		)))
		self.short.SetValue(_driver.naturalOption("shortLists"))
		helper.addDialogDismissButtons(self.CreateButtonSizer(wx.OK | wx.CANCEL))
		self.SetSizerAndFit(helper.sizer)
		self.CenterOnParent()
		self.engines.SetFocus()

	def apply(self):
		checked = self.engines.CheckedItems
		_driver.setNaturalOption("hiddenEngines", [e for i, e in enumerate(ENGINES) if i not in checked])
		_driver.setNaturalOption("shortLists", self.short.GetValue())


def _setItems(control, labels):
	if control.GetItems() != labels:
		control.Set(labels)


class NaturalVoicesPanel(SettingsPanel):
	# Translators: a category in NVDA's settings.
	title = _("Natural voices ({product})").format(product=_PRODUCT)

	def makeSettings(self, settingsSizer):
		global _panel
		helper = guiHelper.BoxSizerHelper(self, sizer=settingsSizer)
		_panel = None
		self._needsSynth = _driver is None
		if self._needsSynth:
			# A text field, not a label: Tab reaches it. One line, as NVDA reads a line.
			helper.addItem(wx.TextCtrl(self, value=_(
				# Translators: all there is on the natural voices page while another synthesizer speaks.
				"First press NVDA+Control+S and choose {product}, then open this page again.",
			).format(product=_PRODUCT) if NATURAL else _(
				# Translators: all there is on the natural voices page in a 32-bit NVDA.
				"Natural voices need the 64-bit NVDA, version 2026.1 or newer.",
			), size=self.scaleSize((540, -1)), style=wx.TE_READONLY))
			return
		_panel = self
		store = _driver._store
		self.languages = _byName(store.language_codes())
		self.helpText = helper.addItem(wx.StaticText(self, label=_(
			# Translators: help at the top of the natural voices panel. {product}: eSpeak NG Advanced.
			"Natural voices sound human and work without internet once downloaded. They read the "
			"languages you choose them for; {product} reads the rest.",
		).format(product=_PRODUCT)))
		self.helpText.Wrap(self.scaleSize(540))
		self.enabled = helper.addItem(wx.CheckBox(self, label=_(
			# Translators: a checkbox in the natural voices panel.
			"&Read chosen languages with natural voices",
		)))
		self.enabled.SetValue(_driver.naturalVoices)
		self.enabled.Bind(wx.EVT_CHECKBOX, self._onEnabled)
		self._makeVoices(helper)
		self._makeReading(helper)
		self._makeManage(helper)
		self.download.Bind(wx.EVT_BUTTON, self._onDownload)
		self.importBtn.Bind(wx.EVT_BUTTON, self._onImport)
		self.mixedBtn.Bind(wx.EVT_BUTTON, self._onMixedOptions)
		self.enginesBtn.Bind(wx.EVT_BUTTON, self._onEngines)
		self.listen.Bind(wx.EVT_BUTTON, self._onListen)
		self.use.Bind(wx.EVT_BUTTON, self._onUse)
		self.espeak.Bind(wx.EVT_BUTTON, self._onEspeak)
		self.delete.Bind(wx.EVT_BUTTON, self._onDelete)
		self.deleteAll.Bind(wx.EVT_BUTTON, self._onDeleteAll)
		self.keys = []
		self._lastCode = None
		self._showMore = False
		self._listenGen = 0
		self._importing = False
		self.Bind(wx.EVT_WINDOW_DESTROY, self._onDestroy)
		self._refresh()
		_showProgress()

	def onPanelActivated(self):
		if self._needsSynth != (_driver is None):  # another synthesizer since, chosen on the Speech page
			self.settingsSizer.Clear(delete_windows=True)
			self.makeSettings(self.settingsSizer)
			self._sendLayoutUpdatedEvent()
		super().onPanelActivated()

	def _makeVoices(self, helper):
		"""Which voice reads a language, and everything about the selected voice."""
		# Translators: a group in the natural voices panel: the voices of one language.
		box, group = _group(self, helper, _("Voice for each language"))
		self.language = group.addLabeledControl(
			# Translators: label of a language list.
			_("&Language:"), wx.Choice, choices=[self._languageLabel(c) for c in self.languages],
		)
		default = languageHandler.getLanguage().split("_")[0]
		self.language.SetSelection(self.languages.index(default) if default in self.languages else 0)
		self.language.Bind(wx.EVT_CHOICE, lambda e: self._refresh())
		# Translators: label of the voice list in the natural voices panel.
		self.voices = group.addLabeledControl(_("&Voices:"), wx.ListBox, choices=[])
		self.voices.Bind(wx.EVT_LISTBOX, lambda e: self._update())
		self.more = group.addItem(wx.Button(box))
		self.more.Bind(wx.EVT_BUTTON, self._onMore)
		buttons = guiHelper.ButtonHelper(wx.HORIZONTAL)
		# Translators: a button in the natural voices panel: hear the selected voice.
		self.listen = buttons.addButton(box, label=_("Lis&ten"))
		# Translators: a button in the natural voices panel.
		self.download = buttons.addButton(box, label=_("&Download"))
		# Translators: a button in the natural voices panel: this voice reads the language.
		self.use = buttons.addButton(box, label=_("&Use for this language"))
		# Translators: a button in the natural voices panel: eSpeak NG Advanced reads the language.
		self.espeak = buttons.addButton(box, label=_("Read with &eSpeak NG"))
		# Translators: a button in the natural voices panel.
		self.delete = buttons.addButton(box, label=_("Delete vo&ice..."))
		group.addItem(buttons)
		self.speed = group.addLabeledControl(
			# Translators: label of the selected voice's own speed in the natural voices panel.
			_("Speed of this v&oice:"), wx.Choice,
			choices=[_("Same as natural voices speed")] + [SPEED_LABELS[v]() for v in SPEEDS],
		)
		self.speed.Bind(wx.EVT_CHOICE, self._onSpeed)
		self.speaker = group.addLabeledControl(
			# Translators: label of the speaker choice of a voice with several speakers.
			_("Spea&ker:"), wx.Choice, choices=[],
		)
		self.speaker.Bind(wx.EVT_CHOICE, self._onSpeaker)
		self.status = group.addItem(wx.StaticText(box, label=""))
		# NVDA beeps for it as for any progress bar, or as the user has set.
		self.progress = group.addItem(wx.Gauge(box, range=100))
		self.progress.Hide()

	def _makeReading(self, helper):
		"""How every natural voice reads."""
		# Translators: a group in the natural voices panel: settings of all natural voices.
		box, group = _group(self, helper, _("How natural voices read"))
		self.globalSpeed = group.addLabeledControl(
			# Translators: global natural voice speed relative to eSpeak.
			_("Natural voices s&peed:"), wx.Choice, choices=[SPEED_LABELS[v]() for v in SPEEDS],
		)
		speed = _driver.naturalOption("naturalSpeed")
		self.globalSpeed.SetSelection(SPEEDS.index(speed if speed in SPEEDS else 100))
		self.globalSpeed.Bind(wx.EVT_CHOICE, self._onGlobalSpeed)
		self.styleKeys = list(STYLE_LABELS)
		self.style = group.addLabeledControl(
			# Translators: label of the speaking style choice in the natural voices panel.
			_("Speaking st&yle:"), wx.Choice, choices=[STYLE_LABELS[k]() for k in self.styleKeys],
		)
		style = _driver.naturalOption("style")
		self.style.SetSelection(self.styleKeys.index(style if style in self.styleKeys else "natural"))
		self.style.Bind(wx.EVT_CHOICE, self._onStyle)
		self.fuller = group.addItem(wx.CheckBox(box, label=_(
			# Translators: a checkbox in the natural voices panel: balances each voice's tone
			# and brings out its soft sounds; off is the sound the voice was made with.
			"Fuller voice sound",
		)))
		self.fuller.SetValue(_driver.naturalOption("fullerSound"))
		self.fuller.Bind(wx.EVT_CHECKBOX, self._onFuller)
		self.charEspeak = group.addItem(wx.CheckBox(box, label=_(
			# Translators: a checkbox matching Android's espeak_for_characters setting.
			"Keep si&ngle letters on eSpeak",
		)))
		self.charEspeak.SetValue(_driver.naturalOption("espeakForCharacters"))
		self.charEspeak.Bind(wx.EVT_CHECKBOX, self._onCharEspeak)
		self.only = group.addItem(wx.CheckBox(box, label=_(
			# Translators: a checkbox in the natural voices panel.
			"Natural voices only (eSpeak o&ff; it still reads languages with no natural voice)",
		)))
		self.only.Bind(wx.EVT_CHECKBOX, self._onOnly)
		self.switch = group.addItem(wx.CheckBox(box, label=_(
			# Translators: a checkbox in the natural voices panel: words in another
			# language (another script) go to that language's natural voice.
			"&Switch natural voices for words in other languages",
		)))
		self.switch.SetValue(_driver.naturalOption("switchLanguages"))
		self.switch.Bind(wx.EVT_CHECKBOX, self._onSwitch)
		# Translators: open mixed-language switching & script options dialog.
		self.mixedBtn = group.addItem(wx.Button(box, label=_("Mi&xed-language options...")))

	def _makeManage(self, helper):
		"""The voices on this computer, whatever their language."""
		# Translators: a group in the natural voices panel: updating, importing and deleting voices.
		box, group = _group(self, helper, _("Manage voices"))
		self.updateVoices = group.addItem(wx.CheckBox(box, label=_(
			# Translators: a checkbox in the natural voices panel: when a new version of
			# the add-on has a better copy of a voice, download it without asking.
			"Update do&wnloaded voices automatically",
		)))
		self.updateVoices.SetValue(_driver.naturalOption("updateVoices"))
		self.updateVoices.Bind(wx.EVT_CHECKBOX, self._onUpdateVoices)
		self.quick = group.addItem(wx.CheckBox(box, label=_(
			# Translators: a checkbox in the natural voices panel. Tiny Voca and Tiny Vanya are voice names.
			"Make &big Tiny Voca and Tiny Vanya voices start sooner (takes about 100 MB more memory each)",
		)))
		self.quick.SetValue(_driver.naturalOption("quickBigVoices"))
		self.quick.Bind(wx.EVT_CHECKBOX, self._onQuick)
		buttons = guiHelper.ButtonHelper(wx.HORIZONTAL)
		# Translators: a button in the natural voices panel to import local voice files.
		self.importBtn = buttons.addButton(box, label=_("I&mport voices..."))
		# Translators: a button in the natural voices panel: which voice engines the list offers.
		self.enginesBtn = buttons.addButton(box, label=_("Voice en&gines..."))
		# Translators: a button in the natural voices panel.
		self.deleteAll = buttons.addButton(box, label=_("Delete all voices..."))
		group.addItem(buttons)

	def _onDestroy(self, event):
		if event.GetEventObject() is self:
			self._listenGen += 1
			_stopRecording()
		event.Skip()

	def _languageLabel(self, code):
		key = _driver.assigned().get(code)
		# Translators: a language in the natural voices panel and the natural voice that reads it.
		return _("{language}: {voice}").format(language=_languageName(code), voice=_voiceName(key)) if key else _languageName(code)

	def _code(self):
		return self.languages[self.language.GetSelection()]

	def _key(self):
		i = self.voices.GetSelection()
		return self.keys[i] if 0 <= i < len(self.keys) else None

	def _refresh(self):
		store = _driver._store
		code = self._code()
		self.languages = _byName(store.language_codes())
		if code not in self.languages and self.languages:
			code = self.languages[0]
		chosen = _driver.assigned().get(code)
		hidden = _driver.naturalOption("hiddenEngines")
		rec = store.recommended(code, hidden)
		self.outdated = store.outdated()
		selected, place = self._key(), self.voices.GetSelection()
		if code != self._lastCode:
			self._showMore = False
		offered = store.offered(code, hidden)
		short = offered
		if _driver.naturalOption("shortLists"):
			short = store.short_list(offered, (languageHandler.getLanguage().split("_") + [None])[1])
		self._shortCount = len(short)
		rest = [k for k in offered if k not in short]
		self.keys = short + rest if self._showMore else short
		self.more.Enable(bool(rest))
		self.more.SetLabel(
			# Translators: a button in the natural voices panel, after the list was made longer.
			_("S&how fewer voices") if self._showMore and rest
			# Translators: a button in the natural voices panel: the list shows only the best voices.
			else _("S&how {count} more voices").format(count=len(rest)) if rest
			# Translators: a button in the natural voices panel, off while every voice is listed.
			else _("S&how more voices"))
		labels = []
		countries = _countries(offered)
		for key in self.keys:
			notes = []
			if key == rec:
				# Translators: the voice that reads a language best, in the natural voices panel.
				notes.append(_("recommended"))
			if key.endswith("-high"):
				# Translators: a voice with a bigger, better sounding model, in the natural voices panel.
				notes.append(_("enhanced"))
			if is_for_long_reading(key):
				# Translators: a voice that suits books, in the natural voices panel.
				notes.append(_("good for long reading"))
			if key == chosen:
				# Translators: the voice chosen for a language, in the natural voices panel.
				notes.append(_("in use"))
			if _download and _download.key == key:
				# Translators: a voice being downloaded, in the natural voices panel.
				notes.append(_("downloading"))
			elif key in self.outdated:
				# Translators: a downloaded voice with a newer version, in the natural voices panel.
				notes.append(_("update available"))
			elif store.is_installed(key):
				# Translators: a downloaded voice, in the natural voices panel.
				notes.append(_("downloaded"))
			else:
				# Translators: how much a voice download is, in the natural voices panel.
				notes.append(_("{size} MB").format(size=max(1, round(store.download_bytes(key) / 1e6))))
			name = ", ".join(filter(None, (_voiceName(key), countries.get(key))))
			labels.append(f"{name} ({', '.join(notes)})")
		missing = len(store.voice_keys(code)) - len(offered)
		if missing and (self._showMore or not rest):
			self.keys.append(None)  # a line of text, no voice: every button is off on it
			# Translators: last line of the voice list. {count}: how many voices are not listed.
			labels.append(_("Not listed, from voice engines you turned off: {count}").format(count=missing))
		_setItems(self.voices, labels)
		if self.keys:
			if code != self._lastCode:
				target = self.keys.index(chosen) if chosen in self.keys else 0
				self._lastCode = code
			else:
				# A deleted voice can leave the short list: stay at its place.
				target = self.keys.index(selected) if selected in self.keys else max(0, min(place, len(self.keys) - 1))
			self.voices.SetSelection(target)
		if self.languages:
			_setItems(self.language, [self._languageLabel(c) for c in self.languages])
			self.language.SetSelection(self.languages.index(code) if code in self.languages else 0)
		self.enabled.SetValue(_driver.naturalVoices)
		self.only.SetValue(_driver.naturalOption("naturalOnly") and _driver.naturalOnlyAllowed())
		self._update()

	def _update(self):
		key = self._key()
		installed = bool(key) and _driver._store.is_installed(key)
		ours = bool(_download) and _download.key == key
		entry = _driver._store.voices.get(key, {}) if key else {}
		update = key in self.outdated
		can_download = bool(entry.get("files")) and (update or not installed)
		busy = bool(_download) or getattr(self, "_importing", False)
		self.download.Enable(bool(key) and (ours or (can_download and not busy)))
		self.download.SetLabel(
			# Translators: the Download button while that voice downloads.
			_("Cancel &download") if ours
			# Translators: the Download button when the selected voice has a newer version.
			else _("Up&date") if update else _("&Download"))
		self.importBtn.Enable(not busy)
		has_sample = bool(key) and bool(entry.get("sample_url"))
		self.listen.Enable(installed or has_sample)
		self.use.Enable(installed and _driver.assigned().get(self._code()) != key)
		# The store is busy while a download or an import runs.
		self.delete.Enable(installed and not busy)
		self.espeak.Enable(self._code() in _driver.assigned())
		self.deleteAll.Enable(bool(_driver._store.installed()) and not busy)
		own_spd = _driver.naturalOption("voiceSpeed").get(key) if key else None
		self.speed.SetSelection((SPEEDS.index(own_spd) + 1) if own_spd in SPEEDS else 0)
		self.speed.Enable(installed)
		self.speakerIds = []
		labels = []
		config = None
		if installed:
			try:
				config = _driver._naturalModule.Config(key, _driver._store.config_path(key))
			except Exception:
				config = None  # unreadable config: no speaker list, voice still listed
			if config is not None and config.num_speakers > 1:
				self.speakerIds = list(range(config.num_speakers))
				for i in self.speakerIds:
					name = _speakerName(config.speaker_names.get(i), i)
					labels.append(
						# Translators: a speaker of a voice with several speakers, and its name.
						_("Speaker {number} ({name})").format(number=i + 1, name=name) if name
						# Translators: a speaker of a voice with several speakers.
						else _("Speaker {number}").format(number=i + 1))
				chosen = _driver.naturalOption("speaker").get(key, config.default_speaker)
		self.speaker.Set(labels)
		if self.speakerIds:
			self.speaker.SetSelection(chosen if 0 <= chosen < len(self.speakerIds) else 0)
		self.speaker.Enable(bool(self.speakerIds))
		focus = self.FindFocus()
		if focus in (self.download, self.use, self.espeak, self.delete, self.deleteAll, self.importBtn) and not focus.IsEnabled():
			self.voices.SetFocus()  # keys do nothing on a button that was just turned off

	def _say(self, text):
		self.status.SetLabel(text)
		ui.message(text)

	@_needsDriver
	def _onEnabled(self, event):
		_driver.naturalVoices = self.enabled.GetValue()

	@_needsDriver
	def _onOnly(self, event):
		if self.only.GetValue() and not _driver.naturalOnlyAllowed():
			self.only.SetValue(False)
			# Not greyed out: Tab would skip it and nobody would hear why.
			# Translators: said when eSpeak cannot be turned off. {language}: a language name.
			gui.messageBox(_(
				"eSpeak is your default voice, so it cannot be turned off. "
				"Download and choose a natural voice for {language} first.",
			).format(language=_languageName(_driver._naturalModule.family(_driver._language))),
				# Translators: title of a message box.
				_("Natural voices only"), wx.OK | wx.ICON_INFORMATION, self)
			return
		_driver.setNaturalOption("naturalOnly", self.only.GetValue())

	@_needsDriver
	def _onSwitch(self, event):
		_driver.setNaturalOption("switchLanguages", self.switch.GetValue())

	@_needsDriver
	def _onCharEspeak(self, event):
		_driver.setNaturalOption("espeakForCharacters", self.charEspeak.GetValue())

	@_needsDriver
	def _onFuller(self, event):
		_driver.setNaturalOption("fullerSound", self.fuller.GetValue())

	@_needsDriver
	def _onUpdateVoices(self, event):
		_driver.setUpdateVoices(self.updateVoices.GetValue())

	@_needsDriver
	def _onQuick(self, event):
		_driver.setNaturalOption("quickBigVoices", self.quick.GetValue())

	@_needsDriver
	def _onGlobalSpeed(self, event):
		_driver.setNaturalOption("naturalSpeed", SPEEDS[self.globalSpeed.GetSelection()])

	@_needsDriver
	def _onStyle(self, event):
		_driver.setNaturalOption("style", self.styleKeys[self.style.GetSelection()])

	@_needsDriver
	def _onSpeed(self, event):
		idx = self.speed.GetSelection()
		_driver.setNaturalOption("voiceSpeed", None if idx <= 0 else SPEEDS[idx - 1], self._key())

	@_needsDriver
	def _onImport(self, event):
		dlg = wx.FileDialog(
			self,
			# Translators: title of the file dialog that imports a natural voice.
			message=_("Import voices: archives, or .onnx files together with their other files"),
			# Translators: file types in the dialog that imports a natural voice (keep the parts after |).
			wildcard=_("Voice files|*.onnx;*.json;*.npz;*.bin;*.txt;*.dic;*.safetensors;*.zip;*.tar;*.bz2;*.gz;*.tgz|All files|*.*"),
			style=wx.FD_OPEN | wx.FD_MULTIPLE | wx.FD_FILE_MUST_EXIST,
		)
		try:
			if dlg.ShowModal() != wx.ID_OK:
				return
			paths = dlg.GetPaths()
		finally:
			dlg.Destroy()
		self._importVoice(paths)

	def _importVoice(self, paths, language=None):
		"""Import in the background; asks for the language when the files do not say it."""
		if _driver is None:  # the synthesizer changed while a dialog was open
			return
		store = _driver._store
		driver = _driver
		seq = _import_seq
		self._importing = True
		self._update()

		# Translators: why a voice file was not imported.
		damaged = _("The file may be damaged, incomplete or too large.")

		def failed(message):
			self._importing = False
			panel = _livePanel()
			if panel is not None and _driver is not None:
				panel._update()
			ui.message(message)

		def work():
			try:
				imported, errors = store.import_voices(paths, language)
				# Translators: one of several imported voice files failed. {reason}: a sentence.
				failures = " ".join(_("{file} was not imported. {reason}").format(file=name, reason=_reason(e, damaged))
					for name, e in errors)
				if len(errors) == 1 and not imported:
					raise errors[0][1]
				for name, e in errors:
					log.error(f"{name} was not imported", exc_info=e)
				if not imported:
					wx.CallAfter(failed, failures)
					return
				families = [((store.voices.get(key, {}).get("language") or {}).get("family", ""), key) for key, cfg in imported]
				fam = families[0][0]
				def done():
					self._importing = False
					panel_msg = _("{voice} imported").format(voice=", ".join(_voiceName(key) for key, cfg in imported))
					if any(cfg.get("phoneme_type") == "tiny_voca" for key, cfg in imported):
						# Translators: follows "voice imported" for a tiny-voca voice.
						panel_msg += ". " + _("Voices of this kind can say some words wrong, because each maker writes sounds differently.")
					if failures:
						panel_msg += (" " if panel_msg.endswith((".", "\u0964")) else ". ") + failures
					if _driver is not driver or seq != _import_seq:
						# The synthesizer changed meanwhile: the voice is
						# kept on disk, but this driver must not be touched.
						ui.message(panel_msg)
						return
					for family, key in families:
						if family and family not in driver.assigned():
							driver.assign(family, key)
					if not driver.naturalVoices:
						driver.naturalVoices = True
					panel = _livePanel()
					if panel:
						if fam and fam in panel.languages or fam in store.languages:
							panel.languages = _byName(store.language_codes())
							if fam in panel.languages:
								panel.language.Set([panel._languageLabel(c) for c in panel.languages])
								panel.language.SetSelection(panel.languages.index(fam))
						panel._refresh()
						panel._say(panel_msg)
					else:
						ui.message(panel_msg)
				wx.CallAfter(done)
			except naturalImport.LanguageNeeded:
				names = store.import_languages()
				def ask():
					self._importing = False
					if _driver is not driver or seq != _import_seq:
						return
					# Not self: the settings may have been closed, or opened again, meanwhile.
					panel = _livePanel()
					if panel is None:
						# Translators: reported when an imported voice's language must be asked, but NVDA's settings were closed.
						ui.message(_("The voice was not imported: its files do not say its language. "
							"Import it again and keep NVDA's settings open to choose it."))
						return
					panel._update()
					def name(code):
						return _("Kurdish (Kurmanji)") if code == "ku" else languageHandler.getLanguageDescription(code) or names[code]
					codes = _byName(names, name)
					choice = wx.SingleChoiceDialog(
						panel,
						# Translators: asked when an imported voice's files do not say its language.
						_("Which language does this voice speak?"),
						# Translators: title of the dialog that asks an imported voice's language.
						_("Import voice"),
						[name(c) for c in codes],
					)
					try:
						chosen = codes[choice.GetSelection()] if choice.ShowModal() == wx.ID_OK else None
					finally:
						choice.Destroy()
					if chosen and panel and _driver is driver:
						panel._importVoice(paths, chosen)
				wx.CallAfter(ask)
			except Exception as e:
				log.error("Import natural voice failed", exc_info=True)
				# Translators: reported when a voice was not imported. {reason}: a sentence.
				wx.CallAfter(failed, _("Could not import the voice. {reason}").format(reason=_reason(e, damaged)))

		threading.Thread(target=work, name="espeakAdvanced.import", daemon=True).start()

	@_needsDriver
	def _onMixedOptions(self, event):
		dlg = _MixedOptionsDialog(self, self._code())
		try:
			if dlg.ShowModal() == wx.ID_OK:
				dlg.apply()
				self._refresh()
		finally:
			dlg.Destroy()

	@_needsDriver
	def _onMore(self, event):
		self._showMore = not self._showMore
		self._refresh()
		if self._showMore:
			self.voices.SetSelection(self._shortCount)  # the first voice that was not listed
			self._update()
		self.voices.SetFocus()

	@_needsDriver
	def _onEngines(self, event):
		dlg = _EnginesDialog(self)
		try:
			if dlg.ShowModal() == wx.ID_OK:
				dlg.apply()
				self._lastCode = None  # a shorter list: back to the voice in use
				self._refresh()
		finally:
			dlg.Destroy()

	@_needsDriver
	def _onSpeaker(self, event):
		i = self.speaker.GetSelection()
		if 0 <= i < len(self.speakerIds):
			_driver.setNaturalOption("speaker", self.speakerIds[i], self._key())

	@_needsDriver
	def _onDownload(self, event):
		if _download is not None:
			_download.cancel.set()
			return
		_startDownload(self._key(), self._code())
		self._refresh()

	@_needsDriver
	def _onListen(self, event):
		"""A downloaded voice reads a sample now; any other plays its recording, as on Android."""
		key, code = self._key(), self._code()
		store = _driver._store
		self._listenGen += 1
		gen = self._listenGen
		_stopRecording()
		if store.is_installed(key):
			_driver.preview(key, code, store.samples.get(code) or _languageName(code))
			return
		import speech

		speech.cancelSpeech()
		waiting = [True]

		def stillWaiting():
			if waiting:
				# Translators: said when the recording of a natural voice takes a moment to download.
				ui.message(_("Getting the sample"))

		def deliver(cb):
			if not self or self.IsBeingDeleted() or self._listenGen != gen:
				return
			cb()

		wx.CallLater(1500, deliver, stillWaiting)

		def fetch():
			try:
				path = store.sample(key)
				waiting.clear()
				if path:
					wx.CallAfter(deliver, lambda: _playRecording(path))
			except Exception as e:
				waiting.clear()
				log.error(f"Sample of {key} failed", exc_info=True)
				# Translators: reported when a natural voice's sample cannot be played.
				message = _("Could not play the sample.") + " " + _reason(e, _checkInternet())
				wx.CallAfter(deliver, lambda: ui.message(message))

		threading.Thread(target=fetch, name="espeakAdvanced.sample", daemon=True).start()

	@_needsDriver
	def _onUse(self, event):
		self._assign(self._key())

	@_needsDriver
	def _onEspeak(self, event):
		self._assign(None)

	def _assign(self, key):
		code = self._code()
		_driver.assign(code, key)
		if key and not _driver.naturalVoices:
			_driver.naturalVoices = True
		self._refresh()
		self._say(_(
			# Translators: reported when a natural voice will read a language.
			"{voice} reads {language}",
		).format(voice=_voiceName(key), language=_languageName(code)) if key else _(
			# Translators: reported when eSpeak NG Advanced will read a language again.
			"eSpeak NG reads {language}",
		).format(language=_languageName(code)))

	@_needsDriver
	def _onDelete(self, event):
		self._listenGen += 1
		_stopRecording()
		key = self._key()
		if _driver._natural.speaking(key):
			gui.messageBox(
				# Translators: asked to delete the voice that is speaking right now.
				_("That voice is speaking right now. Stop speech and try again."),
				# Translators: title of the busy-voice message.
				_("Delete voice"),
				wx.OK | wx.ICON_EXCLAMATION,
				self,
			)
			return
		if gui.messageBox(
			# Translators: asked before deleting a natural voice.
			_("Delete {voice}?").format(voice=_voiceName(key)),
			# Translators: title of the question before deleting a natural voice.
			_("Delete voice"), wx.YES_NO | wx.ICON_QUESTION, self,
		) != wx.YES or _driver is None:
			return
		store = _driver._store
		_deleteVoices(
			[key], key,
			lambda: store.remove(key),
			# Translators: reported when a natural voice was deleted.
			_("{voice} deleted").format(voice=_voiceName(key)),
			_("The voice could not be deleted."),
		)

	@_needsDriver
	def _onDeleteAll(self, event):
		if _driver._natural.speaking():
			gui.messageBox(
				# Translators: asked to delete every voice while one is speaking.
				_("A natural voice is speaking right now. Stop speech and try again."),
				# Translators: title of the question before deleting every natural voice.
				_("Delete all voices"),
				wx.OK | wx.ICON_EXCLAMATION,
				self,
			)
			return
		store = _driver._store
		installed = store.installed()
		mb = round(_totalInstalledBytes(store, installed) / 1e6)
		if gui.messageBox(
			# Translators: asked before deleting every natural voice.
			_("Delete all {count} natural voices ({size} MB)? eSpeak NG Advanced reads every language again.").format(
				count=len(installed), size=mb),
			# Translators: title of the question before deleting every natural voice.
			_("Delete all voices"),
			wx.YES_NO | wx.NO_DEFAULT | wx.ICON_WARNING,
			self,
		) != wx.YES:
			return
		self._listenGen += 1
		_stopRecording()
		_deleteVoices(
			installed, None,
			store.remove_all,
			# Translators: reported when every natural voice was deleted.
			_("All natural voices deleted"),
			_("The voices could not be deleted."),
		)

	def onSave(self):
		pass


# Recordings play through Windows (MCI), on NVDA's main thread, one at a time.
_RECORDING = "espeakAdvancedSample"


def _mci(command):
	error = ctypes.windll.winmm.mciSendStringW(command, None, 0, None)
	if error:
		text = ctypes.create_unicode_buffer(256)
		ctypes.windll.winmm.mciGetErrorStringW(error, text, 256)
		raise OSError(text.value or f"MCI error {error}")


_RECORDING_GEN = [0]


def _playRecording(path):
	_stopRecording()
	_RECORDING_GEN[0] += 1
	gen = _RECORDING_GEN[0]
	opened = False
	try:
		_mci(f'open "{path}" type mpegvideo alias {_RECORDING}')
		opened = True
		_mci(f"play {_RECORDING}")
	except OSError as e:
		# Close the alias if open got that far, or the sample file stays
		# locked by MCI and can neither be replaced nor deleted.
		if opened:
			ctypes.windll.winmm.mciSendStringW(f"close {_RECORDING}", None, 0, None)
		log.error(f"Sample {path} did not play: {e}")
		# A sample that cannot play is a bad cache entry: drop it so the
		# next Listen fetches a fresh copy.
		try:
			import os
			os.remove(path)
		except OSError:
			pass
		ui.message(_("Could not play the sample."))
		return
	# Close after playback ends (its length, queried from MCI), or the
	# alias and the file handle stay open until the next Listen.
	try:
		buf = ctypes.create_unicode_buffer(64)
		length_ms = 0
		if ctypes.windll.winmm.mciSendStringW(f"length {_RECORDING}", buf, 64, None) == 0:
			length_ms = int(buf.value or 0)
	except Exception:
		length_ms = 0
	delay = min(length_ms + 500, 600_000) if length_ms > 0 else 120_000

	def _auto_close():
		if _RECORDING_GEN[0] == gen:
			_stopRecording()
	# On this thread: MCI closes a device only for the thread that opened it.
	wx.CallLater(delay, _auto_close)


def _stopRecording():
	_RECORDING_GEN[0] += 1
	ctypes.windll.winmm.mciSendStringW(f"close {_RECORDING}", None, 0, None)


def _totalInstalledBytes(store, keys):
	"""Unique byte footprint across keys (deduplicating shared files and including companions)."""
	seen = {}
	for key in keys:
		entry = store.voices.get(key)
		if not entry:
			continue
		for info in list(entry.get("files", {}).values()) + list(entry.get("extra_files", {}).values()):
			md5 = info.get("md5_digest")
			if md5:
				seen.setdefault(md5, info.get("size_bytes", 0))
		# Companions the installed config names (Pocket's decoder/tokenizer,
		# Kitten's style) may not be in the catalog entry's extra_files.
		try:
			import json as _json
			with open(store.config_path(key), encoding="utf-8") as f:
				cfg = _json.load(f)
		except Exception:
			cfg = {}
		if isinstance(cfg, dict):
			for info in naturalImport.companions(cfg).values():
				if isinstance(info, dict):
					md5 = info.get("md5_digest")
					if md5:
						seen.setdefault(md5, info.get("size_bytes", 0))
	return sum(seen.values())
