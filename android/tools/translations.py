#!/usr/bin/env python3
"""Checks the app's translations, and writes one from a numbered list.

  translations.py list                  English texts as "number|text"
  translations.py write LOCALE FILE     res/values-LOCALE/strings.xml from "number|text" lines
  translations.py check                 every full translation: missing texts, placeholders, quotes

Texts are numbered in the order of values/strings.xml, so write a list with
the same strings.xml it was made from. A plural is "number.quantity|text".
"What's new" stays English (it would go stale), and a text with nothing to
translate ("%s%%", "eSpeak") may be left out.
"""
import os
import re
import sys
import xml.etree.ElementTree as ET

RES = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "res")
# Locales that must translate every text; the others keep the few old eSpeak ones.
FULL = ["ar", "de", "es", "fr", "hi", "pt-rBR", "ru", "tr"]
# The quantities CLDR asks for in whole numbers, where they are not one + other.
QUANTITIES = {
    "ar": ["zero", "one", "two", "few", "many", "other"],
    "es": ["one", "many", "other"], "fr": ["one", "many", "other"], "it": ["one", "many", "other"],
    "pt": ["one", "many", "other"],
    "ru": ["one", "few", "many", "other"], "uk": ["one", "few", "many", "other"], "pl": ["one", "few", "many", "other"],
    "in": ["other"], "vi": ["other"], "ja": ["other"], "ko": ["other"], "zh": ["other"], "th": ["other"],
}
PLACEHOLDER = re.compile(r"%(?:\d+\$)?[sd]|%%")


def path(locale):
    return os.path.join(RES, "values" + ("-" + locale if locale else ""), "strings.xml")


def skipped(name):
    return name in ("whats_new_title", "whats_new_body", "whats_new_natural")


def neutral(text):
    """Nothing to translate: placeholders, signs and product names only."""
    return not isinstance(text, dict) and not re.search(
        r"[^\W\d_]", re.sub(r"\\n|SpeechPlayer|eSpeak|Klatt", "", PLACEHOLDER.sub("", text)))


def read(locale):
    """name -> text, or name -> {quantity: text}; as written in the file, escapes included."""
    out = {}
    for e in ET.parse(path(locale)).getroot():
        if e.get("translatable") == "false" or skipped(e.get("name", "")):
            continue
        if e.tag == "string":
            out[e.get("name")] = "".join(e.itertext())
        elif e.tag == "plurals":
            out[e.get("name")] = {i.get("quantity"): "".join(i.itertext()) for i in e}
    return out


def quantities(locale):
    return QUANTITIES.get(locale.split("-")[0], ["one", "other"])


def problems(locale, texts, english):
    for name, source in english.items():
        if name not in texts:
            if not neutral(source):
                yield f"{name}: missing"
            continue
        text = texts[name]
        if isinstance(source, dict):
            for q in quantities(locale):
                if q not in text:
                    yield f"{name}: no '{q}'"
            pairs = [(source["other"], t, q) for q, t in text.items()]
        else:
            pairs = [(source, text, "")]
        for s, t, q in pairs:
            want, got = sorted(PLACEHOLDER.findall(s)), sorted(PLACEHOLDER.findall(t))
            # "one", "two" and "zero" may say the number in words.
            if want != got and not (q in ("zero", "one", "two") and set(got) <= set(want)):
                yield f"{name} {q}: placeholders {got}, not {want}"
            if re.search(r"(?<!\\)['\"]", re.sub(r'^"(.*)"$', r"\1", t, flags=re.S)):
                yield f"{name} {q}: a quote without a backslash"
            if not t.strip():
                yield f"{name} {q}: empty"
    for e in ET.parse(path(locale)).getroot().iter("string-array"):
        yield f"{e.get('name')}: a list is not checked here; make its items texts and list them in arrays.xml"
    for name in texts:
        if name not in english:
            yield f"{name}: not in the English texts"


def escape(text):
    text = text.replace("&", "&amp;").replace("<", "&lt;")
    return re.sub(r"(?<!\\)(['\"])", r"\\\1", text)


def write(locale, source):
    english = read("")
    names = list(english)
    given = {}
    for line in open(source, encoding="utf-8"):
        line = line.rstrip("\n")
        if line.strip():
            number, text = line.split("|", 1)
            index, _, quantity = number.partition(".")
            name = names[int(index)]
            if quantity:
                given.setdefault(name, {})[quantity] = text
            else:
                given[name] = text
    formatted = {e.get("name") for e in ET.parse(path("")).getroot() if e.get("formatted") == "false"}
    lines = ["<?xml version=\"1.0\" encoding=\"utf-8\"?>", "<resources>"]
    for name in names:
        text = given.get(name)
        if isinstance(text, dict):
            # Spanish, French and Portuguese "many" is for whole millions.
            for q in (set(quantities(locale)) - set(text)) & {"many"}:
                text[q] = text["other"]
            lines.append(f'  <plurals name="{name}">')
            lines += [f'    <item quantity="{q}">{escape(t)}</item>' for q, t in text.items()]
            lines.append("  </plurals>")
        elif text is not None:
            extra = ' formatted="false"' if name in formatted else ""
            lines.append(f'  <string name="{name}"{extra}>{escape(text)}</string>')
    lines.append("</resources>")
    os.makedirs(os.path.dirname(path(locale)), exist_ok=True)
    with open(path(locale), "w", encoding="utf-8", newline="\n") as f:
        f.write("\n".join(lines) + "\n")
    return report([locale])


def report(locales):
    english, bad = read(""), 0
    for locale in locales:
        found = list(problems(locale, read(locale), english))
        bad += len(found)
        print(f"{locale or 'English'}: {len(found)} problems" + "".join("\n  " + p for p in found[:40]))
    return 1 if bad else 0


def main(args):
    sys.stdout.reconfigure(encoding="utf-8")
    if args[:1] == ["list"]:
        for i, (_, text) in enumerate(read("").items()):
            if isinstance(text, dict):
                for q, t in text.items():
                    print(f"{i}.{q}|{t}")
            elif not neutral(text):
                print(f"{i}|{text}")
        return 0
    if args[:1] == ["write"] and len(args) == 3:
        return write(args[1], args[2])
    if args == ["check"]:
        return report([""] + FULL)
    print(__doc__)
    return 2


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
