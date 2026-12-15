"""Android publication must not write to the retired DoH-ECH mirror."""
from pathlib import Path
import re
import unittest

WORKFLOW = Path(__file__).resolve().parents[1] / ".github/workflows/android-ci.yml"


class OwnRepositoryOnly(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.source = WORKFLOW.read_text(encoding="utf-8")
        cls.publish = cls.source.split(
            "      - name: Publish to the in-app update feed\n", 1
        )[1].split("\n  release:", 1)[0]

    def test_no_mirror_workflow_input_credentials_or_staging(self):
        self.assertIn("  workflow_dispatch:\n\n", self.source)
        for removed in (
            "sync_legacy_mirror", "doh-ech", "doh_ech_token",
            "legacy_feed_token", "legacy_mirror_enabled", "legacy-assets",
        ):
            with self.subTest(removed=removed):
                self.assertNotIn(removed, self.source.lower())

    def test_publication_uses_only_the_current_repository(self):
        self.assertIn('prune "$GITHUB_REPOSITORY"', self.publish)
        self.assertEqual(
            re.findall(r"^          prune .+$", self.publish, re.MULTILINE),
            ['          prune "$GITHUB_REPOSITORY"'],
        )
        for target in re.findall(r'--repo\s+("[^"]+"|[^\s]+)', self.publish):
            self.assertIn(target, {'"$GITHUB_REPOSITORY"', '"$repo"'})
        self.assertEqual(self.publish.count("gh release upload android-latest"), 2)

    def test_stable_handoff_order_and_launch_scope_are_preserved(self):
        self.assertIn(
            "if: (github.event_name == 'workflow_dispatch' && "
            "github.ref == 'refs/heads/master') || startsWith(github.ref, 'refs/tags/v')",
            self.publish,
        )
        ordered = [
            "check_preview_floor",
            '--draft --latest=false',
            'python3 tools/verify-stable-handoff.py release-assets',
            'gh release edit "$VERSION_NAME"',
            'gh release upload android-latest',
            'prune "$GITHUB_REPOSITORY"',
        ]
        positions = [self.publish.index(token) for token in ordered]
        self.assertEqual(positions, sorted(positions))


if __name__ == "__main__":
    unittest.main()
