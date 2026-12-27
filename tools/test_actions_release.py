"""Regression tests for manual release safeguards. No live credentials or network."""
import os
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

import actions_release as release
from release_channel import current_channel


class ActionsReleaseTest(unittest.TestCase):
    def test_actions_channels(self):
        with patch.dict(os.environ, GITHUB_ACTIONS="true"), patch("subprocess.run") as run:
            run.return_value.returncode = 0
            for branch, expected in (("main", "stable"), ("BYD10", "test")):
                os.environ["GITHUB_REF"] = "refs/heads/" + branch
                self.assertEqual(current_channel(), expected)
            os.environ["GITHUB_REF"] = "refs/heads/main"
            run.return_value.returncode = 1
            with self.assertRaises(ValueError):
                current_channel()
            os.environ["GITHUB_REF"] = "refs/heads/website"
            with self.assertRaises(ValueError):
                current_channel()

    def test_diagnostic_credentials_never_reach_git(self):
        with patch.object(release, "REPORT_TOKEN", b"fallback"), \
                patch.dict(os.environ, CARO_REPORT_TOKEN="synthetic"), \
                patch("http.client.HTTPSConnection") as connect:
            for value in ("", "fallback", "synthetic"):
                os.environ["GITEE_TOKEN"] = value
                with self.assertRaises(ValueError):
                    release.check_gitee()
            connect.assert_not_called()

    def test_push_permission_check_is_read_only(self):
        with patch.dict(os.environ, CARO_REPORT_TOKEN="synthetic", GITEE_TOKEN="different"), \
                patch("http.client.HTTPSConnection") as connect:
            reply = connect.return_value.getresponse.return_value
            reply.status = 403
            with self.assertRaises(ValueError):
                release.check_gitee()
            reply.status = 200
            reply.headers.get_content_type.return_value = "application/x-git-receive-pack-advertisement"
            reply.read.return_value = b"refs/heads/master"
            release.check_gitee()
            for call in connect.return_value.request.call_args_list:
                self.assertEqual(call.args[0], "GET")

    def test_no_source_or_skipped_tests_cannot_pass(self):
        with TemporaryDirectory() as tmp:
            root = Path(tmp)
            with self.assertRaises(ValueError):
                release.check_tests(root)
            report = root / "feature/build/test-results/testReleaseUnitTest/TEST-suite.xml"
            report.parent.mkdir(parents=True)
            for stats in ('tests="1" skipped="1"', 'tests="1" failures="1"'):
                report.write_text(f"<testsuite {stats}/>")
                with self.assertRaises(ValueError):
                    release.check_tests(root)
            report.write_text('<testsuite tests="2"/>')
            release.check_tests(root)

    def test_invalid_identity_stops_before_signing(self):
        with TemporaryDirectory() as tmp, patch.dict(os.environ, CARO_IDENTITY_B64="e30="):
            with self.assertRaises(ValueError):
                release.prepare_signing(Path(tmp))
            self.assertFalse(list(Path(tmp).iterdir()))


if __name__ == "__main__":
    unittest.main()
