import importlib.util
import json
from pathlib import Path
import re
import subprocess
import unittest

TOOLS = Path(__file__).parent
WORKFLOW = ".github/workflows/android-stable-candidate.yml"
spec = importlib.util.spec_from_file_location("reference", TOOLS / "check-stable-signer-reference.py")
ref = importlib.util.module_from_spec(spec)
spec.loader.exec_module(ref)


def canonical_workflow(source):
    scope = source.index('reference="$RUNNER_TEMP/stable-signing-reference"')
    block = source[scope:source.index('\n          fi', scope)]
    return (block.count("gh release download android-latest") == 2
            and "gh release view" not in block and "manifest.json" in block
            and block.index("apksigner") < block.index("check-stable-signer-reference.py")
            and "cmp --" in block
            and re.search(r"^permissions:\n  contents: read$", source, re.M) is not None
            and "compare_apk_signers.py" in source)


class StableSignerReference(unittest.TestCase):
    def setUp(self):
        self.m = dict(version="6.7.5.810", versionCode=215449960)
        self.identity = "package: name='com.wxcvm.Adaway' versionCode='215449960' versionName='6.7.5.810'\nnative-code: 'arm64-v8a'\n"
        self.hex = "a" * 64
        self.signer = "Signer #1 certificate SHA-256 digest: " + self.hex

    def check(self, raw=None, identity=None, signer=None, candidate=218942940):
        return ref.validate(raw if raw is not None else json.dumps(self.m).encode(),
                            identity if identity is not None else self.identity,
                            signer if signer is not None else self.signer, self.hex, candidate)

    def test_current_legacy_pointer_and_digest(self):
        self.assertEqual(self.hex, self.check())
        self.m.update(channel="stable", sha256=self.hex)
        self.assertEqual(self.hex, self.check())

    def test_channel_and_invalid_json(self):
        for raw in (b'{"versionCode":1,"versionCode":2}', b'{"n":NaN}', b'[]', b'x' * 131073):
            with self.subTest(raw=raw[:40]), self.assertRaises(ValueError):
                self.check(raw=raw)
        self.m["channel"] = "preview"
        with self.assertRaises(ValueError):
            self.check()

    def test_strict_mixed_versions(self):
        for value in (True, "215449960", 215449960.0, 2147483648, 215449961):
            self.m["versionCode"] = value
            with self.subTest(value=value), self.assertRaises(ValueError):
                self.check()
        self.m["versionCode"] = 215449960
        for value in (215449960, 215449959):
            with self.assertRaises(ValueError):
                self.check(candidate=value)

    def test_badging_scope(self):
        for bad in (self.identity.replace("arm64-v8a", "x86_64"), self.identity.replace("'arm64-v8a'", "'arm64-v8a' 'x86_64'"),
                    self.identity.splitlines()[0], self.identity.replace("6.7.5.810", "6.7.5.773"),
                    self.identity.replace("com.wxcvm.Adaway", "com.wxcvm.Adaway.preview"),
                    self.identity + self.identity):
            with self.subTest(bad=bad), self.assertRaises(ValueError):
                self.check(identity=bad)

    def test_unknown_or_multiple_report_and_bad_digest(self):
        for report in ("unknown format", self.signer + "\nSigner #2 certificate SHA-256 digest: " + "b" * 64):
            with self.assertRaises(ValueError):
                self.check(signer=report)
        self.m["sha256"] = "b" * 64
        with self.assertRaises(ValueError):
            self.check()

    def test_workflow_uses_fixed_reference(self):
        path = TOOLS.parent / WORKFLOW
        self.assertTrue(canonical_workflow(path.read_text()))
