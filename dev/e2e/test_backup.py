"""Host tests for what the backup scenarios conclude from files and logs."""

from contextlib import redirect_stderr
import inspect
import io
import os
from pathlib import Path
import tempfile
import unittest
from unittest.mock import create_autospec, patch

from dev.e2e.backup import BackupCases, key_lines, leaked, record_says, repeated_errors, stored_keys, tree

from dev.e2e.device import Device, Failure, waits
from dev.e2e.run import Scenario
from dev.e2e.ui import UI
from dev.resilience.peer import Peer

PEM = "-----BEGIN PRIVATE KEY-----\nMC4CAQAwBQYDK2VwBCIEIThrowawayBody\nshort\n-----END PRIVATE KEY-----\n"
NODE = {"text": "Downloads", "resource-id": "android:id/title", "class": "android.widget.EditText", "enabled": "true"}


class HostPeer(Peer):
    """The untrusted computer without its process: what the cases call on it is the real class's."""

    def launch(self):
        self.address = "tcp://192.0.2.1:22000"
        Path(self.log_path).touch()
        return self.log_path

    def listeners_ready(self):
        return True

    def stop(self):
        pass

    def rest(self, method, path, body=None, timeout=30, expected=None, starting=False):
        return {"myID": "UNTRUSTED"}


class CasesTest(unittest.TestCase):
    """Every case from start to end with stand-ins that take only the calls the real harness takes."""

    def scenario(self, out):
        scenario = create_autospec(Scenario, instance=True)
        scenario.out, scenario.peer_dir, scenario.peer_id = out, out / "folder", "COMPUTER"
        scenario.device, scenario.ui = create_autospec(Device, instance=True), create_autospec(UI, instance=True)
        scenario.device.require.return_value = "Success\n"
        scenario.device.read.return_value = PEM
        scenario.waits = waits.Waits(out / "waits.jsonl")
        scenario.log_texts.return_value = ["log", "app log"]
        scenario.phone_id = "PHONE 0"

        def start():
            scenario.phone_id = f"PHONE {int(scenario.phone_id.split()[1]) + 1}"

        def wait(seconds, description, observer, *args):
            inspect.signature(observer).bind(*args)

        scenario.start_pairing.side_effect = start
        scenario.wait.side_effect = wait
        return scenario

    def test_every_case_calls_the_harness_as_it_is(self):
        with tempfile.TemporaryDirectory() as directory:
            out = Path(directory)
            (out / "folder").mkdir()
            env = {"APK": "app.apk", "PEER_RUN": directory, "BIND_IP": "127.0.0.1", "HOST_IP": "192.0.2.1"}
            with patch.dict(os.environ, env), patch("dev.e2e.backup.Peer", HostPeer):
                scenario = self.scenario(out)
                cases = BackupCases(scenario, "Notes.txt")
                cases.kept_shares = {}
                for name, case in cases.cases():
                    with self.subTest(name):
                        scenario.ui.nodes = [NODE]
                        case()

    def test_a_failed_look_at_the_keyboard_is_repeated(self):
        for looks, presses in (([None, True, False], 1), ([None, False, False], 0), ([True, True, False], 1)):
            with self.subTest(looks), tempfile.TemporaryDirectory() as directory:
                scenario = self.scenario(Path(directory))
                scenario.wait.side_effect = lambda seconds, description, observer: scenario.waits.wait(seconds, description, observer)
                scenario.observe_text.side_effect = looks
                cases = BackupCases.__new__(BackupCases)
                cases.s, cases.ui = scenario, scenario.ui
                cases.hide_keyboard()
                self.assertEqual(scenario.ui.key.call_count, presses)

    def test_playback_refuses_the_backup_part(self):
        with tempfile.TemporaryDirectory() as directory:
            scenario = self.scenario(Path(directory))
            with patch.dict(os.environ, {"E2E_SCENARIOS": "backup", "E2E_VLC_APK": "vlc.apk"}):
                with self.assertRaisesRegex(Failure, "without the scenarios"):
                    Scenario.run(scenario)
            scenario.device_setup.assert_not_called()

    def test_an_unexpected_error_fails_its_case_only(self):
        with tempfile.TemporaryDirectory() as directory:
            scenario = self.scenario(Path(directory))
            ran = []
            cases = [("broken", lambda: {}["missing"]), ("next", lambda: ran.append("next"))]
            with redirect_stderr(io.StringIO()) as errors:
                self.assertEqual(Scenario.run_cases(scenario, "Cases", "case", cases), ["broken"])
            self.assertEqual(ran, ["next"])
            self.assertIn("KeyError", errors.getvalue())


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
        # One exception's stack trace holds the same frame several times: that is one error.
        trace = ["W AvoskaEngine: read discovery", *["W AvoskaEngine: \tat okhttp3.Chain.proceed(Chain.kt:332)"] * 5, "W AvoskaEngine: \t... 25 more"]
        self.assertEqual(repeated_errors(log(*trace)), [])
        self.assertEqual(repeated_errors(log(*trace * 3)), ["W AvoskaEngine: read discovery"])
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
