#!/usr/bin/env python3
"""Rebuild the "Better pronunciation" dictionary sources (dictsource/better/).

Each improved dictionary is this fork's own source for that language plus the
dictionary part of upstream eSpeak NG pull requests that are not merged yet
(dictsource/better/patches/<PR>.diff, applied in PR-number order). The engine
loads "<name>-better" only while Better pronunciation is on; off, every voice
reads as NVDA's eSpeak does.

  update_better_dicts.py            rebuild dictsource/better/ from the patches
  update_better_dicts.py --check    exit 1 if the committed copies are stale
  update_better_dicts.py --add N    take PR N's dictionary changes into patches/

Run it after changing a dictionary that has a better copy (its languages are
the files in dictsource/better/), or the copy keeps the old base.
"""
import os, re, shutil, subprocess, sys, tempfile, urllib.request

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), '..', '..'))
DSRC = os.path.join(ROOT, 'dictsource')
BETTER = os.path.join(DSRC, 'better')
PATCHES = os.path.join(BETTER, 'patches')
KINDS = ('rules', 'list', 'listx', 'emoji')


def patch_files(path):
    return re.findall(r'^diff --git a/(\S+) b/', open(path, encoding='utf-8').read(), re.M)


def base_path(rel):
    """dictsource/extra/ru_listx and dictsource/ru_list both live in the base."""
    return os.path.join(ROOT, rel.replace('/', os.sep))


def build(out_dir):
    patches = sorted((f for f in os.listdir(PATCHES) if f.endswith('.diff')), key=lambda f: int(f.split('.')[0]))
    touched = sorted({f for p in patches for f in patch_files(os.path.join(PATCHES, p))})
    with tempfile.TemporaryDirectory() as tmp:
        for rel in touched:
            os.makedirs(os.path.dirname(os.path.join(tmp, rel)), exist_ok=True)
            shutil.copyfile(base_path(rel), os.path.join(tmp, rel))
        for p in patches:
            r = subprocess.run(['git', 'apply', '--whitespace=nowarn', '-C1', os.path.join(PATCHES, p)],
                               cwd=tmp, capture_output=True, text=True)
            if r.returncode != 0:
                sys.exit(f'{p} no longer applies to this fork: {r.stderr.strip()}')
        os.makedirs(out_dir, exist_ok=True)
        for rel in touched:
            name = os.path.basename(rel)  # extra/ru_listx -> ru_listx
            shutil.copyfile(os.path.join(tmp, rel), os.path.join(out_dir, name))
    return {os.path.basename(r) for r in touched}


def add(n):
    url = f'https://patch-diff.githubusercontent.com/raw/espeak-ng/espeak-ng/pull/{n}.diff'
    text = urllib.request.urlopen(url, timeout=60).read().decode('utf-8')
    parts = re.split(r'(?m)^(?=diff --git )', text)
    keep = [p for p in parts if re.match(r'diff --git a/dictsource/(extra/)?[a-z_]+_(%s) ' % '|'.join(KINDS), p)]
    if not keep:
        sys.exit(f'PR {n} changes no dictionary source')
    os.makedirs(PATCHES, exist_ok=True)
    open(os.path.join(PATCHES, f'{n}.diff'), 'w', encoding='utf-8', newline='').write(''.join(keep))


def main():
    args = sys.argv[1:]
    if args[:1] == ['--add']:
        for n in args[1:]:
            add(n)
        args = []
    if args == ['--check']:
        with tempfile.TemporaryDirectory() as tmp:
            names = build(tmp)
            stale = [n for n in names if not os.path.exists(os.path.join(BETTER, n)) or
                     open(os.path.join(tmp, n), 'rb').read() != open(os.path.join(BETTER, n), 'rb').read()]
        if stale:
            sys.exit('stale: ' + ', '.join(sorted(stale)) + ' (run update_better_dicts.py)')
        return
    for f in os.listdir(BETTER):
        if re.match(r'[a-z_]+_(%s)$' % '|'.join(KINDS), f):
            os.remove(os.path.join(BETTER, f))
    names = build(BETTER)
    print('rebuilt:', ' '.join(sorted(names)))


if __name__ == '__main__':
    main()
