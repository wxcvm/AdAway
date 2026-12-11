from copy import deepcopy
from importlib.util import spec_from_file_location, module_from_spec
from pathlib import Path
import re
import subprocess
import unittest

ROOT = Path(__file__).resolve().parents[1]
WORKFLOW = ROOT / '.github/workflows/android-ci.yml'
spec = spec_from_file_location('floor', Path(__file__).with_name('check-stable-preview-floor.py'))
floor = module_from_spec(spec)
spec.loader.exec_module(floor)


def manifest(channel, value):
    stable = channel == 'stable'
    ver = '6.7.6.10' if stable else '6.7.7-preview.45'
    tag = ver if stable else 'progress-android-20261125.1'
    entries = {}
    for abi, (slug, sdk, stable_name) in floor.TARGETS.items():
        name = stable_name if stable else f'AdAway-preview-{slug}.apk'
        entries[abi] = dict(downloadUrl=f'{floor.BASE}{tag}/{name}',sha256='a'*64,
                            sourceCommit='b'*40,packageName=floor.PACKAGE,minSdk=sdk,
                            nativeAbi=abi,version=ver,versionCode=value)
    return dict(channel=channel,tag=tag,artifacts=entries,**entries['arm64-v8a'])


class Floor(unittest.TestCase):
    def test_good_and_actual_order(self):
        self.assertEqual(217731595, floor.validate(manifest('preview',217731595),
                         manifest('stable',218942940),218942940))

    def test_newer_or_equal_preview_blocks(self):
        for n in (218942940,218942941):
            with self.subTest(n=n), self.assertRaises(ValueError):
                floor.validate(manifest('preview',n),manifest('stable',218942940),218942940)

    def test_all_abis_match_and_present(self):
        for side in ('stable','preview'):
            d = dict(stable=manifest('stable',218942940),preview=manifest('preview',217731595))
            for how in ('missing','mismatch','unknown'):
                w = deepcopy(d)
                a = w[side]['artifacts']
                if how == 'missing':
                    del a['riscv64']
                elif how == 'unknown':
                    a['another'] = a.pop('riscv64')
                else:
                    a['riscv64']['versionCode'] += 1
                with self.subTest(side=side,how=how), self.assertRaises(ValueError):
                    floor.validate(w['preview'],w['stable'],218942940)

    def test_untrusted_pointer_and_codes(self):
        for field, value in (('downloadUrl','https://other.invalid/apk'),('versionCode',True),
                             ('minSdk','35'),('sha256','not-sha256')):
            p = manifest('preview',217731595)
            p['artifacts']['riscv64'][field] = value
            with self.subTest(field=field), self.assertRaises(ValueError):
                floor.validate(p,manifest('stable',218942940),218942940)
        for raw in (b'{"artifacts":{"a":1,"a":2}}', b'{"versionCode":NaN}', b'[]'):
            with self.assertRaises(ValueError):
                floor.parse(raw)
        with self.assertRaises(ValueError):
            floor.validate(manifest('preview',217731595),manifest('stable',218942940),218942941)

    def test_workflow_places_fail_closed_control_before_three_writes(self):
        s = WORKFLOW.read_text()
        matched = re.search(r'^          check_preview_floor\(\) \{\n(.*?)^          \}', s, re.S | re.M)
        self.assertIsNotNone(matched)
        self.assertIn('/android-preview/manifest.json', matched[0])
        self.assertIn('set -euo pipefail', s[s.index('- name: Publish to the in-app update feed'):matched.start()])
        self.assertEqual(3,len(re.findall(r'^          check_preview_floor$',s,re.M)))
        artifact_check = s.index('tools/verify-stable-handoff.py release-assets')
        publish = s.index('gh release edit "$VERSION_NAME"')
        self.assertIn('check_preview_floor',s[artifact_check:publish])
        pointer = s.index('gh release upload android-latest')
        self.assertIn('check_preview_floor',s[publish:pointer])

    def test_exact_shell_failed_feed_or_validator_stops_simulated_publish(self):
        s = WORKFLOW.read_text()
        matched = re.search(r'^          (check_preview_floor\(\) \{\n.*?^          \})', s,re.S|re.M)
        self.assertIsNotNone(matched)
        for read,validate,will_publish in ((22,0,False),(0,1,False),(0,0,True)):
            # Stub the only two commands: no network, download, or publication.
            shell = (f'set -euo pipefail\ncurrent=/nonexistent\nVERSION_CODE=218942940\n'
                     f'curl() {{ return {read}; }}\npython3() {{ return {validate}; }}\n'
                     + matched[1] + '\ncheck_preview_floor\nprintf simulated-publish\n')
            p = subprocess.run(['bash','-c',shell],capture_output=True,text=True)
            self.assertEqual(will_publish, p.returncode == 0)
            self.assertEqual(will_publish, p.stdout == 'simulated-publish')
