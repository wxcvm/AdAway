#!/usr/bin/env python3
"""Offline stable feed ordering checks. Never accesses GitHub or writes files."""
import argparse
import json
import re
from pathlib import Path

def version_rank(value):
    if not isinstance(value, str) or not re.fullmatch(r"[0-9]+\.[0-9]+\.[0-9]+\.[0-9]+", value):
        raise ValueError("Expected numeric stable release version")
    return tuple(map(int, value.split(".")))

def version_code(value):
    if type(value) is not int or not 0 < value <= 2147483647:
        raise ValueError("Invalid versionCode")
    return value

def validate(previous, version, code, reference_code=None):
    if not isinstance(previous, dict):
        raise ValueError("Invalid previous manifest")
    if previous.get("channel", "stable") != "stable":
        raise ValueError("Not a stable manifest")
    old_version = previous["version"]
    old_code = version_code(previous["versionCode"])
    if reference_code is not None and old_code != version_code(reference_code):
        raise ValueError("Published ARM64 APK and stable manifest disagree")
    if version_rank(version) <= version_rank(old_version) or version_code(code) <= old_code:
        raise ValueError("Stable release must advance both version and versionCode")

def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--previous", type=Path, required=True)
    parser.add_argument("--version", required=True)
    parser.add_argument("--code", type=int, required=True)
    parser.add_argument("--reference-code", type=int)
    args = parser.parse_args()
    validate(json.loads(args.previous.read_text(encoding="utf-8")), args.version, args.code, args.reference_code)
    print("PASS: stable version advances existing pointer")

if __name__ == "__main__":
    main()
