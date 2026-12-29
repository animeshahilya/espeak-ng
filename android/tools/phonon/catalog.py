#!/usr/bin/env python3
"""Writes assets/piper/phonon_voices.json: Phonon's voices, served by their makers.

  catalog.py          fetches the files' sizes and checksums (about 75 MB) and writes the list

Each file is pinned to a commit and its MD5, so a change on Gradium's side cannot reach the
app: to take a newer version, change the revisions here and run it again. The descriptions are
shortened from Gradium's own; a voice without one was not described by them.
"""
import hashlib
import json
import os
import urllib.request
from concurrent.futures import ThreadPoolExecutor

HUB = "https://huggingface.co/"
MODEL = "gradium/phonon-31m-en/resolve/92741c5b07d085ff840e26fea8ce43110b87852f/"
VOICES = "gradium/phonon-voices/resolve/6eb682034a8b7ddf8b0cc14664975b93f1bcb403/"
OUT = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "..", "assets", "piper", "phonon_voices.json")
COUNTRIES = {"US": "United States", "GB": "United Kingdom", "": "Characters"}

# region, name in the app, Gradium's id, its recording (samples/31m/en/...), how it sounds
LIST = [
    ("US", "hadley", "bXwrkHhURL1VFJdG", "en-us/female/5_hadley", "Calm and kind woman, very clear"),
    ("US", "harper", "4SZHfMpw-p46Ywgs", "en-us/female/4_harper", "Modern, confident and friendly woman"),
    ("US", "zoey", "NbpkqMVS3CJeq2j8", "en-us/female/1_zoey", "Playful, upbeat woman"),
    ("US", "juniper", "NIWIOv5vTi5eRMj8", "en-us/female/2_juniper", "Cheerful young woman with a full sound"),
    ("US", "everly", "vjFyp2BcCyTlUmYb", "en-us/female/3_everly", "Soft, relaxed woman"),
    ("US", "delia", "nGzMHMPAWGaJFHOo", "en-us/female/6_delia", "Low, steady woman, to the point"),
    ("US", "marlowe", "Bla6SbVMczYnOhfK", None, "Woman"),
    ("US", "brooklyn", "D6COLz20Hw7uh3UK", None, "Woman"),
    ("US", "trevor", "0zLApsZfVLLNaEGl", "en-us/male/3_trevor", "Lively man, medium-low and clear"),
    ("US", "preston", "qIxlZ7Ei8KvWlyQH", "en-us/male/5_preston", "Focused, steady man"),
    ("US", "easton", "LMDIYE0Oa377Qh6Z", "en-us/male/1_easton", "Punchy young man, close to the microphone"),
    ("US", "micah", "40QrMVgAxFiUnP9f", "en-us/male/2_micah", "Bright young man, full of energy"),
    ("US", "russell", "_6Aslh2DxfmnRLmP", "en-us/male/4_russell", "Energetic coach"),
    ("US", "miles", "d9XCyhjo4JhkHF1d", "en-us/male/6_miles", "Resonant young man with a wide range"),
    ("US", "sterling", "6MFfc37kq0sBjBjy", None, "Man"),
    ("GB", "maeve", "6PWnV0Nq4wu7RVBT", "en-gb/female/1_maeve", "Quick, attentive woman with a smile"),
    ("GB", "freya", "GgfEkEJtxZR7gnpy", "en-gb/female/2_freya", "Young, glossy and fast"),
    ("GB", "pippa", "uem82D50GRv2Dwma", "en-gb/female/3_pippa", "Confident, upbeat woman"),
    ("GB", "elodie_rose", "y9bQqIDnyxwqK01t", "en-gb/female/4_elodie_rose", "Young woman, crisp and eager"),
    ("GB", "imogen", "gDT1nz7Ie36ZhL-C", "en-gb/female/5_imogen", "Bubbly, friendly woman"),
    ("GB", "lottie", "m9MxpY6IUGXtWp76", "en-gb/female/6_lottie", "Bright, crisp young woman with a wide range"),
    ("GB", "bryony", "gfP44RlHwr2kEwk7", "en-gb/female/7_bryony", "Rich, relaxed woman, close to the microphone"),
    ("GB", "tilly", "4rdlkbxRv4m3UQTW", None, "Woman"),
    ("GB", "alfie", "X6NceqF285Gr04gb", "en-gb/male/1_alfie", "Punchy, crisp young man"),
    ("GB", "hugh", "YyKcxPG7iIgS3jsK", "en-gb/male/2_hugh", "Soft, airy and sincere man"),
    ("GB", "edwin", "zUCxzrOrugTSis03", "en-gb/male/3_edwin", "Firm, tidy and efficient man"),
    ("GB", "spencer", "JOW0vchyswkQUMDS", "en-gb/male/4_spencer", "Light, slow and patient man"),
    ("GB", "toby", "dME3IWyZBvmh1n1q", "en-gb/male/5_toby", "Attentive, friendly man"),
    ("GB", "teddy", "Zn7g6NxLqXlJb7Qi", "en-gb/male/6_teddy", "Quick, firm young man"),
    ("GB", "reuben", "CF0NgaMwHMMrHZn0", None, "Man"),
    ("", "captain_silas_blackwater", "xPDpsV3F592srkjA", "characters/captain_silas_blackwater", "Old pirate, deep and gravelly"),
    ("", "morwenna_of_the_deep", "nOykTmcH9ydsGGIc", "characters/morwenna_of_the_deep", "Sea woman, low, husky and slow"),
    ("", "old_mortlake", "lX3LavMNdlIbgEHH", "characters/old_mortlake", "Elderly gravedigger, raspy"),
    ("", "azgorath", "dGyGDKo2osj7h3s7", "characters/azgorath", "Ancient demon, extremely deep"),
    ("", "fennick_the_young_elf", "cXoIXJ2llS8S0WOW", "characters/fennick_the_young_elf", "Curious elf boy"),
    ("", "the_thing_under_the_stairs", "GXaSqMEmOg12OIYb", "characters/the_thing_under_the_stairs", "Quiet, growling monster"),
    ("", "vyrmathrax_the_ancient", "xO8xQo3BrB8FuI6J", "characters/vyrmathrax_the_ancient", "Old dragon, very low and slow"),
    ("", "grub_the_ogre", "cYtsRSxV5q9IMehn", "characters/grub_the_ogre", "Gruff, good-natured ogre"),
    ("", "master_aldric", "gSgG5Tor0GPEnqzC", "characters/master_aldric", "Wise old wizard, warm"),
    ("", "the_snow_queen", "NIWoEurJHMJjyUTe", "characters/the_snow_queen", "Cool, elegant queen"),
    ("", "sir_bramwell", "y2eiKxtQo2B67deU", "characters/sir_bramwell", "Pompous knight, booming"),
    ("", "fairy_godmother", "QXNr0SvkukLB4wPq", "characters/fairy_godmother", "Warm older woman, soothing"),
]


