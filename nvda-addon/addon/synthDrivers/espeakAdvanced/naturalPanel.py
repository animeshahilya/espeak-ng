# eSpeak NG Advanced for NVDA: the natural voices settings panel.
# Copyright (C) 2026 animeshahilya
# This file is covered by the GNU General Public License version 2 or later.
# See the file COPYING.txt for more details.

"""NVDA settings -> Natural voices (eSpeak NG Advanced): switch natural voices
on, and per language download a voice, listen to it and choose it (or eSpeak NG).
Listed while eSpeak NG Advanced is the synthesizer; NVDA's built-in eSpeak NG
is not affected.

Downloads run apart from the panel: closing NVDA's settings does not stop one,
and NVDA says when it has finished.
"""

import ctypes
import functools
import threading

import addonHandler
import gui
import languageHandler
import ui
import wx
from gui import guiHelper
from gui.settingsDialogs import NVDASettingsDialog, SettingsPanel
from logHandler import log

addonHandler.initTranslation()

_PRODUCT = "eSpeak NG Advanced"
_driver = None
_panel = None  # the panel on screen, if any
_download = None  # the download running, if any


class _Download:
	def __init__(self, key, code):
		self.key, self.code = key, code
		self.cancel = threading.Event()
		self.percent = 0


def register(driver):
	global _driver
	_driver = driver
	if NaturalVoicesPanel not in NVDASettingsDialog.categoryClasses:
		NVDASettingsDialog.categoryClasses.append(NaturalVoicesPanel)


def unregister():
	global _driver
	_driver = None
	_stopRecording()
	if NaturalVoicesPanel in NVDASettingsDialog.categoryClasses:
		NVDASettingsDialog.categoryClasses.remove(NaturalVoicesPanel)


def _voiceName(key):
	"""'Kitten Ananya' from 'hi_IN-kitten_ananya-medium'."""
	parts = key.split("-")
	return " ".join(w.capitalize() for w in (parts[1] if len(parts) > 2 else key).split("_"))


def _languageName(code):
	name = languageHandler.getLanguageDescription(code)
	if not name and _driver is not None:
		name = _driver._store.language_name(code)
	return name or code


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
		if percent // 10 != download.percent // 10:
			download.percent = percent
			wx.CallAfter(_showProgress)

	def run():
		try:
			store.install(key, progress, download.cancel)
			message = _finishInstall(driver, key, code)
		except Exception as e:
			if download.cancel.is_set():
				# Translators: reported when a natural voice download was cancelled.
				message = _("Download cancelled")
			else:
				log.error(f"Natural voice {key} download failed", exc_info=True)
				# Translators: reported when a natural voice download failed.
				message = _("{voice} did not download: {error}").format(voice=_voiceName(key), error=e)
		wx.CallAfter(_finishDownload, message)

	threading.Thread(target=run, name="espeakAdvanced.download", daemon=True).start()
	_showProgress()


def _finishInstall(driver, key, code):
	"""After a download: a language without a voice gets this one, and natural voices go on."""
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


def _finishDownload(message):
	global _download
	_download = None
	panel = _livePanel()
	if panel and _driver:
		panel._refresh()
		panel.status.SetLabel(message)
	ui.message(message)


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
	("", lambda: _("Default switching")),
	("espeak", lambda: _("Always eSpeak NG")),
	("surrounding", lambda: _("Keep surrounding natural voice")),
)
SCRIPT_CHOICES = (
	("latin", lambda: _("Latin script"), (("en-gb", "English (GB)"), ("en-in", "English (India)"), ("en-us", "English (US)"))),
	("hi", lambda: _("Devanagari"), (("hi", "Hindi"), ("mr", "Marathi"), ("ne", "Nepali"), ("kok", "Konkani"))),
	("bn", lambda: _("Bengali"), (("bn", "Bengali"), ("as", "Assamese"), ("bpy", "Bishnupriya Manipuri"))),
	("ar", lambda: _("Arabic"), (("ar", "Arabic"), ("ur", "Urdu"), ("fa", "Persian"), ("ps", "Pashto"), ("sd", "Sindhi"), ("ckb", "Central Kurdish"), ("ug", "Uyghur"))),
	("cyr", lambda: _("Cyrillic"), (("ru", "Russian"), ("uk", "Ukrainian"), ("be", "Belarusian"), ("bg", "Bulgarian"), ("mk", "Macedonian"), ("sr", "Serbian"))),
	("el", lambda: _("Greek"), (("el", "Greek"), ("grc", "Ancient Greek"))),
	("zh", lambda: _("Han (Chinese)"), (("cmn", "Mandarin"), ("yue", "Cantonese"))),
	("eth", lambda: _("Ethiopic"), (("am", "Amharic"), ("ti", "Tigrinya"))),
)


