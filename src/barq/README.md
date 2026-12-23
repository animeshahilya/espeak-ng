# Barq

Arabic vowel marks (tashkeel), vendored from
https://github.com/PlanetBlindTech/barq at commit
fa314b09024289d3c1283ae2dc044014d0be6753 (2026-12-20), GPL v3 or later.
Only the library is here: no command line, C API, JNI or prebuilt binaries.
The model (`models/barq.tash`) is downloaded with the voices that use it.

`barq.cpp` / `barq.h` are ours: a small C interface that never throws.

Changes to Barq's own code, both found with AddressSanitizer on random input:

- `is_short_prep_pron` read a third letter of two-letter words.
- `override_cands` is a `std::deque`: code keeps references into it while
  adding to it, which a `std::vector` frees when it grows.

When updating, apply both again and repeat the random-input run.
