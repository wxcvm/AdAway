"""Check same-package preview downgrade floor; no signing or network."""
import argparse
import json
from pathlib import Path
import re

BASE = 'https://github.com/wxcvm/AdAway/releases/download/'
PACKAGE = 'com.wxcvm.Adaway'
TARGETS = {'arm64-v8a': ('arm64',30,'ADBlock-latest.apk'),
           'x86_64': ('x86_64',30,'ADBlock-x86_64.apk'),
           'riscv64': ('riscv64',35,'ADBlock-riscv64.apk')}
ENTRY = ('downloadUrl','sha256','sourceCommit','packageName','minSdk','nativeAbi','version','versionCode')

def require(ok, why):
    if not ok:
        raise ValueError(why)

def parse(raw):
    def unique(pairs):
        out = {}
        for k, v in pairs:
            require(k not in out, 'Duplicate manifest key')
            out[k] = v
        return out
    require(len(raw) <= 131072, 'Oversized manifest')
    doc = json.loads(raw, object_pairs_hook=unique, parse_constant=lambda _: require(False, 'Invalid JSON constant'))
    require(type(doc) is dict, 'Expected JSON object')
    return doc

def code(v):
    require(type(v) is int and 0 < v <= 2147483647, 'Invalid versionCode')
    return v

def matches(v, reg):
    return type(v) is str and re.fullmatch(reg, v) is not None

def verify(doc, channel):
    version, tag, commit = (doc.get(k) for k in ('version','tag','sourceCommit'))
    pattern = r'[0-9]+\.[0-9]+\.[0-9]+\.[0-9]+' if channel == 'stable' else r'[0-9]+\.[0-9]+\.[0-9]+-preview\.[0-9]+'
    require(doc.get('channel') == channel and matches(version, pattern) and matches(commit, '[0-9a-f]{40}'), 'Invalid '+channel+' identity')
    require(tag == version if channel == 'stable' else matches(tag, r'progress-android-[0-9]{8}\.[0-9]+'), 'Invalid immutable tag')
    entries = doc.get('artifacts')
    require(type(entries) is dict and entries.keys() == TARGETS.keys(), 'Expected all three known ABIs')
    n = code(doc.get('versionCode'))
    for abi, (slug,sdk,stable_name) in TARGETS.items():
        row = entries[abi]
        name = stable_name if channel == 'stable' else f'AdAway-preview-{slug}.apk'
        require(type(row) is dict and row.get('nativeAbi') == abi and type(row.get('minSdk')) is int and row['minSdk'] == sdk
                and row.get('packageName') == PACKAGE and row.get('downloadUrl') == f'{BASE}{tag}/{name}'
                and row.get('sourceCommit') == commit and matches(row.get('sha256'),'[0-9a-f]{64}'), 'Untrusted artifact identity: '+abi)
        require((row.get('version'), code(row.get('versionCode'))) == (version,n), 'ABI version/code differs')
    arm = entries['arm64-v8a']
    require(all(k in doc and type(doc[k]) is type(arm[k]) and doc[k] == arm[k] for k in ENTRY), 'Legacy ARM64 alias differs')
    return n

def validate(preview, candidate, expected):
    prev = verify(preview,'preview')
    stable = verify(candidate,'stable')
    require(stable == code(expected), 'Candidate does not match production build number')
    require(stable > prev, f'Stable versionCode must exceed preview {prev}')
    return prev

def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--preview', type=Path, required=True)
    parser.add_argument('--candidate', type=Path, required=True)
    parser.add_argument('--code', type=int, required=True)
    args = parser.parse_args()
    try:
        manifests = []
        for path in (args.preview,args.candidate):
            with path.open('rb') as stream:
                manifests.append(parse(stream.read(131073)))
        floor = validate(*manifests,args.code)
    except (OSError,ValueError) as exc:
        parser.exit(1, f'Preview floor: {exc}\n')
    print(f'PASS: stable candidate exceeds canonical same-package preview versionCode {floor}')

if __name__ == '__main__':
    main()
