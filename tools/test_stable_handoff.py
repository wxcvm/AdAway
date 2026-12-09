import hashlib
import importlib.util
import json
from pathlib import Path
import shutil
import tempfile
import unittest

spec = importlib.util.spec_from_file_location("stable_handoff", Path(__file__).with_name("verify-stable-handoff.py"))
handoff = importlib.util.module_from_spec(spec)
spec.loader.exec_module(handoff)

class StableHandoffTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.expected = Path(self.temp.name) / "expected"
        self.received = Path(self.temp.name) / "received"
        self.expected.mkdir()
        artifacts = {}
        for abi, name in handoff.NAMES.items():
            data = ("fixture " + abi).encode()
            (self.expected / name).write_bytes(data)
            artifacts[abi] = {"sha256": hashlib.sha256(data).hexdigest()}
        self.doc = {"channel": "stable", "artifacts": artifacts,
                    "sha256": artifacts["arm64-v8a"]["sha256"]}
        self.write_manifest()
        shutil.copytree(self.expected, self.received)

    def write_manifest(self):
        (self.expected / "manifest.json").write_text(json.dumps(self.doc), encoding="utf-8")

    def test_complete_unchanged_handoff(self):
        handoff.verify(self.expected, self.received)

    def test_missing_or_extra_apk(self):
        missing = self.received / handoff.NAMES["riscv64"]
        missing.unlink()
        with self.assertRaises(ValueError):
            handoff.verify(self.expected, self.received)
        shutil.copy(self.expected / missing.name, missing)
        (self.received / "extra.apk").write_bytes(b"extra")
        with self.assertRaises(ValueError):
            handoff.verify(self.expected, self.received)

    def test_corrupt_download(self):
        (self.received / handoff.NAMES["x86_64"]).write_bytes(b"wrong")
        with self.assertRaisesRegex(ValueError, "Downloaded APK digest mismatch"):
            handoff.verify(self.expected, self.received)

    def test_wrong_manifest(self):
        (self.received / "manifest.json").write_text("{}", encoding="utf-8")
        with self.assertRaisesRegex(ValueError, "Downloaded manifest differs"):
            handoff.verify(self.expected, self.received)

    def test_identical_but_invalid_manifest_rejected(self):
        self.doc["sha256"] = "0" * 64
        self.write_manifest()
        shutil.copy(self.expected / "manifest.json", self.received / "manifest.json")
        with self.assertRaisesRegex(ValueError, "Legacy ARM64 digest"):
            handoff.verify(self.expected, self.received)

    def test_local_digest_mismatch_rejected(self):
        self.doc["artifacts"]["riscv64"]["sha256"] = "0" * 64
        self.write_manifest()
        shutil.copy(self.expected / "manifest.json", self.received / "manifest.json")
        with self.assertRaisesRegex(ValueError, "Local manifest digest mismatch"):
            handoff.verify(self.expected, self.received)

if __name__ == "__main__":
    unittest.main()
