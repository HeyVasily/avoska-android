#!/usr/bin/env python3
"""Host tests for dev/device-wait.sh and the observers that conclude an absence.

An absence observer (process_gone, app_task_gone, syncthing_closed, top_activity) may answer "no"
or "gone" only from a completed device read. Against a stalled adb, `device offline`, exit 255,
output without the sentinel and empty output it answers unknown (2), and its wait never succeeds.
A wait whose observer reaches a log function (log_source) fails the run, however it was called.
"""
import json
import os
from pathlib import Path
import re
import shlex
import struct
import subprocess
import tempfile
import unittest

DEV = Path(__file__).resolve().parent
FAKE_ADB = r"""#!/usr/bin/env python3
import json, os, re, shlex, sys, time
mode = os.environ.get("FAKE", "complete")
cmd = sys.argv[-1]
trailer = re.search(r"echo (AVOSKA-RC-[0-9a-f]{32}=)\$avoska_rc$", cmd)
if mode == "stall":
    time.sleep(30)
elif mode == "offline":
    print("error: device offline", file=sys.stderr)
    sys.exit(1)
elif mode == "exit255":
    sys.exit(255)
elif mode == "no-sentinel":
    print("partial output")
elif mode == "empty":
    pass
elif mode in ("lookalike-cut", "lookalike-zero"):
    print("some output\nAVOSKA-RC=0")
    sys.exit(255 if mode == "lookalike-cut" else 0)
else:
    canned = {
        "pidof": ("", 1),
        "am stack list": ("RootTask id=1 type=home\n  taskId=1: com.android.launcher3/.Launcher\n", 0),
        "cat /proc/net/tcp": ("  sl  local_address rem_address   st tx_queue rx_queue tr tm->when retrnsmt   uid  timeout inode\n"
                              "   0: 00000000:55F0 00000000:0000 0A 00000000:00000000 00:00000000 10123 0 1 1\n", 0),
        "dumpsys activity activities": ("ACTIVITY MANAGER ACTIVITIES (dumpsys activity activities)\n"
                                        "Display #0\ntopResumedActivity=null\n", 0),
    }
    answers = {**canned, **json.loads(os.environ.get("ANSWERS", "{}"))}
    if mode == "lookalike-complete":
        answers = {"example": ("AVOSKA-RC=3\nAVOSKA-RC=0\n", 0)}
    if mode == "quoted-path":
        name = "Owner's notes [copy].pdf"
        path = f"files/library/{name}"
        args = shlex.split(cmd.split("; avoska_rc=")[0])
        if args == ["run-as", "app.avoska", "find", "files", "-path", "files/library/*", "-type", "f",
                    "-name", r"Owner's notes \[copy].pdf"]:
            answers = {cmd: (path + "\n", 0)}
        elif args == ["run-as", "app.avoska", "sha256sum", path]:
            answers = {cmd: ("2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824  " + path + "\n", 0)}
    if cmd.startswith("timeout 15 nc"):
        request = sys.stdin.buffer.read()
        if (not request.startswith(b"GET /rest/noauth/health HTTP/1.0\r\n")
                or b"X-API-Key: fake-key\r\n" not in request or "fake-key" in cmd):
            sys.exit("invalid phone request")
    for key, answer in answers.items():
        if cmd.startswith(key):
            out, rc, err, transport, end = (list(answer) + [None] * 5)[:5]
            print(out, end="")
            if err:
                print(err, file=sys.stderr)
            if end != "cut":
                assert trailer, cmd
                print(f"\n{trailer[1]}{rc}")
            sys.exit(transport or 0)
    sys.exit(f"unexpected command {cmd}")
"""

# (script, function, arguments, helper functions it needs)
OBSERVERS = [
    ("instrumented-tests.sh", "process_gone", "1234", []),
    ("instrumented-tests.sh", "app_task_gone", "", ["task_list", "output_has_local"]),
    ("bundle-smoke.sh", "syncthing_closed", "10123", ["loopback_listeners"]),
    ("e2e-emulator.sh", "top_activity", "", []),
]
FAILURES = ("stall", "offline", "exit255", "no-sentinel", "empty")


def function(script, name):
    """The definition of a top-level or indented function in a script, by its text."""
    text = (DEV / script).read_text()
    m = re.search(rf"^(\s*){name}\(\) \{{.*?^\1\}}$", text, re.S | re.M)
    if not m:
        m = re.search(rf"^(\s*){name}\(\) \{{[^\n]*\}}$", text, re.M)
    assert m, f"{name} not found in {script}"
    return m.group(0)


