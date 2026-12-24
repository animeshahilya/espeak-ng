# eSpeak NG Advanced for NVDA: keeps downloaded natural voices current.
# Copyright (C) 2026 animeshahilya
# This file is covered by the GNU General Public License version 2 or later.
# See the file COPYING.txt for more details.

"""Downloads a voice again when this version of the add-on lists other files
for it, as Android's PiperDownloads.checkForUpdates and restoreMissing. The old
copy speaks until the new one is complete and has loaded."""

import threading

from logHandler import log

START_DELAY = 30  # seconds: NVDA and Windows have enough to do at the start
RETRY_DELAY = 3600  # offline, or a server error


class Updater:
	def __init__(self, store, changed):
		"""changed(key) is called, on the updater's thread, when a voice has new files."""
		self._store, self._changed = store, changed
		self._stop = threading.Event()
		self._thread = None

	def start(self, delay=START_DELAY):
		"""Clean up once, and update voices until none is out of date."""
		self.stop()
		self._stop = threading.Event()
		self._thread = threading.Thread(
			target=self._run, args=(self._stop, delay), name="espeakAdvanced.update", daemon=True)
		self._thread.start()

	def stop(self):
		self._stop.set()

	def _run(self, stop, delay):
		try:
			if stop.wait(delay):
				return
			self._store.tidy()
			while not self._update(stop):
				if stop.wait(RETRY_DELAY):
					return
		except Exception:
			log.error("Natural voices: the update check failed", exc_info=True)

	def _update(self, stop):
		"""One round; whether there is nothing left to do."""
		failed = False
		for key in self._store.outdated():
			try:
				self._store.update(key, stop)
				log.info(f"Natural voice {key} updated")
				self._changed(key)
			except Exception as e:
				if stop.is_set():
					return True
				failed = True
				log.warning(f"Natural voice {key} was not updated: {e}")
		self._store.collect()
		return not failed
