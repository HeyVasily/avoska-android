#!/usr/bin/env python3
"""Host tests for dev/crash-coverage.py: empty, cleared, rotated and intact crash buffers, and marking."""
import os
import pathlib
import subprocess
import sys
import tempfile
import time
import unittest

SCRIPT = os.path.join(os.path.dirname(os.path.abspath(__file__)), "crash-coverage.py")
PKG = "app.avoska"
MARKER = "crash-interval-1765000000-4242"
HEADER = "--------- beginning of crash\n"
MARK_LINE = f"1765000000.100  2000  2000 I AvoskaCrashCheck: {MARKER}\n"
CRASH = (
    "1765000001.200  5850  5850 E AndroidRuntime: FATAL EXCEPTION: main\n"
    f"1765000001.200  5850  5850 E AndroidRuntime: Process: {PKG}, PID: 5850\n"
)
OTHER_CRASH = "1765000001.300  6000  6000 E AndroidRuntime: Process: org.videolan.vlc, PID: 6000\n"


def run(dump, marker=MARKER):
    with tempfile.TemporaryDirectory() as d:
        path = os.path.join(d, "crash.txt")
        with open(path, "w", encoding="utf-8") as f:
            f.write(dump)
        p = subprocess.run([sys.executable, "-I", SCRIPT, "check", path, marker, PKG], capture_output=True, text=True)
    return p.returncode, p.stdout, p.stderr


# A fake adb: the shell write appends the marker to the buffer file from the Nth write on (LAND_AT),
# logcat -d -b crash prints the buffer file.
FAKE_ADB = r"""#!/usr/bin/env python3
import os, pathlib, sys
d = pathlib.Path(os.environ["FAKE_DIR"])
writes = d / "writes"
args = sys.argv[1:]
import time
time.sleep(float(os.environ.get("ADB_DELAY", "0")))
if args[0] == "shell":
    n = int(writes.read_text()) + 1 if writes.exists() else 1
    writes.write_text(str(n))
    (d / "command").write_text(args[1])
    land = int(os.environ["LAND_AT"])
    if land and n >= land:
        with open(d / "buffer", "a") as f:
            f.write(os.environ.get("LANDED", "1765000000.100  2000     1 I AvoskaCrashCheck: ") + os.environ["MARKER"] + "\n")
elif args[:4] == ["logcat", "-d", "-b", "crash"]:
    print("--------- beginning of crash")
    if (d / "buffer").exists():
        print((d / "buffer").read_text(), end="")
else:
    sys.exit(f"unexpected adb call {args}")
"""


def mark(land_at, marker=MARKER, **env_extra):
    with tempfile.TemporaryDirectory() as d:
        adb = os.path.join(d, "adb")
        with open(adb, "w") as f:
            f.write(FAKE_ADB)
        os.chmod(adb, 0o700)
        env = {**os.environ, "PATH": f"{d}:{os.environ['PATH']}", "FAKE_DIR": d, "LAND_AT": str(land_at),
               "MARKER": marker, **env_extra}
        p = subprocess.run([sys.executable, "-I", SCRIPT, "mark", marker], capture_output=True, text=True,
                           env=env, timeout=60)
        path = pathlib.Path(d)
        writes = int((path / "writes").read_text()) if (path / "writes").exists() else 0
        command = (path / "command").read_text() if writes else ""
    return p.returncode, writes, command, p.stderr


class MarkTest(unittest.TestCase):
    def test_marks_the_crash_buffer_through_logd(self):
        status, writes, command, _ = mark(1)
        self.assertEqual((status, writes), (0, 1))
        self.assertIn("nc -U -u", command)
        self.assertIn("/dev/socket/logdw", command)
        # LOG_ID_CRASH first, then the INFO priority, tag and marker, each NUL-terminated.
        self.assertTrue(command.startswith("printf '\\004"))
        tail = "".join(f"\\{b:03o}" for b in b"\x04AvoskaCrashCheck\0" + MARKER.encode() + b"\0")
        self.assertIn(tail + "'", command)

    def test_a_write_that_did_not_land_is_retried(self):
        status, writes, _, _ = mark(3)
        self.assertEqual((status, writes), (0, 3))

    def test_a_marker_that_never_lands_fails(self):
        status, writes, _, err = mark(0)
        self.assertEqual((status, writes), (3, 5))
        self.assertIn("could not mark the crash buffer", err)

    def test_marking_keeps_one_budget(self):
        started = time.monotonic()
        status, writes, _, err = mark(0, ADB_DELAY="1", CRASH_MARK_SECONDS="3")
        self.assertEqual(status, 3)
        self.assertLess(time.monotonic() - started, 6)
        self.assertLessEqual(writes, 2)
        self.assertIn("within 3s", err)
        self.assertIn("last write: exit 0", err)

    def test_a_lookalike_entry_does_not_confirm_the_marker(self):
        status, _, _, err = mark(1, LANDED="1765000000.100  2000     1 I AvoskaCrashCheckOther: ")
        self.assertEqual(status, 3)
        self.assertIn("the marker is not in the crash buffer", err)

    def test_an_unsafe_marker_is_refused(self):
        status, writes, _, _ = mark(1, marker="x'; reboot")
        self.assertEqual((status, writes), (3, 0))


