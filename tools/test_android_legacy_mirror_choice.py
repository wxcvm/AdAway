"""Run precisely the legacy mirror shell block with inert commands and credentials."""
from pathlib import Path
import subprocess, tempfile, textwrap, unittest

P=Path(__file__).resolve().parents[1]/'.github/workflows/android-ci.yml'
START='          # Old clients of the separate mirror expect'
END='\n\n  release:'

def emulate(enabled, token):
    code=P.read_text()
    start=code.index(START)
    block=textwrap.dedent(code[start:code.index(END,start)])
    with tempfile.TemporaryDirectory() as d:
        fake='''
set -euo pipefail
export LEGACY_MIRROR_ENABLED="$1" LEGACY_FEED_TOKEN="$2"
VERSION_NAME=6.7.6.851
VERSION_CODE=219147851
mkdir release-assets
: > release-assets/ADBlock-latest.apk
: > release-assets/RELEASE-NOTES.md
gh() { printf 'CALL %s\\n' "$*"; }
prune() { printf 'PRUNE %s\\n' "$*"; }
'''
        r=subprocess.run(['bash','-c',fake+'\n'+block,'test',enabled,token],cwd=d,text=True,capture_output=True)
        return r.returncode,r.stdout,r.stderr

class MirrorChoice(unittest.TestCase):
    def test_main_only_preserves_release_and_mirror_history_even_with_token(self):
        rc,o,e=emulate('false','disposable test placeholder')
        self.assertEqual(rc,0,e)
        self.assertNotIn('CALL ',o)
        self.assertNotIn('PRUNE ',o)

    def test_existing_opted_in_mirror_unchanged(self):
        rc,o,e=emulate('true','disposable test placeholder')
        self.assertEqual(rc,0,e)
        self.assertEqual(o.count('--repo wxcvm/Doh-ECH'),1)
        self.assertEqual(o.count('PRUNE wxcvm/Doh-ECH'),1)

    def test_missing_key_no_mirror_or_deletions(self):
        rc,o,e=emulate('true','')
        self.assertEqual(rc,0,e)
        self.assertNotIn('CALL ',o)
        self.assertNotIn('PRUNE ',o)

    def test_workflow_input_preserves_default_and_does_not_send_secret_when_off(self):
        q=P.read_text()
        self.assertIn('  workflow_dispatch:\n    inputs:\n      sync_legacy_mirror:',q)
        self.assertIn('type: boolean\n        required: false\n        default: true',q)
        gate="github.event_name != 'workflow_dispatch' || inputs.sync_legacy_mirror"
        self.assertIn('LEGACY_MIRROR_ENABLED: '+chr(36)+'{{ '+gate+' }}',q)
        self.assertIn('LEGACY_FEED_TOKEN: '+chr(36)+'{{ ('+gate+') && secrets.DOH_ECH_TOKEN || \'\' }}',q)
        self.assertEqual(q.count('gh release upload android-latest'),2)
        branch=q.index('      - name: Publish to the in-app update feed')
        self.assertIn('check_preview_floor',q[branch:q.index(START)])
if __name__=='__main__':unittest.main()
