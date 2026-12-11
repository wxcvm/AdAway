import struct
import subprocess
import sys
import zipfile
import unittest
import tempfile
from pathlib import Path
from verify_webserver_apk import load_segments, find_apk, find_final_apk


def executable():
    blob = bytearray(256)
    blob[:6] = b'\x7fELF\x02\x01'
    struct.pack_into('<HHIQQ', blob, 16, 3, 183, 1, 0x100080, 64)
    struct.pack_into('<HH', blob, 54, 56, 1)
    struct.pack_into('<IIQQQQQQ', blob, 64, 1, 5, 0, 0x100000, 0, 256, 256, 4096)
    return blob


class ApkExecutableTest(unittest.TestCase):
    def test_cross_architecture_binaries_and_page_alignment_are_checked(self):
        for abi, machine in [('arm64-v8a', 183), ('x86_64', 62), ('riscv64', 243)]:
            blob = executable()
            struct.pack_into('<H', blob, 18, machine)
            struct.pack_into('<Q', blob, 112, 16384)
            load_segments(blob, abi, 16384)
            wrong = 'x86_64' if abi != 'x86_64' else 'riscv64'
            with self.assertRaises(ValueError): load_segments(blob, wrong, 16384)
            struct.pack_into('<Q', blob, 112, 4096)
            with self.assertRaises(ValueError): load_segments(blob, abi, 16384)

    def test_agp9_intermediate_output_is_found_but_duplicates_are_rejected(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            apk = root / 'intermediates/apk/release/app-release.apk'
            apk.parent.mkdir(parents=True)
            apk.touch()
            debug = root / 'outputs/apk/debug/app-debug.apk'
            debug.parent.mkdir(parents=True)
            debug.touch()
            self.assertEqual(apk, find_apk(root, 'release'))
            duplicate = root / 'outputs/apk/release/app-release.apk'
            duplicate.parent.mkdir(parents=True)
            duplicate.touch()
            with self.assertRaises(ValueError):
                find_apk(root, 'release')

    def test_each_abi_stages_verified_bytes_despite_unrelated_apks(self):
        with tempfile.TemporaryDirectory() as directory:
            temp = Path(directory)
            root = temp / 'app/build'
            old = root / 'outputs/apk/release/app-release-unsigned.apk'
            current = root / 'intermediates/apk/release/app-release-unsigned.apk'
            signed = old.with_name('app-release-signed.apk')
            unrelated = root / 'obsolete/apk/release/app-release.apk'

            def fixture(path, abi, machine):
                path.parent.mkdir(parents=True, exist_ok=True)
                elf = executable()
                struct.pack_into('<H', elf, 18, machine)
                struct.pack_into('<Q', elf, 112, 16384)
                with zipfile.ZipFile(path, 'w') as apk:
                    for name in ('webserver', 'tcpdump'):
                        apk.writestr(f'lib/{abi}/lib{name}_exec.so', elf)
                    if abi == 'riscv64':
                        library = bytearray(elf)
                        struct.pack_into('<Q', library, 24, 0)
                        apk.writestr(f'lib/{abi}/libandroidx.graphics.path.so', library)
                        (temp / 'graphics').write_bytes(library)
                return elf

            fixture(signed, 'arm64-v8a', 183)
            fixture(unrelated, 'x86_64', 62)
            fixture(old, 'arm64-v8a', 183)
            for abi, machine in [('arm64-v8a', 183), ('x86_64', 62), ('riscv64', 243)]:
                with self.subTest(abi=abi):
                    target = old if abi == 'arm64-v8a' else current
                    (temp / 'generated').write_bytes(fixture(target, abi, machine))
                    if abi != 'arm64-v8a':
                        # Same tree: legacy exact-one glob fails before checking any native bytes.
                        with self.assertRaisesRegex(ValueError, 'Expected exactly one'):
                            find_apk(root, 'release')
                    staged = temp / f'{abi}.apk'
                    cmd = [sys.executable, str(Path(__file__).with_name('verify_webserver_apk.py')),
                           '--apk-root', str(root), '--abi', abi, '--stage-gradle-apk', str(staged),
                           '--executable', str(temp / 'generated'),
                           '--tcpdump-executable', str(temp / 'generated')]
                    if abi == 'riscv64':
                        cmd.extend(['--graphics-path-library', str(temp / 'graphics')])
                    result = subprocess.run(cmd, capture_output=True, text=True)
                    self.assertEqual(0, result.returncode, result.stderr)
                    self.assertEqual(target.read_bytes(), staged.read_bytes())
                    self.assertNotEqual(0, subprocess.run(cmd, capture_output=True).returncode)
                    cmd[cmd.index(str(staged))] = str(temp / 'untouched.apk')
                    (temp / 'generated').write_bytes(executable())
                    self.assertNotEqual(0, subprocess.run(cmd, capture_output=True).returncode)
                    self.assertFalse((temp / 'untouched.apk').exists())

            fixture(old, 'riscv64', 243)
            with self.assertRaisesRegex(ValueError, 'Expected exactly one'):
                find_final_apk(root, 'release', 'riscv64')

    def test_stray_library_from_another_abi_disqualifies_single_abi_output(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            apk = root / 'outputs/apk/release/app-release-unsigned.apk'
            apk.parent.mkdir(parents=True)
            with zipfile.ZipFile(apk, 'w') as out:
                out.writestr('lib/x86_64/libwebserver_exec.so', b'server')
                out.writestr('lib/x86_64/libtcpdump_exec.so', b'tcpdump')
                out.writestr('lib/arm64-v8a/libunrelated.so', b'other')
            with self.assertRaisesRegex(ValueError, 'Expected exactly one'):
                find_final_apk(root, 'release', 'x86_64')

    def test_rejects_placeholder_and_entry_outside_code(self):
        for entry in (0, 0x200000):
            blob = executable()
            struct.pack_into('<Q', blob, 24, entry)
            with self.assertRaises(ValueError):
                load_segments(blob)

    def test_strip_metadata_may_change_but_loaded_code_must_match(self):
        built = executable()
        stripped = bytearray(built)
        struct.pack_into('<Q', stripped, 40, 2048)
        struct.pack_into('<HHH', stripped, 58, 64, 12, 11)
        self.assertEqual(load_segments(built), load_segments(stripped))
        stripped[200] = 1
        self.assertNotEqual(load_segments(built), load_segments(stripped))

    def test_rejects_truncated_load_segments(self):
        with self.assertRaises(ValueError):
            load_segments(executable()[:200])

    def test_shared_graphics_library_requires_correct_machine_code_and_zero_entry(self):
        blob = executable()
        struct.pack_into('<H', blob, 18, 243)
        struct.pack_into('<Q', blob, 24, 0)
        load_segments(blob, 'riscv64', require_entry=False)
        with self.assertRaises(ValueError): load_segments(blob, 'riscv64')
        with self.assertRaises(ValueError): load_segments(blob, 'x86_64', require_entry=False)
        struct.pack_into('<I', blob, 68, 4)
        with self.assertRaises(ValueError): load_segments(blob, 'riscv64', require_entry=False)

    def test_riscv_strip_may_relocate_only_nonloaded_attributes(self):
        built = executable()
        struct.pack_into('<H', built, 18, 243)
        struct.pack_into('<H', built, 56, 2)
        struct.pack_into('<IIQQQQQQ', built, 120, 0x70000003, 4, 256, 0, 0, 8, 8, 1)
        built.extend(b'ATTRtest')
        stripped = bytearray(built)
        stripped.extend(b'ATTRtest')
        struct.pack_into('<Q', stripped, 128, 264)
        self.assertEqual(load_segments(built, 'riscv64'), load_segments(stripped, 'riscv64'))
        stripped[270] ^= 1
        self.assertNotEqual(load_segments(built, 'riscv64'), load_segments(stripped, 'riscv64'))
        stripped[200] ^= 1
        self.assertNotEqual(load_segments(built, 'riscv64'), load_segments(stripped, 'riscv64'))
        struct.pack_into('<Q', stripped, 128, 200)
        with self.assertRaises(ValueError): load_segments(stripped, 'riscv64')


if __name__ == '__main__':
    unittest.main()
