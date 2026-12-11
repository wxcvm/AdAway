"""Bind the fixed stable feed manifest to verified ARM64 APK identity evidence."""
import argparse
import hashlib
import json
from pathlib import Path
import re

from compare_apk_signers import fingerprint


def unique(pairs):
    result = {}
    for key, val in pairs:
        if key in result:
            raise ValueError(f"Duplicate manifest key: {key}")
        result[key] = val
    return result


def reject_constant(value):
    raise ValueError(f"Invalid JSON constant: {value}")


def code(value):
    if type(value) is not int or not 0 < value <= 2147483647:
        raise ValueError("Invalid versionCode")
    return value


def validate(raw, identity, signer_report, apk_sha256, candidate_code):
    if len(raw) > 131072:
        raise ValueError("Oversized stable manifest")
    manifest = json.loads(raw, object_pairs_hook=unique, parse_constant=reject_constant)
    if type(manifest) is not dict or manifest.get("channel", "stable") != "stable":
        raise ValueError("Invalid stable manifest")
    package = "com.wxcvm.Adaway"
    if manifest.get("packageName", package) != package or manifest.get("nativeAbi", "arm64-v8a") != "arm64-v8a":
        raise ValueError("Unexpected stable manifest package or ABI")
    version = manifest.get("version")
    if type(version) is not str or not re.fullmatch(r"[0-9]+\.[0-9]+\.[0-9]+\.[0-9]+", version):
        raise ValueError("Invalid stable version")
    stable_code = code(manifest.get("versionCode"))
    pkgs = re.findall(r"^package: name='([^']+)' versionCode='([0-9]+)' versionName='([^']+)'", identity, re.M)
    if pkgs != [(package, str(stable_code), version)]:
        raise ValueError("Stable manifest and APK identity disagree")
    abis = [re.findall(r"'([^']+)'", row) for row in identity.splitlines() if row.startswith("native-code:")]
    if abis != [["arm64-v8a"]]:
        raise ValueError("Stable reference is not a single ARM64 APK")
    if "sha256" in manifest and manifest["sha256"] != apk_sha256:
        raise ValueError("Stable manifest and APK SHA-256 disagree")
    if code(candidate_code) <= stable_code:
        raise ValueError("Candidate versionCode must increase")
    return fingerprint(signer_report)


def main():
    parser = argparse.ArgumentParser(__doc__)
    for name in ("manifest", "badging", "signer_report", "apk"):
        parser.add_argument(name, type=Path)
    parser.add_argument("candidate_code", type=int)
    args = parser.parse_args()
    try:
        with args.apk.open("rb") as stream:
            digest = hashlib.file_digest(stream, "sha256").hexdigest()
        with args.manifest.open("rb") as stream:
            raw = stream.read(131073)
        cert = validate(raw, args.badging.read_text(), args.signer_report.read_text(), digest, args.candidate_code)
    except (ValueError, OSError) as exc:
        parser.exit(1, f"Stable signer reference: {exc}\n")
    print(f"Verified fixed stable identity; certificate SHA-256 {cert}")


if __name__ == "__main__":
    main()
