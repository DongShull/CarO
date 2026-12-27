"""Exercise the release pipeline against a disposable local remote."""
import hashlib
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from zipfile import ZipFile
from unittest.mock import patch

import publish_gitee as publisher


class PublishTest(unittest.TestCase):
    def test_reject_stale_self_report_causing_update_loop(self):
        with tempfile.TemporaryDirectory() as temp:
            config = Path(temp) / "BuildConfig.java"
            config.write_text('public static final String VERSION_NAME = "0.3.111";\n'
                              'public static final int VERSION_CODE = 3111;\n', encoding="utf-8")
            publisher.check_reported_version(config, "0.3.111", 3111)
            for name, code in [("0.3.112", 3111), ("0.3.111", 3112)]:
                with self.assertRaises(ValueError):
                    publisher.check_reported_version(config, name, code)

    def test_branch_channel(self):
        from release_channel import branch_channel
        self.assertEqual(branch_channel("main"), "stable")
        for name in ("feature/audio", "新功能", "main-fix"):
            self.assertEqual(branch_channel(name), "test")
        for name in ("", "website"):
            with self.assertRaises(ValueError):
                branch_channel(name)

    def test_two_releases(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            remote = root / "remote"
            tools = root / "build-tools/35.0.0"
            tools.mkdir(parents=True)
            def git(*args):
                return subprocess.check_output(["git", "-C", str(remote), *args], text=True)
            remote.mkdir()
            git("init", "-q", "-b", "master")
            git("config", "receive.denyCurrentBranch", "updateInstead")
            for folder in publisher.FOLDERS.values():
                (remote / folder).mkdir()
                (remote / folder / "README.md").write_text(
                    f"# CarO {folder}\n暂未发布\n## 更新日志\n\n## 安装说明\n说明")
            git("add", ".")
            git("-c", "user.name=test", "-c", "user.email=test@example.org", "commit", "-qm", "init")
            apk = root / "signed.apk"
            notes = root / "notes.md"
            with patch.object(publisher, "PAGE", str(remote).removesuffix(".git")), \
                 patch.object(publisher, "raw", side_effect=lambda ch: f"https://example.org/{ch}"), \
                 patch.dict("os.environ", {"ANDROID_HOME": tmp, "GITEE_TOKEN": ""}), \
                 patch.object(publisher, "current_channel") as current_channel, \
                 patch.object(publisher, "application_id", return_value="org.example.receiver"), \
                 patch.object(publisher, "audit_source", return_value=0), \
                 patch.object(publisher, "verify_release_apk", return_value={"certificateSha256": publisher.CERT, "minSdk": 23}), \
                 patch.object(publisher, "verify_remote") as verify, \
                 patch.object(sys, "argv", ["publish", str(apk), "--notes", str(notes), "--publish"]):
                (root / "remote.git").symlink_to(remote)
                sys.argv.extend(["--channel", "test"])
                for patch_no, channel in enumerate(["test", "stable", "test"], 100):
                    current_channel.return_value = channel
                    sys.argv[-1] = channel
                    folder = remote / publisher.FOLDERS[channel]
                    with ZipFile(apk, "w") as archive:
                        archive.writestr("assets/caro-channel.txt", channel)
                    with self.assertRaises(ValueError):
                        publisher.check_channel(apk, "stable" if channel == "test" else "test")
                    notes.write_text(f"- 更新 {patch_no}")
                    publisher.main()
                    doc = (folder / "README.md").read_text()
                    name = f"CarO-0.3.{patch_no}.apk"
                    self.assertEqual(apk.read_bytes(), (folder / name).read_bytes())
                    self.assertEqual(publisher.next_patch(remote), patch_no + 1)
                    self.assertNotIn("v1.0.0", doc)
                    self.assertEqual("更新 100" in doc, channel == "test")
                    self.assertEqual("更新 101" in doc, channel == "stable")
                    self.assertIn(f"更新 {patch_no}", doc)
                    verify.assert_called_with(doc, name, hashlib.sha256(apk.read_bytes()).hexdigest(), channel)
                self.assertEqual(git("rev-list", "--count", "HEAD").strip(), "4")
                self.assertTrue((remote / "测试版" / "CarO-0.3.100.apk").exists())


if __name__ == "__main__":
    unittest.main()
