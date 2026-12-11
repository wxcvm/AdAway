"""Exercise the actual evidence-only shell step against frozen offline feed fixtures."""
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest

from test_stable_preview_floor import manifest

ROOT = Path(__file__).resolve().parents[1]
W = ROOT / '.github/workflows/android-stable-candidate.yml'
FIRST = '          # BEGIN production publishability checks'
LAST = '          # END production publishability checks'
ENDPOINT = 'https://github.com/wxcvm/AdAway/releases/download/android-preview/manifest.json'
CODE = 218942940


class CandidatePublishability(unittest.TestCase):
    def run_block(self, preview_code=217731595, stable_version='6.7.5.810',
                  stable_code=217731510, production=True, net_rc=0, malformed=False):
        data = W.read_text()
        self.assertIn(FIRST, data, 'Signer evidence did not exercise the published preview floor')
        self.assertIn(LAST, data)
        self.assertLess(data.index('python3 tools/prepare-preview-feed.py --stable'), data.index(FIRST))
        self.assertLess(data.index(LAST), data.index("Path('candidate-evidence/verification.json')"))
        with tempfile.TemporaryDirectory() as d:
            t = Path(d)
            (t/'release-assets').mkdir()
            (t/'reference').mkdir()
            (t/'tools').symlink_to(ROOT/'tools', target_is_directory=True)
            (t/'release-assets/manifest.json').write_text(json.dumps(manifest('stable', CODE)))
            (t/'reference/manifest.json').write_text(json.dumps(dict(version=stable_version, versionCode=stable_code)))
            (t/'feed').write_text('not JSON' if malformed else json.dumps(manifest('preview',preview_code)))
            block = data.split(FIRST+'\n', 1)[1].split('\n'+LAST, 1)[0]
            stub = f'''set -euo pipefail
reference=reference
STABLE_TAG=6.7.6.10
CANDIDATE_VERSION_CODE={CODE}
PRODUCTION_SIGNING={str(production).lower()}
curl() {{
  printf '%s\\n' "$@" > curl.args
  if [[ {net_rc} != 0 ]]; then return {net_rc}; fi
  local i prev
  for i in "$@"; do
    if [[ ${{prev:-}} == -o ]]; then cp feed "$i"; return; fi
    prev="$i"
  done
  return 88
}}
'''
            r = subprocess.run(['bash','-c',stub+block+'\n: > evidence'],cwd=t,
                               capture_output=True,text=True)
            argv = (t/'curl.args').read_text().splitlines() if (t/'curl.args').exists() else []
            return r.returncode, (t/'evidence').exists(), argv, r.stderr

    def test_gate_real_validators_after_repackaging(self):
        rc,writes,argv,error = self.run_block()
        self.assertEqual((rc,writes),(0,True),error)
        self.assertIn(ENDPOINT, argv)
        self.assertEqual(['--proto','=https','--proto-redir','=https'],argv[1:5])
        self.assertIn('131072',argv)

    def test_candidates_equal_to_or_below_preview_fail(self):
        for c in (CODE,CODE+1):
            with self.subTest(c=c):
                rc,writes,_,error=self.run_block(preview_code=c)
                self.assertNotEqual(rc,0)
                self.assertFalse(writes)
                self.assertIn('must exceed preview',error)

    def test_unavailable_or_malformed_feed_fails_closed(self):
        for opts in ({'net_rc':22},{'malformed':True}):
            with self.subTest(opts=opts):
                rc,writes,_,_=self.run_block(**opts)
                self.assertNotEqual(rc,0)
                self.assertFalse(writes)

    def test_older_numeric_stable_tag_with_newer_code_fails(self):
        rc,writes,_,error = self.run_block(stable_version='6.7.6.11')
        self.assertNotEqual(rc,0)
        self.assertFalse(writes)
        self.assertIn('advance both version and versionCode',error)

    def test_disposable_ci_never_reads_public_feeds(self):
        self.assertEqual(self.run_block(production=False,net_rc=22)[:3],(0,True,[]))


if __name__=='__main__':
    unittest.main()