def described(path):
    with urllib.request.urlopen(HUB + path, timeout=120) as r:
        data = r.read()
    return {"path": path, "size_bytes": len(data), "md5_digest": hashlib.md5(data).hexdigest()}


def main():
    with ThreadPoolExecutor(6) as pool:
        model, config, tokenizer = pool.map(described, [MODEL + "model.q8.gguf", MODEL + "config.json", MODEL + "tokenizer.json"])
        voices = list(pool.map(described, [VOICES + "voices/" + v[2] + ".safetensors" for v in LIST]))
    out = {}
    for (region, name, voice_id, sample, sound), voice in zip(LIST, voices):
        code = "en_" + region if region else "en"
        key = f"{code}-phonon_{name}-q8"
        language = {"code": code, "family": "en", "region": region, "name_native": "English",
                    "name_english": "English", "country_english": COUNTRIES[region]}
        files = {"phonon.json": config, "tokenizer.json": tokenizer, "voice.bin": voice}
        out[key] = {
            "key": key, "name": "phonon_" + name, "language": language, "quality": "medium", "num_speakers": 1,
            "base_url": HUB, "source": "Gradium", "license": "Apache-2.0", "description": sound,
            # A string: its checksum must not depend on how a phone writes JSON.
            "config": json.dumps({"phoneme_type": "phonon", "dataset": "phonon_" + name,
                                  "audio": {"sample_rate": 24000, "quality": "medium"}, "language": language,
                                  "phonon": {"files": files}}, separators=(",", ":")),
            "files": {model["path"]: {k: model[k] for k in ("size_bytes", "md5_digest")}},
            "extra_files": {n: {k: f[k] for k in ("size_bytes", "md5_digest")} for n, f in files.items()},
        }
        if sample:
            line = "line_1" if not region else "support_04"
            out[key]["sample"] = f"{VOICES}samples/31m/en/{sample}_{voice_id}/{line}.ogg"
    with open(OUT, "w", encoding="utf-8", newline="\n") as f:
        json.dump(out, f, ensure_ascii=False, indent=1)
        f.write("\n")
    print(len(out), "voices,", os.path.getsize(OUT), "bytes")


if __name__ == "__main__":
    main()