class CrashCoverageTest(unittest.TestCase):
    def test_empty_dump_has_no_coverage(self):
        self.assertEqual(run("")[0], 2)
        self.assertEqual(run("\n")[0], 2)

    def test_cleared_buffer_has_no_coverage(self):
        status, _, err = run(HEADER)
        self.assertEqual(status, 2)
        self.assertIn(MARKER, err)

    def test_rotated_buffer_has_no_coverage_even_with_a_crash_in_it(self):
        self.assertEqual(run(HEADER + CRASH)[0], 2)

    def test_intact_interval_without_a_crash_passes(self):
        self.assertEqual(run(HEADER + MARK_LINE + OTHER_CRASH)[0], 0)

    def test_crash_after_the_marker_fails_and_is_printed(self):
        status, out, _ = run(HEADER + MARK_LINE + CRASH)
        self.assertEqual(status, 1)
        self.assertIn(f"Process: {PKG}", out)

    def test_every_form_of_the_process_name_counts(self):
        for line in (f"E AndroidRuntime: Process: {PKG}:sync, PID: 7", f"F DEBUG   : Cmdline: {PKG}",
                     f"F DEBUG   : pid: 7, tid: 9, name: Thread-2  >>> {PKG} <<<", f"F DEBUG   : pid: 7  >>> {PKG}:sync <<<",
                     f"F libc    : Fatal signal 6 (SIGABRT), code -1 in tid 9 (Thread-2), pid 7 ({PKG})"):
            with self.subTest(line=line):
                status, out, _ = run(HEADER + MARK_LINE + f"1765000001.2  7  9 {line}\n")
                self.assertEqual((status, out.count(PKG)), (1, 1))

    def test_a_package_whose_name_only_starts_the_same_is_another_app(self):
        other = f"{PKG}.e2e.screens"
        dump = HEADER + MARK_LINE + (
            f"1765000001.2  7  9 E AndroidRuntime: Process: {other}, PID: 7\n"
            f"1765000001.2  7  9 E AndroidRuntime: \tat {other}.ScreenReader.onStart(ScreenReader.kt:38)\n"
            f"1765000001.3  8  8 F DEBUG   : pid: 7, tid: 9, name: Instr  >>> {other} <<<\n")
        self.assertEqual(run(dump)[:2], (0, ""))
        status, out, _ = run(dump + CRASH)
        self.assertEqual(status, 1)
        self.assertIn(f"Process: {PKG}, PID", out)

    def test_crash_before_the_marker_belongs_to_an_earlier_interval(self):
        self.assertEqual(run(HEADER + CRASH + MARK_LINE)[0], 0)

    def test_the_last_marker_starts_the_interval(self):
        self.assertEqual(run(HEADER + MARK_LINE + CRASH + MARK_LINE)[0], 0)

    def test_another_marker_is_no_coverage(self):
        self.assertEqual(run(HEADER + MARK_LINE + CRASH, marker="crash-interval-other")[0], 2)

    def test_marker_text_in_another_tag_is_no_coverage(self):
        self.assertEqual(run(HEADER + f"1765000000.1  1  1 I Other: {MARKER}\n")[0], 2)

    def test_lookalike_tags_are_not_the_marker(self):
        for line in (f"1765000000.1  1  1 I AvoskaCrashCheckOther: {MARKER}\n",
                     f"1765000000.1  1  1 I Other: saw AvoskaCrashCheck: {MARKER}\n",
                     f"1765000000.1  1  1 W AvoskaCrashCheck: {MARKER}\n",
                     f"1765000000.1  1  1 I AvoskaCrashCheck: {MARKER} later\n"):
            with self.subTest(line=line):
                self.assertEqual(run(HEADER + line)[0], 2)

    def test_a_later_lookalike_does_not_move_the_interval(self):
        lookalike = f"1765000002.1  1  1 I Other: AvoskaCrashCheck: {MARKER}\n"
        self.assertEqual(run(HEADER + MARK_LINE + CRASH + lookalike)[0], 1)

    def test_another_dump_format_is_no_coverage(self):
        self.assertEqual(run(HEADER + f"12-07 02:38:45.084  2000  2000 I AvoskaCrashCheck: {MARKER}\n")[0], 2)

    def test_crlf_lines(self):
        self.assertEqual(run((HEADER + MARK_LINE + CRASH).replace("\n", "\r\n"))[0], 1)

    def test_usage_error(self):
        self.assertEqual(run(HEADER, marker="")[0], 3)


if __name__ == "__main__":
    unittest.main()
