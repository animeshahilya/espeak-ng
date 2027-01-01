"""The checks runInNvda.py makes inside NVDA, as a global plugin of the tested copy.

NVDA is built with Python's -O: no assert here, it would not run."""

import ctypes
import hashlib
import json
import os
import sys
import threading
import time
import traceback
import weakref

import controlTypes
import core
import globalPluginHandler
import globalVars
import gui
import nvwave
import speech
import ui
import synthDriverHandler
import winUser
import wx
from logHandler import log
from NVDAObjects.IAccessible import getNVDAObjectFromEvent
from speech.commands import BreakCommand, CallbackCommand, LangChangeCommand, PitchCommand

CONFIG = globalVars.appArgs.configPath
AMY, VINCENT, ITALIAN = "en_US-amy-medium", "en_US-kitten_vincent-medium", "it_IT-tiny_voca_f-medium"
NATURAL = sys.maxsize > 2**32  # 32-bit NVDA (before 2026.1) has no natural voices
FIRST_USE = os.path.exists(os.path.join(CONFIG, "firstUse"))  # runInNvda.py --first-use
results = []
feeds = []  # (when, seconds of audio, whether it is louder than silence)
_feed = nvwave.WavePlayer.feed


def silentFeed(self, data, size=None, onDone=None):
	count = size if size is not None else len(data or b"")
	samples = memoryview(ctypes.string_at(data, count) if count else b"").cast("h")
	feeds.append((time.perf_counter(), len(samples) / self.samplesPerSec, max(map(abs, samples[::7]), default=0) > 100))
	return _feed(self, bytes(count), None, onDone)


def check(name, ok, info=""):
	results.append((name, bool(ok), str(info)))
	with open(os.path.join(CONFIG, "result.json"), "w", encoding="utf-8") as f:
		json.dump(results, f)


def onMain(function, *args):
	"""Run something on NVDA's main thread, as NVDA does, and wait for its result."""
	done, result = threading.Event(), []

	def call():
		try:
			result.append(function(*args))
		except Exception as e:
			result.append(e)
		done.set()

	wx.CallAfter(call)
	if not done.wait(20):
		raise RuntimeError("NVDA's main thread hangs")
	if isinstance(result[0], Exception):
		raise result[0]
	return result[0]


def say(*sequence):
	"""{first: ms to the first sound, audio: seconds, done: whether NVDA was told that it ended}"""
	ended = threading.Event()
	feeds.clear()
	start = time.perf_counter()
	onMain(speech.speak, [*sequence, CallbackCommand(ended.set)])
	done = ended.wait(15)
	time.sleep(0.1)
	first = next((when for when, _s, loud in feeds if loud), None)
	return {"first": first and round(1000 * (first - start)), "audio": round(sum(f[1] for f in feeds), 2), "done": done}


def timed(function, *args):
	start = time.perf_counter()
	onMain(function, *args)
	return round(1000 * (time.perf_counter() - start))


def checkSpeech(driver, spoken):
	for name, natural, sequence in (
		("phrase", True, ["Button seven pressed"]),
		("the same phrase again", True, ["Button seven pressed"]),
		("sentence", True, ["The meeting starts at noon, and lunch follows at one."]),
		("two languages", True, ["Good morning. ", LangChangeCommand("it"), "Buongiorno a tutti."]),
		("two scripts", True, ["The word \u0928\u092e\u0938\u094d\u0924\u0947 means hello"]),
		("raised pitch", True, ["Look at ", PitchCommand(offset=30), "THAT", PitchCommand(), " now"]),
		("break", True, ["One", BreakCommand(300), "two"]),
		("letter", False, ["a"]),
	):
		spoken.clear()
		r = say(*sequence)
		check(name, r["done"] and r["first"] and bool(spoken) == (natural and NATURAL), r)
	if not NATURAL:
		return
	# NVDA itself waits for the end of what is speaking: a setting that cut it off would leave NVDA silent.
	long = "The quick brown fox jumps over the lazy dog, and then it sleeps in the sun. " * 6
	for name, change in (
		("better pronunciation", lambda on: setattr(driver, "betterPronunciation", on)),
		("smoother sound", lambda on: setattr(driver, "smoothHarmonics", on)),
		("a script's language", lambda on: driver.setNaturalOption("scriptLanguages", "mr" if on else None, "hi")),
		("natural voices", lambda on: setattr(driver, "naturalVoices", not on)),
	):
		onMain(speech.speak, [long])
		time.sleep(0.2)
		took = timed(change, True)
		r = say("Hello again")
		took = max(took, timed(change, False))
		check(f"NVDA goes on speaking after a change of {name}", r["done"] and r["first"] and took < 100, (r, f"{took} ms"))
	time.sleep(1)
	check("languages a natural voice reads are supported", driver.languageIsSupported("it_IT") and driver.languageIsSupported("fr")
		and not driver.languageIsSupported("zh_CN"))
	onMain(driver._assigned.update, {"zh": AMY})  # any voice: only who reads it is asked
	check("Chinese too, once a natural voice reads it", driver.languageIsSupported("zh_CN") and driver.languageIsSupported("zh"))
	onMain(driver._assigned.pop, "zh")
	driver.naturalVoices = False
	spoken.clear()
	r = say("Plain eSpeak speaks")
	check("natural voices off", r["done"] and r["first"] and not spoken, r)
	driver.naturalVoices = True
	time.sleep(1)


