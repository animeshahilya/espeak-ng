#!/usr/bin/env python3
"""Writes assets/piper/phonon_voices.json, Phonon's English voices, served by their makers, and
phonon_languages.json, those of 14 other languages.

  catalog.py          fetches the files' sizes and checksums (about 1.2 GB) and writes the lists

Gradium's models of other languages are CC BY-NC 4.0, so their voices are in the app's "Personal and
non-commercial voices". Gradium hands them out to logged-in people only; the licence lets anyone
pass them on, and they come from ModelScope's copy, whose small files are Gradium's byte for byte
(compared by git checksum) and whose models have the same size. The voices are Gradium's own.

Each file is pinned to a commit and its MD5, so a change on Gradium's side cannot reach the
app: to take a newer version, change the revisions here and run it again. The descriptions are
shortened from Gradium's own; a voice without one was not described by them.
"""
import hashlib
import json
import os
import unicodedata
import urllib.request
from concurrent.futures import ThreadPoolExecutor

HUB = "https://huggingface.co/"
MODEL = "gradium/phonon-31m-en/resolve/92741c5b07d085ff840e26fea8ce43110b87852f/"
VOICES = "gradium/phonon-voices/resolve/6eb682034a8b7ddf8b0cc14664975b93f1bcb403/"
MIRROR = "https://modelscope.cn/models/"
ASSETS = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "..", "assets", "piper")
OUT = os.path.join(ASSETS, "phonon_voices.json")
OTHERS = os.path.join(ASSETS, "phonon_languages.json")
COUNTRIES = {"US": "United States", "GB": "United Kingdom", "": "Characters"}

CACHE = os.environ.get("PHONON_CACHE")  # a folder: files in it are not fetched again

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


def described(path, base=HUB):
    kept = os.path.join(CACHE, path.replace("/", "_")) if CACHE else None
    if kept and os.path.exists(kept):
        with open(kept, "rb") as f:
            data = f.read()
    else:
        with urllib.request.urlopen(base + path, timeout=300) as r:
            data = r.read()
            assert len(data) == int(r.headers.get("Content-Length") or len(data)), path
        if kept:
            with open(kept, "wb") as f:
                f.write(data)
    return {"path": path, "size_bytes": len(data), "md5_digest": hashlib.md5(data).hexdigest()}


