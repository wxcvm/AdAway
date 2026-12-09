import importlib.util
from pathlib import Path
import unittest

spec = importlib.util.spec_from_file_location("stable_order", Path(__file__).with_name("check-stable-release-order.py"))
order = importlib.util.module_from_spec(spec)
spec.loader.exec_module(order)

class StableReleaseOrderTest(unittest.TestCase):
    def test_legacy_and_multi_abi_pointer(self):
        old = {"version": "6.7.6.900", "versionCode": 100}
        order.validate(old, "6.7.6.901", 101, 100)
        order.validate(dict(old, channel="stable", artifacts={}), "6.7.7.1", 102, 100)

    def test_same_version_new_code_and_new_version_old_code_rejected(self):
        old = {"version": "6.7.6.900", "versionCode": 100}
        for version, code in (("6.7.6.900", 101), ("6.7.6.899", 101), ("6.7.6.901", 100), ("6.7.6.901", 99)):
            with self.subTest(version=version, code=code), self.assertRaises(ValueError):
                order.validate(old, version, code)

    def test_invalid_pointer_and_mismatched_reference_rejected(self):
        old = {"version": "6.7.6.900", "versionCode": 100}
        with self.assertRaises(ValueError):
            order.validate(old, "6.7.6.901", 101, 99)
        for value in (dict(old, channel="preview"), dict(old, version="6.7.6-preview.900"), dict(old, versionCode=True), dict(old, versionCode="100")):
            with self.subTest(value=value), self.assertRaises(ValueError):
                order.validate(value, "6.7.6.901", 101)

if __name__ == "__main__":
    unittest.main()