def checkEveryLanguage(driver):
	"""Each eSpeak voice makes a sound, and the language can be changed back."""
	before, silent = driver.voice, []
	for voice in list(driver.availableVoices):
		onMain(setattr, driver, "voice", voice)
		feeds.clear()
		onMain(speech.speak, ["123"])
		end = time.perf_counter() + 3
		while not any(f[2] for f in feeds) and time.perf_counter() < end:
			time.sleep(0.005)
		if not any(f[2] for f in feeds):
			silent.append(voice)
		onMain(speech.cancelSpeech)
	onMain(setattr, driver, "voice", before)
	check(f"every one of {len(driver.availableVoices)} eSpeak voices speaks", not silent, silent)
	r = say("Back in English")
	check("speech after all of them", r["done"] and r["first"], r)


def checkFirstUse(driver, panelModule):
	"""A new user: nothing on the disk, a voice downloaded from the page, and it speaks. Needs the internet."""
	store = driver._store
	check("nothing is downloaded or on at first", not store.installed() and not driver.naturalVoices
		and not os.path.exists(store.runtime))
	onMain(gui.mainFrame.popupSettingsDialog, gui.settingsDialogs.NVDASettingsDialog, panelModule.NaturalVoicesPanel)
	panel = panelModule._livePanel()
	key = ITALIAN

	def choose():
		panel.language.SetSelection(panel.languages.index("it"))
		panel._refresh()
		panel.voices.SetSelection(panel.keys.index(key))
		panel._update()
		panel._onDownload(None)

	start = time.perf_counter()
	onMain(choose)
	worst = 0
	while panelModule._download is not None and time.perf_counter() - start < 60:
		worst = max(worst, timed(lambda: None))
		time.sleep(0.02)
	check("a first voice downloads with its runtime", store.is_installed(key) and os.path.isfile(store.runtime),
		f"{time.perf_counter() - start:.1f} s, NVDA held {worst} ms at most")
	onMain(lambda: None)  # the page's last words come with the end of the download
	check("it is on and reads its language", driver.naturalVoices and driver.assigned() == {"it": key}, panel.status.GetLabel())
	time.sleep(2)
	spoken, speak = [], driver._natural.speak
	driver._natural.speak = lambda key, text, *a, **k: spoken.append(key) or speak(key, text, *a, **k)
	r = say(LangChangeCommand("it"), "Buongiorno a tutti.")
	check("it speaks", r["done"] and r["first"] and spoken == [key], r)
	onMain(lambda: [w.Close() for w in wx.GetTopLevelWindows() if isinstance(w, gui.settingsDialogs.NVDASettingsDialog)])


def checkStops():
	late = []
	for i in range(12):
		onMain(speech.speak, [f"This is a long sentence, number {i}, to be stopped in the middle of what it says. " * 3])
		time.sleep(0.05 + 0.06 * i)
		onMain(speech.cancelSpeech)
		stopped = time.perf_counter()
		time.sleep(0.35)
		late.append(sum(1 for when, seconds, _l in feeds if when > stopped + 0.02 and seconds))
	check("nothing plays after a stop", not any(late), late)
	r = say("Still speaking")
	check("speech after stops", r["done"] and r["first"], r)
	onMain(speech.speak, ["A long text. " * 20])
	worst = 0
	for _ in range(40):
		worst = max(worst, timed(lambda: None))
		time.sleep(0.01)
	onMain(speech.cancelSpeech)
	check("NVDA's main thread stays free while a voice speaks", worst < 100, f"{worst} ms")