def run_bash(body, env=None, timeout=60):
    with tempfile.TemporaryDirectory() as d:
        adb = Path(d) / "adb"
        adb.write_text(FAKE_ADB)
        adb.chmod(0o700)
        out = Path(d) / "out"
        out.mkdir()
        script = f"""
set -uo pipefail
OUT={out}
PKG=app.avoska
ROOT={shlex.quote(str(DEV.parent))}
SYNC_JOB=71 JOB_RUNNING_ID=710 RESULT_ID=712
REST_LISTENER=0100007F:1F90
die() {{ echo "DIE: $*"; exit 1; }}
source {DEV / 'device-wait.sh'}
{body}
"""
        return subprocess.run(["bash", "-c", script], capture_output=True, text=True, timeout=timeout,
                              env={**os.environ, "PATH": f"{d}:{os.environ['PATH']}", **(env or {})})


class AbsenceObserverTest(unittest.TestCase):
    def check(self, script, name, args, helpers, mode):
        defs = "\n".join(function(script, f) for f in helpers + [name])
        body = f"""{defs}
rc=0
WAIT_DEADLINE=$(($(now_us) + 300000)) {name} {args} >/dev/null 2>&1 || rc=$?
echo "direct=$rc"
if WAIT_SCALE_US=200000 wait_until 2 "{name}" {name} {args} 2>/dev/null; then echo wait=ok; else echo wait=timeout; fi
"""
        return run_bash(body, {"FAKE": mode})

    def test_incomplete_reads_are_unknown_and_never_satisfy_the_wait(self):
        for script, name, args, helpers in OBSERVERS:
            for mode in FAILURES:
                with self.subTest(observer=name, adb=mode):
                    result = self.check(script, name, args, helpers, mode)
                    self.assertIn("direct=2", result.stdout, result.stdout + result.stderr)
                    self.assertIn("wait=timeout", result.stdout, result.stdout + result.stderr)

    def test_a_completed_read_concludes(self):
        for script, name, args, helpers in OBSERVERS:
            with self.subTest(observer=name):
                result = self.check(script, name, args, helpers, "complete")
                expected = "direct=1" if name == "top_activity" else "direct=0"
                self.assertIn(expected, result.stdout, result.stdout + result.stderr)


def run_observer(script, names, call, answers, extra=""):
    defs = "\n".join(function(script, name) for name in names.split())
    return run_bash(f"""
{defs}
{extra}
rc=0
{call} || rc=$?
printf 'direct=%s\n' "$rc"
""", {"ANSWERS": json.dumps(answers)})


