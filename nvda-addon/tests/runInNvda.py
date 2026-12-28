"""Check the built add-on inside a real NVDA, without disturbing the one in use.

	python tests/runInNvda.py STORE_DIR [NVDA folder] [--language hi] [--first-use]

STORE_DIR: a folder with the English voice en_US-amy-medium, the Italian
it_IT-tiny_voca_f-medium and en_US-kitten_vincent-medium installed, as
checkNatural.py makes it; only a copy of it is used. The newest .nvda-addon of
this folder is tested, in a new configuration that is deleted afterwards.

An older NVDA is tested from a folder too (unpack its installer with 7-Zip: $PLUGINSDIR/app);
a 32-bit one, before 2026.1, without natural voices. --language: NVDA's own language.
--first-use: with no voices at all, one is downloaded from the settings page and speaks
(needs the internet).

NVDA allows one copy per Windows desktop, so the tested one runs on a desktop of
its own: it is never seen, gets no keys, and all it plays is silence.
nvdaHarness.py holds the checks. About a minute.
"""

import argparse
import ctypes
import functools
import glob
import http.server
import json
import os
import shutil
import sys
import tempfile
import threading
import zipfile
from ctypes import wintypes

HERE = os.path.dirname(os.path.abspath(__file__))
TIME_LIMIT = 120  # seconds
CONFIG = """schemaVersion = 13
[general]
	showWelcomeDialogAtStartup = False
	playStartAndExitSounds = False
	askToExit = False
	saveConfigurationOnExit = False
	language = en
[update]
	autoCheck = False
	askedAllowUsageStats = True
[addonStore]
	automaticUpdates = disabled
[braille]
	display = noBraille
[development]
	enableScratchpadDir = True
[speech]
	synth = espeakAdvanced
	[[espeakAdvanced]]
		volume = 0
"""


class STARTUPINFO(ctypes.Structure):
	_fields_ = [
		("cb", wintypes.DWORD), ("reserved", wintypes.LPWSTR), ("desktop", wintypes.LPWSTR), ("title", wintypes.LPWSTR),
		("numbers", wintypes.DWORD * 8), ("words", wintypes.WORD * 2), ("pointers", ctypes.c_void_p * 4)]


class PROCESS_INFORMATION(ctypes.Structure):
	_fields_ = [("process", wintypes.HANDLE), ("thread", wintypes.HANDLE), ("ids", wintypes.DWORD * 2)]


class SharedFiles(http.server.SimpleHTTPRequestHandler):
	"""The store's files by MD5: where the harness lets a voice update from."""

	def log_message(self, *args):
		pass


def make_config(folder, store, addon, port, language, first_use):
	with zipfile.ZipFile(addon) as z:
		z.extractall(os.path.join(folder, "addons", "espeakAdvanced"))
	if first_use:
		open(os.path.join(folder, "firstUse"), "w").close()
	else:
		shutil.copytree(store, os.path.join(folder, "espeakAdvanced"))
		with open(os.path.join(folder, "espeakAdvanced", "settings.json"), "w") as f:
			json.dump({"enabled": True, "assigned": {"en": "en_US-amy-medium", "it": "it_IT-tiny_voca_f-medium"}}, f)
	plugins = os.path.join(folder, "scratchpad", "globalPlugins")
	os.makedirs(plugins)
	shutil.copy(os.path.join(HERE, "nvdaHarness.py"), plugins)
	with open(os.path.join(folder, "nvda.ini"), "w") as f:
		f.write(CONFIG.replace("language = en", f"language = {language}"))
	with open(os.path.join(folder, "server.txt"), "w") as f:
		f.write(f"http://127.0.0.1:{port}/")


def run(command):
	"""Run a program on a new desktop; its exit code, or None when it had to be ended."""
	user32 = ctypes.WinDLL("user32", use_last_error=True)
	kernel32 = ctypes.WinDLL("kernel32", use_last_error=True)
	user32.CreateDesktopW.restype = wintypes.HANDLE
	name = f"espeakAdvancedTest{os.getpid()}"  # its own, so that two tests can run at once
	desktop = user32.CreateDesktopW(name, None, None, 0, 0x10000000, None)  # GENERIC_ALL
	if not desktop:
		raise ctypes.WinError(ctypes.get_last_error())
	start = STARTUPINFO(desktop="winsta0\\" + name)
	start.cb = ctypes.sizeof(start)
	info = PROCESS_INFORMATION()
	if not kernel32.CreateProcessW(None, ctypes.create_unicode_buffer(command), None, None, False, 0, None, None,
			ctypes.byref(start), ctypes.byref(info)):
		raise ctypes.WinError(ctypes.get_last_error())
	process = wintypes.HANDLE(info.process)
	if kernel32.WaitForSingleObject(process, TIME_LIMIT * 1000) != 0:
		kernel32.TerminateProcess(process, 1)
		return None
	code = wintypes.DWORD()
	kernel32.GetExitCodeProcess(process, ctypes.byref(code))
	return code.value


def main():
	parser = argparse.ArgumentParser()
	parser.add_argument("store")
	parser.add_argument("nvda", nargs="?", default=os.path.join(os.environ["ProgramFiles"], "NVDA"))
	parser.add_argument("--language", default="en")
	parser.add_argument("--first-use", action="store_true")
	args = parser.parse_args()
	store, nvda = os.path.abspath(args.store), args.nvda
	addon = max(glob.glob(os.path.join(os.path.dirname(HERE), "*.nvda-addon")), key=os.path.getmtime)
	print("Testing", os.path.basename(addon))
	server = http.server.ThreadingHTTPServer(
		("127.0.0.1", 0), functools.partial(SharedFiles, directory=os.path.join(store, "shared")))
	threading.Thread(target=server.serve_forever, daemon=True).start()
	# A name like many people's user folder: no part may take a path for the system's code page.
	with tempfile.TemporaryDirectory(prefix="Jos\u00e9 \u0416 \u0924\u093e\u0930\u093e ", ignore_cleanup_errors=True) as folder:
		make_config(folder, store, addon, server.server_port, args.language, args.first_use)
		log = os.path.join(folder, "nvda.log")
		# Not nvda.exe: Windows starts a program with UI access only on the user's own desktop.
		code = run(f'"{os.path.join(nvda, "nvda_noUIAccess.exe")}" -c "{folder}" -f "{log}" --log-level=20 --no-sr-flag')
		try:
			with open(os.path.join(folder, "result.json"), encoding="utf-8") as f:
				results = json.load(f)
		except OSError:
			results = []
		with open(log, encoding="utf-8", errors="replace") as f:
			errors = [e for e in f.read().split("\n") if e.startswith(("ERROR", "CRITICAL"))]
	failed = [name for name, ok, _info in results if not ok]
	for name, ok, info in results:
		print("ok  " if ok else "FAIL", name, info)
	for line in errors:
		print("LOG ", line)
	if code != 0 or failed or errors or not results or results[-1][0] != "finished":
		sys.exit(f"FAILED (exit code {code})")
	print("All passed")


if __name__ == "__main__":
	main()