def children(window):
	for child in window.GetChildren():
		yield child
		yield from children(child)


def heard(window):
	"""What NVDA says for a control, after its group: this desktop never has the keyboard, so it is asked."""
	control = getNVDAObjectFromEvent(window.GetHandle(), winUser.OBJID_CLIENT, 0)
	words = speech.getObjectSpeech(control, reason=controlTypes.OutputReason.FOCUS)
	return (window.GetParent().GetLabel(), " ".join(w for w in words if isinstance(w, str)))


def checkPage(driver, panel, panelModule):
	"""The page's controls: a name each, letters of their own, and the focus never on a button that is off."""
	def english():  # the page starts on NVDA's own language
		panel.language.SetSelection(panel.languages.index("en"))
		panel._refresh()

	onMain(english)
	controls = [w for w in children(panel) if w.AcceptsFocus() and not isinstance(w, wx.StaticBox)]
	spoken = [onMain(heard, control) for control in controls]
	check("every control has a name", all(words for _group, words in spoken), "".join("\n\t%s: %s" % s for s in spoken))
	names = panel.language.GetItems()
	check("every language has a name of its own", len(names) == len(set(names)), [n for n in names if names.count(n) > 1])
	letters = [label[label.index("&") + 1].lower() for label in (w.GetLabel() for w in children(panel)) if "&" in label]
	letters += ["c", "a"]  # NVDA's own on this window: Categories, Apply
	check("shortcut letters", len(letters) == len(set(letters)), sorted(letters))

	def more():
		full, short = driver._store.offered("en", driver.naturalOption("hiddenEngines")), list(panel.keys)
		panel._onMore(None)
		longer, first, label = list(panel.keys), panel._key(), panel.more.GetLabel()
		panel._onMore(None)
		panel.voices.SetSelection(panel.keys.index(AMY))
		panel._update()
		here = [k for k in full if driver._store.is_installed(k)]
		return AMY in short and len(short) <= 5 + len(here), sorted(longer) == sorted(full), first == longer[len(short)], panel.keys == short, label, len(short), len(full), here

	now = onMain(more)
	check("a short list with a button for the rest", all(now[:4]), now)

	def readWithEspeak():
		moved = []
		panel.FindFocus, panel.voices.SetFocus = lambda: panel.espeak, lambda: moved.append(True)
		try:
			panel._onEspeak(None)
		finally:
			del panel.FindFocus, panel.voices.SetFocus
		return panel.espeak.IsEnabled(), bool(moved), dict(driver.assigned())

	now = onMain(readWithEspeak)
	check("the focus leaves a button that turns off", now[:2] == (False, True) and "en" not in now[2], now)
	onMain(panel._onUse, None)
	check("the voice reads its language again", driver.assigned().get("en") == AMY, driver.assigned())

	def mixed():
		dialog = panelModule._MixedOptionsDialog(panel, "it")
		try:
			dialog.whenMixed.SetSelection(1)
			dialog._onWhenMixed(None)
			dialog.language.SetSelection(dialog._languages.index("en"))
			dialog._showLanguage()
			first = dialog.whenMixed.GetSelection()
			dialog.apply()
			saved = driver.naturalOption("whenMixed")
			dialog.language.SetSelection(dialog._languages.index("it"))
			dialog._showLanguage()
			dialog.whenMixed.SetSelection(0)
			dialog._onWhenMixed(None)
			dialog.apply()
			return first, saved, driver.naturalOption("whenMixed")
		finally:
			dialog.Destroy()

	now = onMain(mixed)
	check("mixed-language options", now == (0, {"it": "espeak"}, {}), now)

	def only():
		panel.only.SetValue(True)
		panel._onOnly(None)
		on = driver.naturalOption("naturalOnly")
		panel.only.SetValue(False)
		panel._onOnly(None)
		return on, driver.naturalOption("naturalOnly")

	now = onMain(only)
	check("natural voices only", now == (True, False), now)

	def fuller():
		saved = [panel.fuller.GetValue()]
		for on in (False, True):
			panel.fuller.SetValue(on)
			panel._onFuller(None)
			with open(driver._settingsPath(), encoding="utf-8") as f:
				saved.append(json.load(f)["fullerSound"])
		return saved

	now = onMain(fuller)
	check("fuller voice sound is on, and its switch is saved", now == [True, False, True], now)