class CompletedReadTest(unittest.TestCase):
    def test_payload_lookalikes_and_failed_transport(self):
        body = """
rc=0
device_sh example || rc=$?
printf 'status=%s remote=%s\n%s\n' "$rc" "$DEVICE_RC" "$DEVICE_OUT"
"""
        result = run_bash(body, {"FAKE": "lookalike-complete"})
        self.assertIn("status=0 remote=0\nAVOSKA-RC=3\nAVOSKA-RC=0", result.stdout)
        for mode in ("lookalike-cut", "lookalike-zero"):
            result = run_bash(body, {"FAKE": mode})
            self.assertIn("status=2 remote=\n", result.stdout)
        # Even the genuine trailer does not count if the transport itself failed.
        result = run_bash(body, {"ANSWERS": json.dumps({"example": ["payload", 0, None, 255]})})
        self.assertIn("status=2 remote=\n", result.stdout)

    def test_a_fresh_trailer_is_required_for_each_read(self):
        result = run_bash(r"""
timeout() {
  local trailer="$*"
  trailer="${trailer##*echo }"
  trailer="${trailer%%\$*}"
  if [ -e "$OUT/first-trailer" ]; then
    cat "$OUT/first-trailer"
  else
    printf '\n%s0\n' "$trailer" >"$OUT/first-trailer"
    cat "$OUT/first-trailer"
  fi
}
device_sh example && echo first=ok
rc=0
device_sh example || rc=$?
echo "second=$rc"
""")
        self.assertIn("first=ok\nsecond=2", result.stdout, result.stdout + result.stderr)

    def test_partial_or_malformed_process_and_job_state_is_unknown(self):
        script = "instrumented-tests.sh"
        checks = (
            ("app_running", "app_running", {"pidof": ["123", 0, None, 255]}, 2),
            ("app_running", "app_running", {"pidof": ["not a pid\n", 0]}, 2),
            ("process_gone", "process_gone 123", {"pidof": ["", 0]}, 2),
            ("job_state job_is job_gone", "job_gone",
             {"cmd jobscheduler": ["Could not find job 71", 23, None, 124, "cut"]}, 2),
            ("job_state job_is job_gone", "job_gone",
             {"cmd jobscheduler": ["Could not find job 71\n", 23]}, 2),
            ("job_state job_is job_gone", "job_gone",
             {"cmd jobscheduler": ["unknown(u0a123/jid71)\nCould not find job 71 in package app.avoska / user 0\n", 23]}, 0),
            ("job_state job_is job_active", "job_active", {"cmd jobscheduler": ["active\n ready\n\n", 0]}, 0),
            ("job_state job_is job_active", "job_active", {"cmd jobscheduler": ["active\n error\n\n", 0]}, 2),
            ("job_state job_settled", "job_settled 123", {"cmd jobscheduler": ["", 0]}, 2),
        )
        for names, call, answers, status in checks:
            with self.subTest(call=call, answers=answers):
                result = run_observer(script, names, call, answers, "restarted_from() { return 1; }")
                self.assertIn(f"direct={status}", result.stdout, result.stdout + result.stderr)

    def test_notification_prefix_followed_by_a_dump_error_is_unknown(self):
        helpers = "notifications app_notification output_has_local"
        error = "Error dumping service info: (Broken pipe) notification"
        for name, record in (("job_healthy", "710"), ("stop_shown", "712")):
            snapshot = ("Current Notification Manager state:\n  Notification List:\n"
                        f"    NotificationRecord(pkg=app.avoska user=0 id={record} tag=null)\n"
                        "       android.title=String (Sync stopped)\n    mArchive=Archive (0 notifications)\n")
            for output, stderr, status in ((snapshot, error, 2), (snapshot + error, None, 2),
                                           (snapshot, None, 0), (snapshot.split("mArchive")[0], None, 2)):
                with self.subTest(observer=name, output=output, stderr=stderr):
                    result = run_observer("instrumented-tests.sh", f"{helpers} {name}", f"{name} 123",
                                          {"dumpsys notification": [output, 0, stderr]},
                                          "same_process() { return 0; }\njob_active() { return 0; }")
                    self.assertIn(f"direct={status}", result.stdout, result.stdout + result.stderr)

    def test_device_condition_rejects_missing_state_or_stderr(self):
        samples = (
            ("jobs_see_doze", "dumpsys jobscheduler", "DeviceIdleJobsController:\n  Idle mode: true\n"),
            ("battery_saver_on", "settings get", "1\n"),
            ("notifications_denied", "dumpsys package", "android.permission.POST_NOTIFICATIONS: granted=false\n"),
        )
        for observer, command, payload in samples:
            for output, stderr, status in ((payload, None, 0), (payload, "device error", 2), ("", None, 2)):
                with self.subTest(observer=observer, output=output, stderr=stderr):
                    result = run_observer("instrumented-tests.sh", observer, observer, {command: [output, 0, stderr]})
                    self.assertIn(f"direct={status}", result.stdout, result.stdout + result.stderr)

    def test_truncated_or_failed_health_response_cannot_save_a_listener(self):
        request = "printf 'GET /rest/noauth/health"
        body = '{"status":"OK"}\n'
        headers = f"HTTP/1.0 200 OK\r\nContent-Length: {len(body)}\r\n\r\n"
        table = ("sl local_address rem_address st tx_queue rx_queue tr tm->when retrnsmt uid timeout inode\n"
                 "0: 0100007F:1F90 00000000:0000 0A 00000000:00000000 00:00000000 00000000 10123 0 1\n")
        for response, remote, stderr, transport, status in (
            (headers + body[:-2], 0, None, 124, 2),
            (headers + body[:-2], 124, None, 0, 2),
            (headers + body[:-2], 0, None, 0, 2),
            (headers + body[:-1], 0, None, 0, 2),
            ("HTTP/1.0 200 OK\r\n\r\n" + body[:-2], 0, None, 0, 2),
            (headers + body, 0, "read failed", 0, 2),
            ("HTTP/1.0 404 Not Found\r\nContent-Length: 0\r\n\r\n", 0, None, 0, 1),
            (headers + body, 0, None, 0, 0),
        ):
            with self.subTest(response=response, remote=remote, transport=transport, stderr=stderr):
                result = run_observer("bundle-smoke.sh", "loopback_listeners rest_health syncthing_ready",
                                      'syncthing_ready 10123; rc=$?; echo "listener=$REST_LISTENER"; (exit "$rc")',
                                      {"cat /proc/net/tcp": [table, 0], request: [response, remote, stderr, transport]},
                                      "REST_LISTENER=")
                self.assertIn(f"direct={status}", result.stdout, result.stdout + result.stderr)
                self.assertIn("listener=" + ("0100007F:1F90" if status == 0 else "") + "\n", result.stdout)

    def test_staged_parts_and_inventory_require_a_completed_find(self):
        for payload, rc, trailer, part, inventory in (
            ("", 0, None, 1, 0),
            ("files/library/staging/1.part\n", 0, None, 0, 0),
            ("files/library/staging/1.part\n", 0, "cut", 2, 2),
            ("", 0, "cut", 2, 2),
            ("", 1, None, 2, 2),
        ):
            for function_name, status in (("has_part", part), ("library_regular_files", inventory)):
                with self.subTest(payload=payload, rc=rc, trailer=trailer, function=function_name):
                    result = run_observer("e2e-emulator.sh", function_name, function_name,
                                          {"run-as app.avoska find": [payload, rc, None, 0, trailer]})
                    self.assertIn(f"direct={status}\n", result.stdout, result.stdout + result.stderr)

    def test_phone_response_needs_completed_transport_and_valid_http(self):
        config = ("<gui enabled=\"true\">\n<address>127.0.0.1:8384</address>\n"
                  "<apikey>fake-key</apikey>\n</gui>\n")
        response = 'HTTP/1.0 200 OK\r\nContent-Length: 2\r\n\r\n{}'
        refusal = "nc: connect: Connection refused\n"
        for payload, remote, transport, trailer, status in (
            (response, 0, 0, None, 0),
            (response[:-1], 0, 0, None, 2),
            (response, 0, 255, None, 2),
            (response, 0, 0, "cut", 2),
            ("", 0, 0, None, 2),
            (refusal, 1, 0, None, 1),
            (refusal, 1, 0, "cut", 2),
            ("nc: Timeout\n", 1, 0, None, 2),
        ):
            with self.subTest(payload=payload, remote=remote, transport=transport, trailer=trailer):
                result = run_observer("e2e-emulator.sh", "phone", "phone GET /rest/noauth/health >/dev/null",
                                      {"run-as app.avoska cat": [config, 0],
                                       "timeout 15 nc": [payload, remote, None, transport, trailer]})
                self.assertIn(f"direct={status}\n", result.stdout, result.stdout + result.stderr)

    def test_published_file_absence_requires_a_successful_find(self):
        names = "library_file library_has"
        for answer, status in ((["", 0, None, 0, "cut"], 2), (["", 1], 2),
                               (["", 0, "find: permission denied"], 2), (["", 0], 0)):
            result = run_observer("e2e-emulator.sh", names, "not library_has Notes.pdf",
                                  {"run-as app.avoska find": answer})
            self.assertIn(f"direct={status}", result.stdout, result.stdout + result.stderr)

    def test_find_and_digest_quote_remote_paths(self):
        defs = "\n".join(function("e2e-emulator.sh", f) for f in ("library_file", "matches_peer_file"))
        result = run_bash(f"""
{defs}
PEER_DIR=$OUT
name="Owner's notes [copy].pdf"
printf 'hello' >"$PEER_DIR/$name"
matches_peer_file "$name"
""", {"FAKE": "quoted-path"})
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)

    def test_activity_dump_with_a_service_error_is_unknown(self):
        for message in ("Error dumping service info: (Broken pipe) activity", "*** SERVICE activity DUMP TIMEOUT"):
            result = run_observer("e2e-emulator.sh", "top_activity", "not top_activity",
                                  {"dumpsys activity activities": [f"ACTIVITY MANAGER ACTIVITIES\n{message}\n", 0]})
            self.assertIn("direct=2", result.stdout, result.stdout + result.stderr)