class _MixedOptionsDialog(wx.Dialog):
	"""Mixed-language sensitivity, script overrides, and per-language handling."""

	def __init__(self, parent, lang_code):
		super().__init__(parent, title=_("Mixed-language options"))
		self._lang = lang_code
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
		self.whenMixed = helper.addLabeledControl(
			_("When {language} appears in other text:").format(language=_languageName(lang_code)),
			wx.Choice,
			choices=[lbl() for _v, lbl in WHEN_MIXED_CHOICES],
		)
		wm_val = _driver.naturalOption("whenMixed").get(lang_code, "")
		wm_keys = [v for v, _lbl in WHEN_MIXED_CHOICES]
		self.whenMixed.SetSelection(wm_keys.index(wm_val) if wm_val in wm_keys else 0)
		cur_scripts = _driver.naturalOption("scriptLanguages")
		self._scriptCtrls = {}
		for sk, sk_label, opts in SCRIPT_CHOICES:
			choices = [_("eSpeak default")] + [lbl for _v, lbl in opts]
			ctrl = helper.addLabeledControl(sk_label() + ":", wx.Choice, choices=choices)
			vals = [""] + [v for v, _lbl in opts]
			cur = cur_scripts.get(sk, "")
			ctrl.SetSelection(vals.index(cur) if cur in vals else 0)
			self._scriptCtrls[sk] = (ctrl, vals)
		helper.addDialogDismissButtons(self.CreateButtonSizer(wx.OK | wx.CANCEL))
		self.SetSizerAndFit(helper.sizer)
		self.CenterOnParent()

	def apply(self):
		_driver.setNaturalOption("switchingSensitivity", SWITCHING_SENSITIVITIES[self.sensitivity.GetSelection()])
		wm_val = WHEN_MIXED_CHOICES[self.whenMixed.GetSelection()][0]
		_driver.setNaturalOption("whenMixed", wm_val or None, self._lang)
		for sk, (ctrl, vals) in self._scriptCtrls.items():
			chosen = vals[ctrl.GetSelection()]
			_driver.setNaturalOption("scriptLanguages", chosen or None, sk)