def checkPanelAndUpdate(driver, panelModule):
	store, engine = driver._store, driver._natural
	words = panelModule._  # the page in NVDA's language
	dialog = gui.settingsDialogs.NVDASettingsDialog
	took = timed(gui.mainFrame.popupSettingsDialog, dialog, panelModule.NaturalVoicesPanel)
	panel = panelModule._livePanel()
	check("the settings page opens", panel, f"{took} ms")

	def row(key):
		panel._refresh()
		panel.voices.SetSelection(panel.keys.index(key))
		panel._update()
		return panel.voices.GetStringSelection(), panel.download.GetLabel(), panel.download.IsEnabled()

	checkPage(driver, panel, panelModule)
	now = onMain(row, AMY)
	check("a current voice", words("downloaded") in now[0] and not now[2], now)
	with open(os.path.join(CONFIG, "server.txt")) as f:
		server = f.read()
	index = os.path.join(store.voice_dir(AMY), "files.json")
	with open(index) as f:
		files = json.load(f)
	with open(store.config_path(AMY), "rb") as f:
		config = hashlib.md5(f.read()).hexdigest()
	# The model is gone, and comes from the test's server.
	os.remove(os.path.join(store.shared_dir, files["model.onnx"]))
	with open(os.path.join(store.shared_dir, config), "wb") as out, open(store.config_path(AMY), "rb") as f:
		out.write(f.read())
	catalogFiles = store.files_of
	store.files_of = lambda key: catalogFiles(key) if key != AMY else [
		(server + files["model.onnx"], files["model.onnx"], 0, "voice.onnx"), (server + config, config, 0, "voice.onnx.json")]
	now = onMain(row, AMY)
	check("a voice with a newer version", words("update available") in now[0] and now[1:] == (words("Up&date"), True), now)
	old = engine.voices.get(AMY)
	onMain(driver.setUpdateVoices, True)
	for _ in range(100):
		time.sleep(0.1)
		if not store.outdated() and engine.voices.get(AMY) is not old:
			break
	r = say("The updated voice speaks")
	check("a voice updates by itself", not store.outdated() and engine.voices.get(AMY) is not old and r["done"], r)
	onMain(driver.preview, VINCENT, "en", "This is Vincent.")
	for _ in range(100):
		time.sleep(0.1)
		if VINCENT in engine.voices:
			break
	check("Listen loads a voice", VINCENT in engine.voices)
	onMain(lambda: [w.Close() for w in wx.GetTopLevelWindows() if isinstance(w, dialog)])


def checkSettings(driver):
	"""Every setting of the driver has its control on NVDA's own Speech page, and in the settings ring."""
	dialog = gui.settingsDialogs.NVDASettingsDialog
	took = timed(gui.mainFrame.popupSettingsDialog, dialog, gui.settingsDialogs.SpeechSettingsPanel)
	window = next(w for w in wx.GetTopLevelWindows() if isinstance(w, dialog))
	voice = window.currentCategory.voicePanel
	missing = [s.id for s in driver.supportedSettings if not any(
		hasattr(voice, s.id + kind) for kind in ("Slider", "List", "Checkbox"))]
	check("the Speech page has every setting", not missing, f"{took} ms, missing: {missing}")
	labels = onMain(lambda: [c.GetLabel() or c.GetName() for c in voice.GetChildren()])
	check("the Speech page's controls", len(labels) > 10, labels)
	onMain(window.onOk, wx.CommandEvent())
	time.sleep(0.3)
	left = [w for w in wx.GetTopLevelWindows() if isinstance(w, dialog)]
	check("the Speech page saves and closes", not left)
	ring = globalVars.settingsRing
	for _ in range(len(driver.supportedSettings) + 1):
		onMain(ring.next)
		onMain(ring.increase)
		onMain(ring.decrease)
	check("the settings ring", True)


