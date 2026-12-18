# Build customizations
# Change this file instead of sconstruct or manifest files, whenever possible.

from site_scons.site_tools.NVDATool.typings import AddonInfo, BrailleTables, SymbolDictionaries, SpeechDictionaries

# Since some strings in `addon_info` are translatable,
# we need to include them in the .po files.
# Gettext recognizes only strings given as parameters to the `_` function.
# To avoid initializing translations in this module we simply import a "fake" `_` function
# which returns whatever is given to it as an argument.
from site_scons.site_tools.NVDATool.utils import _

# Add-on information variables
addon_info = AddonInfo(
	# add-on Name/identifier, internal for NVDA
	addon_name="espeakAdvanced",
	# Add-on summary/title, usually the user visible name of the add-on
	# The product name, the same in every language, so not translatable.
	addon_summary="eSpeak NG Advanced",
	# Add-on description
	# Translators: Long description to be shown for this add-on on add-on information from add-on store
	addon_description=_("""The eSpeak NG Advanced fork as an NVDA voice: the engine and voice data of the eSpeak NG Advanced Android app, with its pronunciation fixes for Indian languages and its newer upstream eSpeak NG fixes.
On 64-bit NVDA it can also read chosen languages with its own natural voices, downloaded from its settings.
It works like NVDA's built-in eSpeak NG, which stays available beside it, unchanged."""),
	# version
	addon_version="1.2.0",
	# Brief changelog for this version
	# Translators: what's new content for the add-on version to be shown in the add-on store
	addon_changelog=_("""Every natural voice of the Android app is now in the add-on, with the recommended voice of each language first.
Import voices you downloaded elsewhere, from the same files as the Android app: Piper, sherpa-onnx, MMS, tiny-voca and Kitten TTS 2. It asks for the language when the files do not say it.
New voice settings: reading pace (how long pauses are), smoother harmonics, audio enhancer, pauses before phrases, and reading Hindi written in English letters.
New natural voice settings: one speed for all natural voices, single letters read by the natural voice or by eSpeak, and options for text that mixes languages.
Natural voices start speaking sooner, leave shorter gaps between sentences, and switch language without waiting.
Loudness is more even between sentences and between voices, and voices take less memory.
Indian language voices that read their own script now speak; before, eSpeak read the text instead. They and the Indian English ones also read numbers themselves.
Arabic voices that need vowel marks now get them, and Lithuanian voices put the stress in the right place.
In the settings, choosing a language lands on the voice you use for it.
Samples stop when you close the settings or delete the voice, and "Delete all voices" shows the space really used."""),
	# Author(s)
	addon_author="animeshahilya",
	# URL for the add-on documentation support
	addon_url="https://github.com/animeshahilya/espeak-ng/tree/android/nvda-addon",
	# URL for the add-on repository where the source code can be found
	addon_sourceURL="https://github.com/animeshahilya/espeak-ng",
	# Documentation file name
	addon_docFileName="readme.html",
	# Minimum NVDA version supported (e.g. "2019.3.0", minor version is optional)
	addon_minimumNVDAVersion="2024.1",
	# Last NVDA version supported/tested (e.g. "2024.4.0", ideally more recent than minimum version)
	addon_lastTestedNVDAVersion="2026.3",
	# Add-on update channel (default is None, denoting stable releases,
	# and for development releases, use "dev".)
	# Do not change unless you know what you are doing!
	addon_updateChannel=None,
	# Add-on license such as GPL 2
	addon_license="GPL v2 or later (add-on code), GPL v3 or later (eSpeak NG)",
	# URL for the license document the ad-on is licensed under
	addon_licenseURL="https://www.gnu.org/licenses/old-licenses/gpl-2.0.html",
)

# Define the python files that are the sources of your add-on.
# You can either list every file (using ""/") as a path separator,
# or use glob expressions.
# For example to include all files with a ".py" extension from the "globalPlugins" dir of your add-on
# the list can be written as follows:
# pythonSources = ["addon/globalPlugins/*.py"]
# For more information on SCons Glob expressions please take a look at:
# https://scons.org/doc/production/HTML/scons-user/apd.html
pythonSources: list[str] = ["addon/synthDrivers/espeakAdvanced/*.py"]

# Files that contain strings for translation. Usually your python sources
i18nSources: list[str] = pythonSources + ["buildVars.py"]

# Files that will be ignored when building the nvda-addon file
# Paths are relative to the addon directory, not to the root directory of your addon sources.
# You can either list every file (using ""/") as a path separator,
# or use glob expressions.
excludedFiles: list[str] = ["**/__pycache__/*"]  # left by running the tests from the source tree

# Base language for the NVDA add-on
# If your add-on is written in a language other than english, modify this variable.
# For example, set baseLanguage to "es" if your add-on is primarily written in spanish.
# You must also edit .gitignore file to specify base language files to be ignored.
baseLanguage: str = "en"

# Markdown extensions for add-on documentation
# Most add-ons do not require additional Markdown extensions.
# If you need to add support for markup such as tables, fill out the below list.
# Extensions string must be of the form "markdown.extensions.extensionName"
# e.g. "markdown.extensions.tables" to add tables.
markdownExtensions: list[str] = []

# Custom braille translation tables
# If your add-on includes custom braille tables (most will not), fill out this dictionary.
# Each key is a dictionary named according to braille table file name,
# with keys inside recording the following attributes:
# displayName (name of the table shown to users and translatable),
# contracted (contracted (True) or uncontracted (False) braille code),
# output (shown in output table list),
# input (shown in input table list).
brailleTables: BrailleTables = {}

# Custom speech symbol dictionaries
# Symbol dictionary files reside in the locale folder, e.g. `locale\en`, and are named `symbols-<name>.dic`.
# If your add-on includes custom speech symbol dictionaries (most will not), fill out this dictionary.
# Each key is the name of the dictionary,
# with keys inside recording the following attributes:
# displayName (name of the speech dictionary shown to users and translatable),
# mandatory (True when always enabled, False when not).
symbolDictionaries: SymbolDictionaries = {}

# Custom speech dictionaries (distinct from symbol dictionaries above)
# Speech dictionary files reside in the speechDicts folder and are named `name.dic`.
# If your add-on includes custom speech (pronunciation) dictionaries (most will not), fill out this dictionary.
# Each key is the name of the dictionary,
# with keys inside recording the following attributes:
# displayName (name of the speech dictionary shown to users and translatable),
# mandatory (True when always enabled, False when not).
speechDictionaries: SpeechDictionaries = {}