class NaturalVoicesPanel(SettingsPanel):
	# Translators: a category in NVDA's settings, shown while eSpeak NG Advanced speaks.
	title = _("Natural voices ({product})").format(product=_PRODUCT)

	def makeSettings(self, settingsSizer):
		global _panel
		_panel = self
		helper = guiHelper.BoxSizerHelper(self, sizer=settingsSizer)
		store = _driver._store
		self.languages = sorted(store.languages, key=_languageName)
		self.helpText = helper.addItem(wx.StaticText(self, label=_(
			# Translators: help at the top of the natural voices panel. {product}: eSpeak NG Advanced.
			"Natural voices are offline neural voices for {product}. They read the languages "
			"you choose them for; {product} reads everything else. Each voice downloads once "
			"(the first also downloads ONNX Runtime, about 21 MB) and then runs on this computer "
			"without internet. The first voice listed for a language reads it best. "
			"NVDA's built-in eSpeak NG is not changed.",
		).format(product=_PRODUCT)))
		self.helpText.Wrap(self.scaleSize(540))
		self.enabled = helper.addItem(wx.CheckBox(self, label=_(
			# Translators: a checkbox in the natural voices panel.
			"&Read chosen languages with natural voices",
		)))
		self.enabled.SetValue(_driver.naturalVoices)
		self.enabled.Bind(wx.EVT_CHECKBOX, self._onEnabled)
		self.switch = helper.addItem(wx.CheckBox(self, label=_(
			# Translators: a checkbox in the natural voices panel: words in another
			# language (another script) go to that language's natural voice.
			"&Switch natural voices for words in other languages",
		)))
		self.switch.SetValue(_driver.naturalOption("switchLanguages"))
		self.switch.Bind(wx.EVT_CHECKBOX, self._onSwitch)
		self.charEspeak = helper.addItem(wx.CheckBox(self, label=_(
			# Translators: a checkbox matching Android's espeak_for_characters setting.
			"Keep single letters on eSpea&k",
		)))
		self.charEspeak.SetValue(_driver.naturalOption("espeakForCharacters"))
		self.charEspeak.Bind(wx.EVT_CHECKBOX, self._onCharEspeak)
		self.globalSpeed = helper.addLabeledControl(
			# Translators: global natural voice speed relative to eSpeak.
			_("Natural voices s&peed:"), wx.Choice, choices=[SPEED_LABELS[v]() for v in SPEEDS],
		)
		cur_gs = _driver.naturalOption("naturalSpeed")
		self.globalSpeed.SetSelection(SPEEDS.index(cur_gs) if cur_gs in SPEEDS else SPEEDS.index(100))
		self.globalSpeed.Bind(wx.EVT_CHOICE, self._onGlobalSpeed)
		self.styleKeys = list(STYLE_LABELS)
		self.style = helper.addLabeledControl(
			# Translators: label of the speaking style choice in the natural voices panel.
			_("Speaking st&yle:"), wx.Choice, choices=[STYLE_LABELS[k]() for k in self.styleKeys],
		)
		self.style.SetSelection(self.styleKeys.index(_driver.naturalOption("style")))
		self.style.Bind(wx.EVT_CHOICE, self._onStyle)
		self.language = helper.addLabeledControl(
			# Translators: label of the language list in the natural voices panel.
			_("&Language:"), wx.Choice, choices=[self._languageLabel(c) for c in self.languages],
		)
		default = languageHandler.getLanguage().split("_")[0]
		self.language.SetSelection(self.languages.index(default) if default in self.languages else 0)
		self.language.Bind(wx.EVT_CHOICE, lambda e: self._refresh())
		# Translators: label of the voice list in the natural voices panel.
		self.voices = helper.addLabeledControl(_("&Voices:"), wx.ListBox, choices=[])
		self.voices.Bind(wx.EVT_LISTBOX, lambda e: self._update())
		buttons = guiHelper.ButtonHelper(wx.HORIZONTAL)
		# Translators: a button in the natural voices panel.
		self.download = buttons.addButton(self, label=_("&Download"))
		# Translators: a button in the natural voices panel to import local voice files.
		self.importBtn = buttons.addButton(self, label=_("&Import..."))
		# Translators: a button in the natural voices panel: hear the selected voice.
		self.listen = buttons.addButton(self, label=_("Lis&ten"))
		# Translators: a button in the natural voices panel: this voice reads the language.
		self.use = buttons.addButton(self, label=_("&Use for this language"))
		# Translators: a button in the natural voices panel: eSpeak NG Advanced reads the language.
		self.espeak = buttons.addButton(self, label=_("Read with &eSpeak NG"))
		helper.addItem(buttons)
		self.speed = helper.addLabeledControl(
			# Translators: label of the selected voice's own speed in the natural voices panel.
			_("V&oice speed:"), wx.Choice,
			choices=[_("Same as natural voices speed")] + [SPEED_LABELS[v]() for v in SPEEDS],
		)
		self.speed.Bind(wx.EVT_CHOICE, self._onSpeed)
		self.speaker = helper.addLabeledControl(
			# Translators: label of the speaker choice of a voice with several speakers.
			_("Spea&ker:"), wx.Choice, choices=[],
		)
		self.speaker.Bind(wx.EVT_CHOICE, self._onSpeaker)
		more = guiHelper.ButtonHelper(wx.HORIZONTAL)
		# Translators: open mixed-language switching & script options dialog.
		self.mixedBtn = more.addButton(self, label=_("&Mixed-language options..."))
		# Translators: a button in the natural voices panel.
		self.delete = more.addButton(self, label=_("De&lete voice"))
		# Translators: a button in the natural voices panel.
		self.deleteAll = more.addButton(self, label=_("Delete &all voices..."))
		helper.addItem(more)
		self.download.Bind(wx.EVT_BUTTON, self._onDownload)
		self.importBtn.Bind(wx.EVT_BUTTON, self._onImport)
		self.mixedBtn.Bind(wx.EVT_BUTTON, self._onMixedOptions)
		self.listen.Bind(wx.EVT_BUTTON, self._onListen)
		self.use.Bind(wx.EVT_BUTTON, self._onUse)
		self.espeak.Bind(wx.EVT_BUTTON, self._onEspeak)
		self.delete.Bind(wx.EVT_BUTTON, self._onDelete)
		self.deleteAll.Bind(wx.EVT_BUTTON, self._onDeleteAll)
		self.status = helper.addItem(wx.StaticText(self, label=""))
		self.keys = []
		self._lastCode = None
		self._listenGen = 0
		self.Bind(wx.EVT_WINDOW_DESTROY, self._onDestroy)
		self._refresh()
		_showProgress()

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
		self.languages = sorted(store.languages, key=_languageName)
		if code not in self.languages and self.languages:
			code = self.languages[0]
		chosen = _driver.assigned().get(code)
		rec = store.recommended(code) if hasattr(store, "recommended") else None
		self.keys = list(store.languages.get(code, ()))
		labels = []
		for i, key in enumerate(self.keys):
			notes = []
			if key == rec or (rec is None and i == 0 and store.voices.get(key, {}).get("kept")):
				# Translators: the voice that reads a language best, in the natural voices panel.
				notes.append(_("recommended"))
			if key == chosen:
				# Translators: the voice chosen for a language, in the natural voices panel.
				notes.append(_("in use"))
			if store.is_installed(key):
				# Translators: a downloaded voice, in the natural voices panel.
				notes.append(_("downloaded"))
			elif _download and _download.key == key:
				# Translators: a voice being downloaded, in the natural voices panel.
				notes.append(_("downloading"))
			else:
				# Translators: how much a voice download is, in the natural voices panel.
				notes.append(_("{size} MB").format(size=max(1, round(store.download_bytes(key) / 1e6))))
			labels.append(f"{_voiceName(key)} ({', '.join(notes)})")
		selected = self.voices.GetSelection()
		self.voices.Set(labels)
		if self.keys:
			if code != getattr(self, "_lastCode", None):
				target = self.keys.index(chosen) if chosen in self.keys else 0
				self._lastCode = code
			else:
				target = selected if 0 <= selected < len(self.keys) else 0
			self.voices.SetSelection(target)
		if self.languages:
			self.language.Set([self._languageLabel(c) for c in self.languages])
			self.language.SetSelection(self.languages.index(code) if code in self.languages else 0)
		self.enabled.SetValue(_driver.naturalVoices)
		self._update()

	def _update(self):
		key = self._key()
		installed = bool(key) and _driver._store.is_installed(key)
		ours = bool(_download) and _download.key == key
		entry = _driver._store.voices.get(key, {}) if key else {}
		can_download = bool(entry.get("files"))
		self.download.Enable(bool(key) and (ours or (can_download and not installed and not _download)))
		# Translators: the Download button while that voice downloads.
		self.download.SetLabel(_("Cancel &download") if ours else _("&Download"))
		has_sample = bool(key) and bool(entry.get("sample_url"))
		self.listen.Enable(installed or has_sample)
		self.use.Enable(installed and _driver.assigned().get(self._code()) != key)
		# The store is busy while a download runs.
		self.delete.Enable(installed and not _download)
		self.espeak.Enable(self._code() in _driver.assigned())
		self.deleteAll.Enable(bool(_driver._store.installed()) and not _download)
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
					name = config.speaker_names.get(i)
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

	def _say(self, text):
		self.status.SetLabel(text)
		ui.message(text)

	@_needsDriver
	def _onEnabled(self, event):
		_driver.naturalVoices = self.enabled.GetValue()

	@_needsDriver
	def _onSwitch(self, event):
		_driver.setNaturalOption("switchLanguages", self.switch.GetValue())

	@_needsDriver
	def _onCharEspeak(self, event):
		_driver.setNaturalOption("espeakForCharacters", self.charEspeak.GetValue())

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
			message=_("Import natural voice (.onnx + .onnx.json, or .zip)"),
			wildcard=_("Voice files (*.onnx;*.onnx.json;*.bin;*.txt;*.ort;*.zip)|*.onnx;*.onnx.json;*.bin;*.txt;*.ort;*.zip|All files (*.*)|*.*"),
			style=wx.FD_OPEN | wx.FD_MULTIPLE | wx.FD_FILE_MUST_EXIST,
		)
		try:
			if dlg.ShowModal() != wx.ID_OK:
				return
			paths = dlg.GetPaths()
		finally:
			dlg.Destroy()
		store = _driver._store

		def work():
			try:
				key, _cfg = store.import_voice(paths)
				fam = (store.voices.get(key, {}).get("language") or {}).get("family", "")
				def done():
					if fam and fam not in _driver.assigned():
						_driver.assign(fam, key)
					if not _driver.naturalVoices:
						_driver.naturalVoices = True
					panel = _livePanel()
					if panel:
						if fam and fam in store.languages:
							panel.languages = sorted(store.languages, key=_languageName)
							if fam in panel.languages:
								panel.language.Set([panel._languageLabel(c) for c in panel.languages])
								panel.language.SetSelection(panel.languages.index(fam))
						panel._refresh()
					panel_msg = _("{voice} imported").format(voice=_voiceName(key))
					if panel:
						panel._say(panel_msg)
					else:
						ui.message(panel_msg)
				wx.CallAfter(done)
			except Exception as e:
				err = str(e)
				log.error("Import natural voice failed", exc_info=True)
				wx.CallAfter(lambda m=err: ui.message(_("Could not import voice: {error}").format(error=m)))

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

		def deliver(cb):
			if not self or self.IsBeingDeleted() or self._listenGen != gen:
				return
			cb()

		def fetch():
			try:
				path = store.sample(key)
				if path:
					wx.CallAfter(deliver, lambda: _playRecording(path))
			except Exception as e:
				log.error(f"Sample of {key} failed", exc_info=True)
				# Translators: reported when a natural voice's sample cannot be played.
				wx.CallAfter(deliver, lambda: ui.message(_("Could not play the sample: {error}").format(error=e)))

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
		if _driver._natural is not None and _driver._natural.busy == key:
			gui.messageBox(
				# Translators: asked to delete the voice that is speaking right now.
				_("That voice is speaking right now. Stop speech and try again."),
				# Translators: title of the busy-voice message.
				_("Delete voice"),
				wx.OK | wx.ICON_EXCLAMATION,
				self,
			)
			return
		previous = _driver.assigned()
		for code, chosen in previous.items():
			if chosen == key:
				_driver.assign(code, None)
		if not _driver._natural.unload(key):
			for code, chosen in previous.items():
				if chosen == key:
					_driver.assign(code, chosen)
			# Another voice's load held the engine: removing the files of a
			# voice that may still be open would leave a broken folder.
			gui.messageBox(
				# Translators: a voice could not be closed for deleting yet.
				_("That voice is still in use. Try again in a moment."),
				# Translators: title of the busy-voice message.
				_("Delete voice"),
				wx.OK | wx.ICON_EXCLAMATION,
				self,
			)
			return
		_driver._store.remove(key)
		self._refresh()
		# Translators: reported when a natural voice was deleted.
		self._say(_("{voice} deleted").format(voice=_voiceName(key)))

	@_needsDriver
	def _onDeleteAll(self, event):
		if _driver._natural is not None and _driver._natural.busy is not None:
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
		previous = _driver.assigned()
		for code in previous:
			_driver.assign(code, None)
		if not _driver._natural.unload():
			for code, chosen in previous.items():
				_driver.assign(code, chosen)
			gui.messageBox(
				# Translators: the voices could not be closed for deleting yet.
				_("The natural voices are still in use. Try again in a moment."),
				# Translators: title of the question before deleting every natural voice.
				_("Delete all voices"),
				wx.OK | wx.ICON_EXCLAMATION,
				self,
			)
			return
		self._listenGen += 1
		_stopRecording()
		store.remove_all()
		self._refresh()
		# Translators: reported when every natural voice was deleted.
		self._say(_("All natural voices deleted"))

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


def _playRecording(path):
	_stopRecording()
	try:
		_mci(f'open "{path}" type mpegvideo alias {_RECORDING}')
		_mci(f"play {_RECORDING}")
	except OSError as e:
		log.error(f"Sample {path} did not play: {e}")
		ui.message(_("Could not play the sample: {error}").format(error=e))


def _stopRecording():
	ctypes.windll.winmm.mciSendStringW(f"close {_RECORDING}", None, 0, None)


def _installedBytes(store, key):
	return sum(size for _url, _md5, size, _name in store.files_of(key))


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
	return sum(seen.values())
