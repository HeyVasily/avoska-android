"""Host tests for what the backup scenarios conclude from files and logs."""

from pathlib import Path
import tempfile
import unittest

from dev.e2e.backup import key_lines, leaked, record_says, repeated_errors, stored_keys, tree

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

    def test_a_listing_says_what_androids_backup_holds(self):
        self.assertEqual(stored_keys(0, b"aWRlbnRpdHk=\r\nc2V0dGluZ3M=\n"), {"identity", "settings"})
        self.assertEqual(stored_keys(0, b""), set())
        self.assertEqual(stored_keys(1, b"ls: /data/x: No such file or directory"), set())
        self.assertIsNone(stored_keys(1, b"ls: /data/x: Permission denied"))
        self.assertIsNone(stored_keys(127, b"su: inaccessible or not found"))
        self.assertIsNone(stored_keys(0, b"not a key!"))

    def test_a_repeated_error_of_the_app_is_found_whatever_its_numbers(self):
        def log(*messages):
            return "".join(f"         179798342{i}.771  5617  {i}1 {m}\n" for i, m in enumerate(messages))

        warnings = [f"W AvoskaEngine: refresh failed after {n} ms" for n in (5, 60, 700)]
        self.assertEqual(repeated_errors(log(*warnings)), ["W AvoskaEngine: refresh failed after # ms"])
        self.assertEqual(repeated_errors(log(*warnings[:2])), [])
        self.assertEqual(len(repeated_errors(log(*["I AvoskaDiag: Error during restore: IOException"] * 3))), 1)
        for other in ("I AvoskaDiag: Computer connected", "E GoLog   : bind attrib 1", "W dumpsys : about Avoska"):
            self.assertEqual(repeated_errors(log(*[other] * 5)), [])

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
