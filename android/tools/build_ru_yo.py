#!/usr/bin/env python3
"""Rebuild dictsource/better/ru-yo.bin: Russian words that must have ё, usually typed with е.

  build_ru_yo.py yo_words.json.gz yo_homographs.json.gz

Both from https://huggingface.co/TTSBard/ruaccent-tiny-compact (MIT), folder dictionary/, commit
d15ef3599d2e257bf97ba0949b64a1b1c18506a7. A word that is also right with е is left out.

Format, read by RestoreYo in dictionary.c: "YO1\\0", little-endian block count and block offsets
(from the start of the file), then blocks of 16 words sorted as if ё were е. A word is
0x40 + the letters it shares with the one before, then the rest: а-я 1-32, ё 33. 0 ends a block.
"""
import gzip, json, os, re, struct, sys

OUT = os.path.join(os.path.dirname(os.path.abspath(__file__)), '..', '..', 'dictsource', 'better', 'ru-yo.bin')


def main(words, both):
    words, both = (json.load(gzip.open(p)) for p in (words, both))
    keep = {}
    for e, yo in words.items():
        if e not in both and re.fullmatch('[а-яё]{2,60}', yo) and 'ё' in yo and yo.replace('ё', 'е') == e:
            keep[e] = yo
    code = lambda w: bytes(33 if c == 'ё' else ord(c) - 0x42f for c in w)
    blocks, order = [], sorted(keep)
    for i in range(0, len(order), 16):
        out, prev = bytearray(), b''
        for e in order[i:i + 16]:
            w, n = code(keep[e]), 0
            while n < min(len(w), len(prev)) and w[n] == prev[n]:
                n += 1
            out += bytes([0x40 + n]) + w[n:]
            prev = w
        blocks.append(bytes(out) + b'\0')
    at, offsets = 8 + 4 * len(blocks), []
    for b in blocks:
        offsets.append(at)
        at += len(b)
    with open(OUT, 'wb') as f:
        f.write(b'YO1\0' + struct.pack('<I%dI' % len(blocks), len(blocks), *offsets) + b''.join(blocks))
    print(len(order), 'words,', at, 'bytes')


if __name__ == '__main__':
    main(*sys.argv[1:])
