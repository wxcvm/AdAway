#!/usr/bin/env python3
"""Verify downloaded release attachments byte-for-byte before advancing a feed.

This verifier is deliberately offline: both directories are supplied by CI.
It never creates a release, accesses credentials, or modifies a pointer.
"""
import argparse
import hashlib
import json
from pathlib import Path

NAMES = {
    "arm64-v8a": "ADBlock-latest.apk",
    "x86_64": "ADBlock-x86_64.apk",
    "riscv64": "ADBlock-riscv64.apk",
}

def digest(path):
    if not path.is_file() or path.is_symlink():
        raise ValueError(f"Missing or non-regular release file: {path.name}")
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()

def verify(expected, received):
    expected, received = Path(expected), Path(received)
    for directory in (expected, received):
        if {p.name for p in directory.glob("*.apk")} != set(NAMES.values()):
            raise ValueError("Expected exactly the three stable APK attachments")
    if digest(expected / "manifest.json") != digest(received / "manifest.json"):
        raise ValueError("Downloaded manifest differs from verified local manifest")
    manifest = json.loads((expected / "manifest.json").read_text(encoding="utf-8"))
    if manifest.get("channel") != "stable" or set(manifest.get("artifacts", {})) != set(NAMES):
        raise ValueError("Incomplete stable manifest")
    for abi, name in NAMES.items():
        sha = digest(expected / name)
        if manifest["artifacts"][abi].get("sha256") != sha:
            raise ValueError(f"Local manifest digest mismatch: {abi}")
        if digest(received / name) != sha:
            raise ValueError(f"Downloaded APK digest mismatch: {abi}")
    if manifest.get("sha256") != manifest["artifacts"]["arm64-v8a"]["sha256"]:
        raise ValueError("Legacy ARM64 digest differs from ABI entry")

def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("expected", type=Path)
    parser.add_argument("received", type=Path)
    args = parser.parse_args()
    verify(args.expected, args.received)
    print("PASS: downloaded stable manifest and three APKs match verified handoff")

if __name__ == "__main__":
    main()