# How each voice of the other languages sounds, by its name without accents
SOUNDS = dict(line.split("|") for line in """
Noa|Glossy, confident young woman, fast and warm
Lucia-Sol|Bouncy, chipper young woman
Candela|Enthusiastic, bubbly young woman
Celia|Light young woman with firm consonants
Alba|Sweet, expressive young woman
Alicia|Soft, resonant woman, settling low
Marcos|Confident, upbeat man
Borja|Resonant, punchy young man
Iker|Easy-going, friendly man
Nuno|Resonant, relaxed man with a playful lift
Izan|Crisp, energetic young man
Guillermo|Low, resonant and sincere man
Rebeca|Full, grounded young woman with crisp edges
Regina|Confident, upbeat woman
Danae|Sparky, light young woman with a brisk rhythm
Azucena|Older woman, low and calm, clear at high speed
Jimena|Crisp, sparky young woman
Ximena|Playful, expressive woman
Lalo|Full, round young man
Aldo|Energetic young man, close to the microphone
Yael|Close, ringing young man with a grin
Ulises|Low, resonant and settled man
Leonel|Velvety, even man
Nico|Sparky young man, clear and brisk
Nele|Round, open woman with an easy rhythm
Jette|Upbeat, girlish young woman
Annika|Sparky, attentive woman
Jule|Open, cheerful young woman, high and airy
Lotta|High, energetic young woman
Josefine|Round, even and sincere woman
Anton|Vibrant, engaging man
Mirko|Punchy young man with hard edges
Mats|Sparky, attentive man
Henrik|Easy-going, friendly man
Leon|Bright, welcoming man
Mika|Punchy, firm young man
Noemie|Warm, playful and quick young woman
Coralie|Sweet, airy and fast young woman
Tiphaine|Round, low and even woman with crisp consonants
Maelys|Energetic, welcoming young woman
Orianne|Airy, high and sincere woman
Solene|Bright, high and lively young woman
Augustin|Curious, animated man
Arnaud|Low, firm and quick man
Jules|Lively, expressive man
Baptiste|Lively man with a playful edge
Lucien|Round, settled man
Marius|Energetic, confident man
Manuela-Lu|Bright, chirpy young woman
Isadora|Upbeat, girlish young woman
Debora|Low, resonant and firm woman
Rafaela|Spirited young woman, clear as a bell
Clarice|Older woman, deep and quietly firm
Flavia|Compact, focused woman with crisp consonants
Davi|Confident, upbeat man
Igor|Lively, quick and tidy man
Kaua|Sparky, brisk young man
Vitor|Lean, focused man
Otavio|Older man, low and settled
Marcelo|Low, firm and sure man
Ninon|Round, lively woman with quiet humour
Nerea|Round, relaxed woman
Svea|Sparky young woman, clear and brisk
Lilou|Buoyant, tender young woman
Helene|Older woman, deep and steady, clear at high speed
Giulia|Confident young woman, slightly rough
Martina|Soft, gentle and cheerful young woman
Francesca|Light, airy and calm young woman
Luca|Steady, dry and direct man
Matteo|Light, high and confident man
Corrado|Calm, slightly husky man
Asma|Bright, clear and smooth young woman
Zainab|Dark, calm young woman
Tala|Slightly husky, low and friendly young woman
Ammar|Warm, round and patient man
Bilal|Warm, polite and composed man
Suhaib|Slightly rough, friendly man
Neha|Soft, gentle and calm young woman
Priya|Bright, direct young woman, lower than most
Shreya|Breathy, unhurried young woman
Siddharth|Warm, rich and friendly man
Aditya|Deep, dry and direct man
Rahul|Soft, steady and warm man
Mattias|Calm, fairly high and even man
Gustav|Warm, clear man, higher than most
Fredrik|Low, steady and calm man
Yerin|Friendly, silky young woman
Mijin|Light, high and conversational woman
Hyesun|Low, composed and crisp woman
Hyunwoo|Slightly husky, gentle man
Jinwoo|Measured, attentive man
Kyungmin|Deep, calm man
Karolina|Friendly, silky and steady young woman
Marta|Relaxed, conversational woman
Natalia|Unhurried, natural woman
Pawel|Patient, fairly high man
Lukasz|Poised storyteller, a man
Michal|Low, composed man
Ingrid|Easygoing, high and lively woman
Eva|Attentive, upbeat and high young woman
Annemiek|Crisp, composed woman
Thijs|Calm, patient and high man
Rutger|Measured, reassuring man
Maarten|Low, silky and even man
Lovisa|Warm, clear and smooth young woman
Maja|Bright, crisp and calm young woman
Saga|Slightly low, patient young woman
Emmi|Cheerful, bright and crisp young woman
Aino|Bright, dry and direct young woman
Sami|Rich, calm man, fairly high
Petri|Calm, silky and steady man
Juha|Soft, breathy and calm man
Hanne|Warm, clear and smooth young woman
Marte|Bright, round young woman
Eirik|Low, dry and calm man
Morten|Warm, clear and smooth man
Kjetil|Calm, rough man
Yui|Calm, direct young woman, lower than most
Rina|Bright, direct young woman
Haruka|Cheerful young woman with a dark, full tone
Kenji|Light, soft and gentle man
Takumi|High, slightly rough man
Haruto|Warm, low and clear man
""".strip().splitlines())
# ModelScope's commit of each language's model
MODELS = {
    "ar": "a4e4c8a8a1a850615f1a3f7c620ff30880179f2b",
    "de": "d5b9c147361e07b010c3354a61c8e5df5514b1e2",
    "es": "8a0d7b6b9aeedee7a9550081ac0a1e63bd11f3c5",
    "fi": "739156443a79cde138f291536f930382eff652e0",
    "fr": "619a2d67aaff4860d2687f8618ffb34db9c123bb",
    "hi": "006f522e81bd9d378a011cad95bb152448628fa3",
    "it": "d482ee2ed4d4d40a1e2660abaf82e8f0f55d8e1f",
    "ja": "c27d22591ee3dc171870a28aff4394c8346ad46c",
    "ko": "b22c4e7138516b47b2b55de53794b1fcb9be876b",
    "nl": "5c716c726c9dfdb9bf77b29d1a0c66df119594e1",
    "no": "901fb8a82ac0b92f6007931272351158469f2e8f",
    "pl": "d18464dcf0c9f1654f78343ba190b03bf11d0fa1",
    "pt": "aae0e996155672a1345c2cf4b8b26c53aee90f02",
    "sv": "1d6f64067ed60903030695c1e1d19fc67d00bdeb",
}
NAMES = {"ar": ("Arabic", "العربية"), "de": ("German", "Deutsch"), "es": ("Spanish", "Español"), "fi": ("Finnish", "Suomi"),
         "fr": ("French", "Français"), "hi": ("Hindi", "हिन्दी"), "it": ("Italian", "Italiano"), "ja": ("Japanese", "日本語"),
         "ko": ("Korean", "한국어"), "nl": ("Dutch", "Nederlands"), "no": ("Norwegian", "Norsk"), "pl": ("Polish", "Polski"),
         "pt": ("Portuguese", "Português"), "sv": ("Swedish", "Svenska")}