def checkFailureIsSaid(driver):
	"""NVDA says once that a voice does not work, and what to do."""
	said, message = [], ui.message
	ui.message = lambda text, *a, **k: said.append(text)
	log.error = lambda *a, **k: None  # runInNvda.py counts errors in the log
	try:
		for _ in range(2):
			driver._noteFailure(ITALIAN, OSError("no such file"))
		time.sleep(0.5)
	finally:
		ui.message = message
		del log.error
		driver._failed.pop(ITALIAN, None)
	check("a voice that fails is said once, in plain words", len(said) == 1 and "no such file" not in said[0], said)


def checkNoSoundDevice(driver):
	"""Headphones unplugged in the middle: speech is back with the next ones, in the same voice."""
	real = driver._player.real

	def gone(*args, **kwargs):
		raise OSError("no sound device")

	for name, language in (("a natural voice", "it"), ("eSpeak", "fr")):
		real.feed = real.idle = real.stop = gone
		try:
			onMain(speech.speak, [LangChangeCommand(language), "Uno due tre", LangChangeCommand(None), "Nobody hears this."])
			time.sleep(1.5)
			onMain(speech.speak, ["Nor this."])
			time.sleep(1)
		finally:
			del real.feed, real.idle, real.stop
		r = say("Now it is heard again")
		check(f"speech goes on after a lost sound device, {name}", r["done"] and r["first"] and not driver._failed, r)


def checkNewSoundDevice(driver):
	"""Another sound device while NVDA speaks and while it is silent: the stream on the old one is closed."""
	player, dll = driver._player, driver._player._dll
	if not dll:  # NVDA 2024 with WASAPI off
		return
	for speaks in (True, True, False):
		ended = threading.Event()
		if speaks:
			onMain(speech.speak, ["This is a long sentence that is still being read when the headphones come back. " * 2, CallbackCommand(ended.set)])
			time.sleep(0.4)
		old = weakref.ref(player.real)
		silence = getattr(nvwave.WavePlayer, "_silenceDevice", None)  # NVDA 2024.1 has none
		start = time.perf_counter()
		dll.nv_output_changed()
		while old() is not None and time.perf_counter() < start + 5:
			time.sleep(0.001)
		took = round(1000 * (time.perf_counter() - start))
		ends = not speaks or ended.wait(20)
		r = say("Heard on the new one")
		check(f"a new sound device, {'speaking' if speaks else 'silent'}", old() is None and ends and r["done"] and r["first"]
			and getattr(nvwave.WavePlayer, "_silenceDevice", None) == silence, (f"old one closed after {took} ms", ends, r))


def checkPageWithoutDriver(panelModule):
	"""Under another synthesizer the page says what to do, and fills in once ours is chosen."""
	dialog = gui.settingsDialogs.NVDASettingsDialog
	onMain(synthDriverHandler.setSynth, "espeak")
	onMain(gui.mainFrame.popupSettingsDialog, dialog, panelModule.NaturalVoicesPanel)
	window = next(w for w in wx.GetTopLevelWindows() if isinstance(w, dialog))
	panel = window.currentCategory
	reach = [w for w in children(panel) if w.AcceptsFocus()]
	check("the page under another synthesizer", len(reach) == 1
		and ("NVDA+Control+S" if NATURAL else "2026.1") in reach[0].GetValue(), onMain(heard, reach[0]))
	onMain(synthDriverHandler.setSynth, "espeakAdvanced")
	if not NATURAL:
		onMain(window.onOk, wx.CommandEvent())
		return
	onMain(panel.onPanelDeactivated)
	onMain(panel.onPanelActivated)
	check("the page fills in once the synthesizer is ours", panelModule._livePanel() is panel and panel.voices.GetCount())
	onMain(synthDriverHandler.setSynth, "espeak")
	onMain(panel.onPanelDeactivated)
	onMain(panel.onPanelActivated)
	check("and empties when it is not", panelModule._livePanel() is None and len(
		[w for w in children(panel) if w.AcceptsFocus()]) == 1)
	onMain(window.onOk, wx.CommandEvent())
	time.sleep(0.3)
	check("and closes", not [w for w in wx.GetTopLevelWindows() if isinstance(w, dialog)])


