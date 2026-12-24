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

import core
import globalPluginHandler
import globalVars
import gui
import nvwave
import speech
import synthDriverHandler
import wx
from speech.commands import BreakCommand, CallbackCommand, LangChangeCommand, PitchCommand

CONFIG = globalVars.appArgs.configPath
AMY, VINCENT, ITALIAN = "en_US-amy-medium", "en_US-kitten_vincent-medium", "it_IT-tiny_voca_f-medium"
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
		check(name, r["done"] and r["first"] and bool(spoken) == natural, r)
	driver.naturalVoices = False
	spoken.clear()
	r = say("Plain eSpeak speaks")
	check("natural voices off", r["done"] and r["first"] and not spoken, r)
	driver.naturalVoices = True
	time.sleep(1)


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


def checkPanelAndUpdate(driver, panelModule):
	store, engine = driver._store, driver._natural
	dialog = gui.settingsDialogs.NVDASettingsDialog
	took = timed(gui.mainFrame.popupSettingsDialog, dialog, panelModule.NaturalVoicesPanel)
	panel = panelModule._livePanel()
	check("the settings page opens", panel, f"{took} ms")

	def row(key):
		panel._refresh()
		panel.voices.SetSelection(panel.keys.index(key))
		panel._update()
		return panel.voices.GetStringSelection(), panel.download.GetLabel(), panel.download.IsEnabled()

	now = onMain(row, AMY)
	check("a current voice", "downloaded" in now[0] and not now[2], now)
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
	check("a voice with a newer version", "update available" in now[0] and now[1:] == ("Up&date", True), now)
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


def checkSwitches(panelModule):
	for i in range(3):
		onMain(synthDriverHandler.setSynth, "espeak")
		builtIn = say("Built in")
		listed = panelModule.NaturalVoicesPanel in gui.settingsDialogs.NVDASettingsDialog.categoryClasses
		took = timed(synthDriverHandler.setSynth, "espeakAdvanced")
		synthDriverHandler.getSynth().volume = 100
		again = say("Good morning to you")
		check(f"switching synthesizers {i + 1}", builtIn["done"] and again["done"] and not listed, (f"start {took} ms", again))
	import synthDrivers._espeak as builtInEngine
	check("NVDA's own eSpeak is untouched",
		builtInEngine._speak.__module__ == "synthDrivers._espeak" and builtInEngine.espeakDLL is None)


def run():
	try:
		time.sleep(4)  # NVDA's start, and the voices load
		driver = synthDriverHandler.getSynth()
		check("the synthesizer", driver.name == "espeakAdvanced", driver.name)
		check("voices loaded at start", {AMY, ITALIAN} <= set(driver._natural.voices), list(driver._natural.voices))
		driver.volume = 100
		spoken, speak = [], driver._natural.speak
		driver._natural.speak = lambda key, text, *a, **k: spoken.append(key) or speak(key, text, *a, **k)
		panelModule = sys.modules[type(driver).__module__ + ".naturalPanel"]
		checkSpeech(driver, spoken)
		checkStops()
		checkPanelAndUpdate(driver, panelModule)
		checkSwitches(panelModule)
		check("finished", True)
	except Exception:
		check("the test itself", False, traceback.format_exc())
	wx.CallAfter(core.triggerNVDAExit)


class GlobalPlugin(globalPluginHandler.GlobalPlugin):
	def __init__(self):
		super().__init__()
		nvwave.WavePlayer.feed = silentFeed
		threading.Thread(target=run, daemon=True).start()
