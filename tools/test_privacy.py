"""Synthetic fixtures only. Never write the matched content into a failure report."""
import io
import unittest
from unittest.mock import patch
from zipfile import ZipFile

import check_public_tree as audit


class PrivacyTest(unittest.TestCase):
    def check_entry(self, name, content):
        archive = io.BytesIO()
        with ZipFile(archive, "w") as z:
            z.writestr(name, content)
        audit.check_apk(archive)

    def test_apk_blocks_private_files_even_if_empty(self):
        for name in ("assets/caro-identity.json", "assets/a.P12", "res/raw/identity.pk8", "assets/.env"):
            with self.assertRaises(ValueError):
                self.check_entry(name, b"")

    def test_release_requires_exactly_one_pinned_identity(self):
        def bundle(files):
            archive = io.BytesIO()
            with ZipFile(archive, "w") as z:
                for name, data in files:
                    z.writestr(name, data)
            return archive

        entry = (audit.IDENTITY_ASSET, b"unapproved")
        for files in [[], [entry], [("assets/other/caro-identity.json", b"unapproved")]]:
            with self.assertRaises(ValueError):
                audit.check_apk(bundle(files), require_identity=True)
        with patch.object(audit, "approved_identity", return_value=True):
            audit.check_apk(bundle([entry]), require_identity=True)
            with self.assertRaises(ValueError):
                audit.check_apk(bundle([entry, ("assets/other.p12", b"")]), require_identity=True)

    def test_plain_and_wide_strings_are_redacted(self):
        value = "synthetic-value"
        for encoding in ("utf-8", "utf-16le"):
            for text in ('pass' + 'word = ' + '"' + value + '"', "/home" + "/" + value + "/demo"):
                with self.assertRaises(ValueError) as caught:
                    self.check_entry("classes.dex", text.encode(encoding))
                self.assertNotIn(value, str(caught.exception))

    def test_token_is_scoped(self):
        with patch.object(audit, "REPORT_TOKEN", b"synthetic-report-value"):
            self.check_entry("classes.dex", audit.REPORT_TOKEN)
            with self.assertRaises(ValueError):
                self.check_entry("assets/notes.txt", audit.REPORT_TOKEN)
            with self.assertRaises(ValueError):
                audit.check_content(audit.REPORT_TOKEN, "日志")

    def test_placeholder_and_channel_marker(self):
        self.check_entry("assets/caro-channel.txt", b"stable")
        self.assertFalse(list(audit.problems(audit.EXAMPLE)))


if __name__ == "__main__":
    unittest.main()
