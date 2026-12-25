# eSpeak NG Advanced for NVDA: keeps the natural voices page in NVDA's settings.
# Copyright (C) 2026 animeshahilya
# This file is covered by the GNU General Public License version 2 or later.
# See the file COPYING.txt for more details.

"""The page is listed whatever the synthesizer: when only the driver added it,
people who had not chosen eSpeak NG Advanced yet could not find it."""

import globalPluginHandler
from synthDrivers.espeakAdvanced import naturalPanel


class GlobalPlugin(globalPluginHandler.GlobalPlugin):
	def __init__(self):
		super().__init__()
		naturalPanel.addPage()

	def terminate(self):
		naturalPanel.removePage()
		super().terminate()
