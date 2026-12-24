# NVDA add-on: measurements and history

The rules that hold now are in [CLAUDE.md](../CLAUDE.md), "NVDA add-on".

- Downloads (2026-12-09): `naturalStore` asks IPv4 and IPv6 addresses at once
  (`_resolve`, its own urllib opener, nothing global): on the user's network the
  AAAA lookup for GitHub hosts (they have none) took 11.6 s, so a 20 KB sample
  took 24 s (github.com + release-assets) and a 17 MB voice 24.7 s; now 0.6-1.1 s
  and 1.9 s. ONNX Runtime's place in its NuGet package is pinned (`ORT_AT`, beside
  the SHA-256) and read in 4 parallel ranges (`_fetch_range`): 11.3 -> 3.8 s.
  Voice files are hashed while they download.
- Tested inside real NVDA 2026.3.2 x64 (2026-12-09, a throwaway config with a
  harness global plugin: `nvda.exe -r -c <cfg>` via Start-Process/ShellExecute -
  Git Bash cannot start the uiAccess exe; the harness restarts the normal NVDA
  with ShellExecuteW "-r"). Core Ultra 7 258V, first audio: eSpeak 4 ms; Amy
  phrase 48 ms, repeat 5 ms (cache); Kitten phrase 75 -> 3 ms; sentences Amy 102,
  Kitten 153, Hindi Kitten 136 ms; index callbacks, mixed scripts, lone letters,
  style, voice speed, switching off all as expected, log clean. It found a stop
  bug, fixed: after a cancel the rest of a chunk was still fed to NVDA's stopped
  player, which restarted it (audio after Control); `Engine._speak` now checks
  `stopped()` before every feed. Threads: 4 (= the P-cores here) is right; 6 gained
  10-20 ms, 8 (with the LP E-cores) was 1.5x slower.
- Voice check (2026-12-04): `tests/checkNatural.py` installs voices into a scratch folder, speaks each
kind and compares levels with eSpeak; 2026-12-04 all 10 kinds/languages
tested were transcribed correctly (Parakeet/Omnilingual), renders 5-60x real
time on the PC. The driver was also run on NVDA 2026.3.2's own
`espeak.py`/`_espeak.py` with stub NVDA modules (mixed parts, indexes, one
done, cancel), not yet inside a real NVDA.
- Review of 2026-12-24 (Core Ultra 7 258V). Found by reading, each reproduced and
  now tested: voices never updated; a failed download again deleted the working
  voice; a loaded voice waited for another one's load (651 ms, now 49); the
  settings page waited for a whole download (`language_codes` took its lock);
  the treble cut and gain started anew in every streamed piece; MCI closes a device
  only for the thread that opened it (error 263 from a `threading.Timer`).
  Stress: two runs of 40 s of random speech, stops, deletes, updates and settings
  on the real engine, no error and nothing left open. Inside NVDA 2026.3.3: phrase 37 ms,
  repeat 4 ms, sentence 53 ms, main thread held 1 ms at most.
- ONNX Runtime options measured then, no gain in any: no arena shrinkage (same
  speed, 170-200 MB more memory), memory pattern, denormals as zero, spinning between
  runs, 3 threads (slower). Over 95% of a phrase's time is the model itself.
  A Kitten voice takes 0.5 s to load because its folded copy is not kept on disk (67 MB).
