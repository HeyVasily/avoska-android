"""Host tests for what the backup scenarios conclude from files and logs."""

from pathlib import Path
import tempfile
import unittest

from dev.e2e.backup import key_lines, leaked, record_says, tree

PEM = "-----BEGIN PRIVATE KEY-----\nMC4CAQAwBQYDK2VwBCIEIThrowawayBody\nshort\n-----END PRIVATE KEY-----\n"


class BackupTest(unittest.TestCase):
    def test_a_backup_record_says_whether_android_encrypts(self):
        encrypted = "#Tue Dec 22 12:00:00 GMT 2026\nlastBackup=1782000000000\nunencrypted=false\n"
        waiting = "#date\nunencrypted=true\n"
        self.assertIs(record_says(encrypted, encrypted=True), True)
        self.assertIs(record_says(encrypted, encrypted=False), False)
        self.assertIs(record_says(waiting, encrypted=True), False)
        self.assertIs(record_says(waiting, encrypted=False), True)
        self.assertIs(record_says("#date\nunencrypted=false\n", encrypted=True), False)
        for cut in ("", "#date\n", "unencrypted=tr"):
            self.assertIsNone(record_says(cut, encrypted=True))

    def test_a_key_is_found_in_a_log_by_any_line_of_its_body(self):
        lines = key_lines(PEM)
        self.assertEqual(lines, ["MC4CAQAwBQYDK2VwBCIEIThrowawayBody"])
        self.assertTrue(leaked(f"I Avoska: restore {lines[0]}", lines))
        self.assertFalse(leaked("I Avoska: -----BEGIN PRIVATE KEY-----", lines))

    def test_a_changed_or_conflicting_file_changes_the_tree(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / ".stfolder").mkdir()
            (root / ".stfolder" / "marker").write_text("x")
            (root / "a.txt").write_text("a")
            before = tree(root)
            self.assertEqual(list(before), ["a.txt"])
            (root / "a.sync-conflict.txt").write_text("a")
            self.assertNotEqual(tree(root), before)
            (root / "a.sync-conflict.txt").unlink()
            self.assertEqual(tree(root), before)
            (root / "a.txt").write_text("ab")
            self.assertNotEqual(tree(root), before)


if __name__ == "__main__":
    unittest.main()