class LogSourceGuardTest(unittest.TestCase):
    CALLS = {
        "directly": "wait_until 2 w marked",
        "via not": "wait_until 2 w not marked",
        "quoted": 'wait_until 2 w "marked"',
        "through a subshell": "wait_until 2 w in_subshell",
        "nested": "wait_until 2 w nested",
        "nested through a subshell": "wait_until 2 w nested_subshell",
        "through a variable": 'f=marked; wait_until 2 w "$f"',
    }

    def test_a_wait_that_reaches_a_log_function_dies(self):
        for how, call in self.CALLS.items():
            with self.subTest(how=how):
                result = run_bash(f"""
marked() {{ log_source; return 1; }}
in_subshell() {{ local x; x="$(marked)"; return 1; }}
nested() {{ log_source; wait_until 2 inner true; }}
nested_subshell() {{ (wait_until 2 inner marked) || true; }}
{call}
echo survived
""", {"FAKE": "empty"})
                self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
                self.assertIn("DIE: the wait for", result.stdout)
                self.assertNotIn("survived", result.stdout)

    def test_a_log_function_outside_waits_is_allowed(self):
        result = run_bash("""
marked() { log_source; return 0; }
state() { return 0; }
marked
wait_until 2 w state && echo waited
""", {"FAKE": "empty"})
        self.assertIn("waited", result.stdout, result.stderr)

    def test_transfer_progress_checks_share_the_log_guard(self):
        result = run_observer("instrumented-tests.sh", "checks_known progress_seen keeps_running",
                              "keeps_running background 123 marked", {},
                              "CHECKS_AHEAD=10\nchecks_in() { echo 3; }\nmarked() { log_source; return 0; }")
        self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
        self.assertIn("DIE: the wait for", result.stdout)

    def test_other_harnesses_mark_reads_before_running_adb(self):
        for script, name in (("instrumented-tests.sh", "check_crashes"), ("instrumented-tests.sh", "read_crash_log"),
                             ("instrumented-tests.sh", "read_panic_log"), ("bundle-smoke.sh", "read_device_id"),
                             ("bundle-smoke.sh", "read_crash_log")):
            with self.subTest(script=script, name=name):
                result = run_observer(script, name, f"wait_until 2 w {name} 123", {},
                                      'adb() { [ -s "$OUT/log-source.mark" ] || touch "$OUT/unmarked"; return 1; }\n'
                                      'trap \'[ ! -e "$OUT/unmarked" ] || echo unmarked\' EXIT\n'
                                      'fail() { :; }\ncrash_interval_start() { :; }')
                self.assertIn("DIE: the wait for", result.stdout + result.stderr)
                self.assertNotIn("unmarked", result.stdout)