def checkDeletes(panelModule):
	"""Delete voice and Delete all voices, answered with Yes: the files go, the page says so, eSpeak reads."""
	driver = synthDriverHandler.getSynth()
	store, words = driver._store, panelModule._
	dialog = gui.settingsDialogs.NVDASettingsDialog
	onMain(gui.mainFrame.popupSettingsDialog, dialog, panelModule.NaturalVoicesPanel)
	panel = panelModule._livePanel()
	said, ask, gui.messageBox = [], gui.messageBox, lambda *a, **k: wx.YES
	panel._say = said.append

	def press(button):
		said.clear()
		onMain(button, None)
		for _ in range(100):
			time.sleep(0.1)
			if said:
				return

	try:
		for _ in range(100):  # a voice that is still loading is not deleted, the page says so
			if AMY in driver._natural.voices:
				break
			time.sleep(0.1)
		# The page starts on NVDA's own language.
		onMain(lambda: (panel.language.SetSelection(panel.languages.index("en")), panel._refresh(), panel.voices.SetSelection(panel.keys.index(AMY)), panel._update()))
		press(panel._onDelete)
		check("a voice is deleted", not store.is_installed(AMY) and store.is_installed(ITALIAN)
			and AMY not in driver.assigned().values()
			and said == [words("{voice} deleted").format(voice=panelModule._voiceName(AMY))], said)
		press(panel._onDeleteAll)
		check("all voices are deleted", not store.installed() and not any(driver.assigned().values())
			and said == [words("All natural voices deleted")], said)
	finally:
		gui.messageBox = ask
	onMain(lambda: [w.Close() for w in wx.GetTopLevelWindows() if isinstance(w, dialog)])
	r = say("Speech after the voices are gone")
	check("eSpeak reads once they are gone", r["done"] and r["first"], r)


def checkSwitches(panelModule):
	for i in range(3):
		onMain(synthDriverHandler.setSynth, "espeak")
		builtIn = say("Built in")
		listed = panelModule.NaturalVoicesPanel in gui.settingsDialogs.NVDASettingsDialog.categoryClasses
		took = timed(synthDriverHandler.setSynth, "espeakAdvanced")
		synthDriverHandler.getSynth().volume = 100
		again = say("Good morning to you")
		check(f"switching synthesizers {i + 1}", builtIn["done"] and again["done"] and listed, (f"start {took} ms", again))
	import synthDrivers._espeak as builtInEngine
	check("NVDA's own eSpeak is untouched",
		builtInEngine._speak.__module__ == "synthDrivers._espeak" and builtInEngine.espeakDLL is None)


def run():
	try:
		time.sleep(4)  # NVDA's start, and the voices load
		driver = synthDriverHandler.getSynth()
		check("the synthesizer", driver.name == "espeakAdvanced", driver.name)
		driver.volume = 100
		if not driver.voice.startswith("en"):  # NVDA in another language starts with its voice
			onMain(setattr, driver, "voice", "en-gb" if "en-gb" in driver.availableVoices else "en")
		spoken = []
		panelModule = sys.modules[type(driver).__module__ + ".naturalPanel"]
		if NATURAL and FIRST_USE:
			checkFirstUse(driver, panelModule)
			check("finished", True)
			wx.CallAfter(core.triggerNVDAExit)
			return
		if NATURAL:
			check("voices loaded at start", {AMY, ITALIAN} <= set(driver._natural.voices), list(driver._natural.voices))
			speak = driver._natural.speak
			driver._natural.speak = lambda key, text, *a, **k: spoken.append(key) or speak(key, text, *a, **k)
		checkSpeech(driver, spoken)
		checkStops()
		checkSettings(driver)
		if NATURAL:
			checkPanelAndUpdate(driver, panelModule)
			checkFailureIsSaid(driver)
			checkNoSoundDevice(driver)
		checkNewSoundDevice(driver)
		checkEveryLanguage(driver)
		checkSwitches(panelModule)
		checkPageWithoutDriver(panelModule)
		if NATURAL:
			onMain(synthDriverHandler.setSynth, "espeakAdvanced")
			checkDeletes(panelModule)
		onMain(speech.speak, ["NVDA ends in the middle of this, and its exit code tells how. " * 9])
		time.sleep(0.3)
		check("finished", True)
	except Exception:
		check("the test itself", False, traceback.format_exc())
	wx.CallAfter(core.triggerNVDAExit)


class GlobalPlugin(globalPluginHandler.GlobalPlugin):
	def __init__(self):
		super().__init__()
		nvwave.WavePlayer.feed = silentFeed
		threading.Thread(target=run, daemon=True).start()