PLACES = {"DE": "Germany", "ES": "Spain", "MX": "Mexico", "FI": "Finland", "FR": "France", "IN": "India", "IT": "Italy",
          "JP": "Japan", "KR": "South Korea", "NL": "Netherlands", "NO": "Norway", "PL": "Poland", "BR": "Brazil",
          "SE": "Sweden", "": ""}


def entry(language, name, sound, license_, base, model, files, sample):
    key = f"{language['code']}-phonon_{name}-q8"
    out = {
        "key": key, "name": "phonon_" + name, "language": language, "quality": "medium", "num_speakers": 1,
        "base_url": base, "source": "Gradium", "license": license_, "description": sound,
        # A string: its checksum must not depend on how a phone writes JSON.
        "config": json.dumps({"phoneme_type": "phonon", "dataset": "phonon_" + name,
                              "audio": {"sample_rate": 24000, "quality": "medium"}, "language": language,
                              "phonon": {"files": files}}, separators=(",", ":")),
        "files": {model["path"]: {k: model[k] for k in ("size_bytes", "md5_digest")}},
        "extra_files": {n: {k: f[k] for k in ("size_bytes", "md5_digest")} for n, f in files.items()},
    }
    if sample:
        out["sample"] = sample
    return key, out


def write(path, out):
    with open(path, "w", encoding="utf-8", newline="\n") as f:
        json.dump(out, f, ensure_ascii=False, indent=1)
        f.write("\n")
    print(len(out), "voices,", os.path.getsize(path), "bytes")


def samples():
    """{voice id: its recording's path} of the other languages."""
    with urllib.request.urlopen(HUB + VOICES + "voices.jsonl", timeout=120) as r:
        listed = [v for v in map(json.loads, r.read().decode("utf-8").splitlines()) if v["language"] != "en"]
    found = {}
    for language in MODELS:
        url = f"{HUB}api/models/gradium/phonon-voices/tree/{VOICES.split('/')[3]}/samples/{language}?recursive=true&limit=1000"
        with urllib.request.urlopen(url, timeout=120) as r:
            for f in json.load(r):
                for v in listed:
                    if f["path"].endswith(v["voice_id"] + ".ogg"):
                        found[v["voice_id"]] = VOICES + f["path"]
    return listed, found


def other_languages():
    listed, recordings = samples()
    with ThreadPoolExecutor(6) as pool:
        models = {}
        for language, commit in MODELS.items():
            base = f"gradium/phonon-40m-{language}/resolve/{commit}/"
            models[language] = [pool.submit(described, base + n, MIRROR) for n in ("model.q8.gguf", "config.json", "tokenizer.json")]
        voices = list(pool.map(described, [VOICES + v["filename"] for v in listed]))
        models = {language: [f.result() for f in files] for language, files in models.items()}
    out = {}
    for v, voice in zip(listed, voices):
        plain = unicodedata.normalize("NFKD", v["name"].replace("ł", "l").replace("Ł", "L")).encode("ascii", "ignore").decode()
        family, _, region = v["locale"].upper().partition("-")
        family = family.lower()
        english, native = NAMES[family]
        language = {"code": family + ("_" + region if region else ""), "family": family, "region": region,
                    "name_native": native, "name_english": english, "country_english": PLACES[region]}
        model, config, tokenizer = models[family]
        key, made = entry(language, plain.lower().replace("-", "_"), SOUNDS[plain], "CC BY-NC 4.0", MIRROR, model,
                          {"phonon.json": config, "tokenizer.json": tokenizer, "voice.bin": voice}, recordings.get(v["voice_id"]))
        assert key not in out, key
        out[key] = made
    write(OTHERS, out)


def main():
    other_languages()
    with ThreadPoolExecutor(6) as pool:
        model, config, tokenizer = pool.map(described, [MODEL + "model.q8.gguf", MODEL + "config.json", MODEL + "tokenizer.json"])
        voices = list(pool.map(described, [VOICES + "voices/" + v[2] + ".safetensors" for v in LIST]))
    out = {}
    for (region, name, voice_id, sample, sound), voice in zip(LIST, voices):
        code = "en_" + region if region else "en"
        language = {"code": code, "family": "en", "region": region, "name_native": "English",
                    "name_english": "English", "country_english": COUNTRIES[region]}
        line = "line_1" if not region else "support_04"
        key, made = entry(language, name, sound, "Apache-2.0", HUB, model,
                          {"phonon.json": config, "tokenizer.json": tokenizer, "voice.bin": voice},
                          f"{VOICES}samples/31m/en/{sample}_{voice_id}/{line}.ogg" if sample else None)
        out[key] = made
    write(OUT, out)


if __name__ == "__main__":
    main()