class WaitUntilTest(unittest.TestCase):
    def test_no_poll_starts_after_the_deadline_and_the_last_one_is_reported(self):
        result = run_bash("""
n=0
poll() { n=$((n + 1)); echo "poll $n"; return 2; }
wait_until 2 w poll || true
echo "polls=$n"
echo "last=$WAIT_LAST"
""", {"FAKE": "empty"})
        polls = int(re.search(r"polls=(\d+)", result.stdout).group(1))
        self.assertLessEqual(polls, 3)
        self.assertIn(f"last=unknown (status 2): poll {polls}", result.stdout)
        self.assertIn(f"last observation: unknown (status 2): poll {polls}", result.stderr)

    def test_poll_and_adb_share_the_fractional_deadline(self):
        names = ("probe_read", "probe_eval", "probe_in", "same_process", "restriction_stop_in")
        defs = "\n".join(function("instrumented-tests.sh", name) for name in names)
        result = run_bash(defs + r"""
echo 1500000 >"$OUT/clock"
now_us() { cat "$OUT/clock"; }
sleep() { echo 3500000 >"$OUT/clock"; }
timeout() {
  shift 3
  echo "$1" >>"$OUT/limits"
  echo 1900000 >"$OUT/clock"
  shift
  "$@"
}
SECONDS=100
wait_until 2 restriction restriction_stop_in 123 0 || true
echo "limits=$(cat "$OUT/limits")"
echo "last=$WAIT_LAST"
""", {"FAKE": "offline"})
        self.assertIn("limits=2.000000\n", result.stdout)
        self.assertIn("device offline", result.stderr)
        self.assertNotIn("run out of time", result.stdout + result.stderr)


class FrameTest(unittest.TestCase):
    def test_index_rejects_a_frame_cut_by_four_bytes(self):
        with tempfile.TemporaryDirectory() as d:
            path = Path(d) / "frame.raw"
            frame = struct.pack("<4I", 10, 4, 1, 1) + bytes((230, 0, 0, 255)) * 40
            for data, status in ((frame, 0), (frame[:-4], 1), (frame[:8], 1)):
                path.write_bytes(data)
                result = subprocess.run(["python3", "-I", DEV / "e2e-clip.py", "index", path],
                                        capture_output=True, text=True)
                self.assertEqual(result.returncode, status, result.stdout + result.stderr)
                if status == 0:
                    self.assertEqual(result.stdout.strip(), "0")

    def test_only_decoded_subtitles_count_towards_eight_samples(self):
        result = run_bash(function("e2e-emulator.sh", "subtitle_sample") + r"""
RAW="$OUT/frame.raw"
SUBTITLE_SAMPLES=0 SUBTITLE_BEST=0
adb() { printf 'cut frame'; }
for _ in {1..8}; do
  rc=0
  subtitle_sample || rc=$?
  [ "$rc" = 2 ] || exit 1
done
echo "samples=$SUBTITLE_SAMPLES"
""")
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn("samples=0", result.stdout)


if __name__ == "__main__":
    unittest.main()
