"""Device observers against a fake executable adb."""

import base64
import hashlib
import json
import os
from pathlib import Path
import re
import struct
import subprocess
import tempfile
import unittest
import zlib
from unittest.mock import Mock, call, patch

from dev.e2e.device import CLOSE_DIALOGS, Device, Failure, PACKAGES, PROBE_STATE, REFUSED, WINDOWS, negate, waits
from dev.e2e.run import (
    FOLDER, SERIES_FILES, Scenario, background_sync_restarted, background_transfer_finished, main, not_local,
    sync_published_with_reuse,
)
from dev.e2e.screen import READ, START
from dev.e2e.ui import UI
from dev.e2e.vlc import CLIP, CLIP_PATH, Playback

FAKE_ADB = r"""#!/usr/bin/env python3
import json, os, re, shlex, sys, time
args = sys.argv[1:]
command = args[-1].split("; avoska_rc=")[0]
mode = os.environ.get("FAKE_ADB_MODE")
if args == ["logcat", "-d"]:
    print("fake device log")
    sys.exit(0)
if mode == "screenshot":
    if args[:2] == ["exec-out", "screencap"]:
        import base64
        sys.stdout.buffer.write(base64.b64decode(os.environ["FAKE_PNG"]))
        if os.environ.get("FAKE_WINDOWS_AFTER_CAPTURE"):
            open(os.environ["FAKE_DIALOG_MARKER"], "w").close()
        sys.exit(0)
    if "; avoska_rc=" not in args[-1]:
        sys.exit(0)
elif mode and mode != "no_key":
    if mode == "stall":
        time.sleep(30)
    elif mode == "offline":
        print("error: device offline", file=sys.stderr)
        sys.exit(1)
    elif mode == "exit255":
        sys.exit(255)
    elif mode == "lookalike":
        print("partial\nAVOSKA-RC=0")
    sys.exit(0)
answer = json.loads(os.environ["FAKE_ADB_ANSWERS"]).get(command)
if not answer:
    sys.exit(f"unexpected fake adb command: {shlex.split(command)}")
payload, remote, behavior = answer
if command == "dumpsys window displays && dumpsys window windows" and os.path.exists(os.environ.get("FAKE_DIALOG_MARKER", "")):
    payload = os.environ["FAKE_WINDOWS_AFTER_CAPTURE"]
if command.startswith("timeout 15 nc "):
    req = sys.stdin.buffer.read()
    assert req.startswith(b"GET /rest/noauth/health HTTP/1.0\r\n")
    expected_key = b"X-API-Key: fake-key\r\n"
    assert (expected_key in req) == (mode != "no_key")
    assert "fake-key" not in command
print(payload, end="")
if behavior == "stderr":
    print("truncated read", file=sys.stderr)
if behavior != "cut":
    marker = re.search(r"(AVOSKA-RC-[0-9a-f]{32}=)%s", args[-1])
    assert marker and args[:2] == ["shell", "-T"]
    print(f"\n{marker[1]}{remote}")
if behavior == "transport":
    sys.exit(255)
"""

CLEAR_WINDOWS = """WINDOW MANAGER DISPLAY CONTENTS (dumpsys window displays)
  mCurrentFocus=Window{abc123 u0 app.avoska/.MainActivity}
WINDOW MANAGER WINDOWS (dumpsys window windows)
  Window #0 Window{def456 u0 StatusBar}:
    mAttrs={(0,0)(fillxwrap) ty=STATUS_BAR}
    mHasSurface=true isReadyForDisplay()=true
      mDrawState=HAS_DRAWN mLastHidden=false
  Window #1 Window{abc123 u0 app.avoska/.MainActivity}:
    mHasSurface=true isReadyForDisplay()=true
"""
PHONE_PACKAGES = "package:android\npackage:com.android.systemui\n"
# An Automated Test Device image has System UI overlays but no System UI.
ATD_PACKAGES = "package:android\npackage:com.android.systemui.emulation.pixel_7\npackage:com.android.fakesystemapp\n"
ATD_WINDOWS = """WINDOW MANAGER DISPLAY CONTENTS (dumpsys window displays)
  mCurrentFocus=Window{abc123 u0 com.android.fakesystemapp/.launcher.EmptyHomeActivity}
WINDOW MANAGER WINDOWS (dumpsys window windows)
  Window #0 Window{abc123 u0 com.android.fakesystemapp/.launcher.EmptyHomeActivity}:
    mAttrs={(0,0)(fillxfill) ty=BASE_APPLICATION}
    mHasSurface=true isReadyForDisplay()=true
"""
# The launcher's navigation bar window, recorded on API 36.
NAVIGATION_BARS = Path(__file__).resolve().parents[1] / "testdata" / "navigation-bar"
ACTIVITY = "dumpsys activity activities"
EMPTY_ACTIVITIES = "ACTIVITY MANAGER ACTIVITIES (dumpsys activity activities)\n"
LIBRARY = "run-as app.avoska find files -path 'files/library/*' -type f"
ALL_PARTS = LIBRARY + " -name '*.part'"
PARTS = ALL_PARTS + " -size +0c"


def sample_png():
    def chunk(kind, data):
        return struct.pack(">I", len(data)) + kind + data + struct.pack(">I", zlib.crc32(kind + data))

    signature = b"\x89PNG\r\n\x1a\n"
    header = chunk(b"IHDR", struct.pack(">IIBBBBB", 1, 1, 8, 2, 0, 0, 0))
    data = chunk(b"IDAT", zlib.compress(b"\0\x01\x02\x03"))
    return signature + header + data + chunk(b"IEND", b"")


def set_focus(dump, line):
    return re.sub(r"mCurrentFocus=.*", line, dump)


def add_window(title, package, kind, *, focused=False, dump=CLEAR_WINDOWS):
    if focused:
        dump = set_focus(dump, f"mCurrentFocus=Window{{efab12 u0 {title}}}")
    return dump + (f"  Window #2 Window{{efab12 u0 {title}}}:\n"
                   f"    mOwnerUid=1000 package={package} appop=NONE\n"
                   f"    mAttrs={{ty={kind}}}\n"
                   "    mHasSurface=true isReadyForDisplay()=true\n")


class FakeDeviceTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.out = Path(directory.name)
        adb = self.out / "adb"
        adb.write_text(FAKE_ADB)
        adb.chmod(0o700)
        self.device = Device(self.out)
        path = patch.dict(os.environ, {"PATH": f"{self.out}:{os.environ['PATH']}"})
        path.start()
        self.addCleanup(path.stop)

    def fake(self, answers, mode=""):
        answers = {PACKAGES: [PHONE_PACKAGES, 0, ""], **answers}
        return patch.dict(os.environ, {"FAKE_ADB_ANSWERS": json.dumps(answers), "FAKE_ADB_MODE": mode})

    def test_incomplete_activity_observations_cannot_prove_absence(self):
        for mode in ("stall", "offline", "exit255", "lookalike", "empty"):
            with self.subTest(mode=mode), self.fake({}, mode):
                trace = self.out / "waits.jsonl"
                wait = waits.Waits(trace, scale=0.15)
                ok, _ = wait.until(2, "activity is gone", negate(self.device.top_activity))
                self.assertFalse(ok)
                receipt = json.loads(trace.read_text().splitlines()[-1])
                self.assertGreater(receipt["unknown"], 0)
                self.assertEqual(receipt["unknown"], receipt["polls"])
        for payload, expected in ((EMPTY_ACTIVITIES, ""), (EMPTY_ACTIVITIES + "Error dumping service", None)):
            with self.fake({ACTIVITY: [payload, 0, ""]}):
                self.assertEqual(self.device.top_activity(), expected)

    def test_a_navigation_bar_left_at_another_display_size_is_not_ready(self):
        dumps = {path.stem: CLEAR_WINDOWS + path.read_text() for path in NAVIGATION_BARS.glob("*.txt")}
        self.assertEqual(set(dumps), {"stale", "three-button", "gesture", "tablet"})
        for name, dump in {**dumps, "no System UI": ATD_WINDOWS}.items():
            with self.subTest(name), self.fake({WINDOWS: [dump, 0, ""]}):
                ready, note = self.device.navigation_bar_ready()
                self.assertIs(ready, name != "stale", note)
        with self.fake({WINDOWS: [dumps["three-button"], 0, "cut"]}):
            self.assertIsNone(self.device.navigation_bar_ready()[0])

    def test_startup_requires_a_booted_device_and_a_drawn_status_bar(self):
        for boot, dump, expected in (
            ("0", CLEAR_WINDOWS, False),
            ("1", CLEAR_WINDOWS.replace("ty=STATUS_BAR", "ty=OTHER"), False),
            ("1", CLEAR_WINDOWS.replace("mCurrentFocus=Window{abc123 u0 app.avoska/.MainActivity}",
                                        "mCurrentFocus=null"), False),
            ("1", CLEAR_WINDOWS, True),
        ):
            with self.subTest(boot=boot, expected=expected), self.fake({
                "getprop sys.boot_completed": [boot, 0, ""], WINDOWS: [dump, 0, ""],
            }):
                self.assertIs(self.device.system_ui_ready()[0], expected)
        with self.fake({WINDOWS: [CLEAR_WINDOWS, 0, "cut"]}):
            self.assertIsNone(self.device.clear_focus())

    def test_settling_waits_for_boot_and_a_load_below_one_and_a_half_per_cpu(self):
        for boot, load, expected in (
            ("0", "0.50 0.40 0.30 1/200 999\n4", False),
            ("1", "6.10 9.00 4.00 3/400 999\n4", False),
            ("1", "5.90 9.00 4.00 3/400 999\n4", True),
            ("1", "garbled", None),
        ):
            with self.subTest(boot=boot, load=load), self.fake({
                "getprop sys.boot_completed": [boot, 0, ""], "cat /proc/loadavg && nproc": [load, 0, ""],
                WINDOWS: [CLEAR_WINDOWS, 0, ""],
            }):
                self.assertIs(self.device.settled()[0], expected)

    def test_settling_closes_a_dialog_of_an_app_that_stopped_responding_during_the_boot(self):
        anr = add_window("Application Not Responding: com.android.systemui", "android", "SYSTEM_ERROR", dump=CLEAR_WINDOWS)
        settled = {"getprop sys.boot_completed": ["1", 0, ""], "cat /proc/loadavg && nproc": ["1.00 1.00 1.00 1/200 999\n4", 0, ""]}
        # The dialog is closed, and the next poll checks that it is gone; a close that fails is unknown.
        for answers, expected in (({CLOSE_DIALOGS: ["Broadcast completed: result=0", 0, ""]}, False), ({}, None)):
            with self.subTest(closed=bool(answers)), self.fake({**settled, WINDOWS: [anr, 0, ""], **answers}):
                self.assertIs(self.device.settled()[0], expected)
        # The app's own dialog is never closed, also when a System UI dialog is listed above it.
        ours = add_window("Application Not Responding: app.avoska", "android", "SYSTEM_ERROR", dump=CLEAR_WINDOWS)
        both = add_window("Application Not Responding: app.avoska", "android", "SYSTEM_ERROR", dump=anr)
        for windows in (ours, both):
            with self.subTest(windows=windows.count("Not Responding")), self.fake(
                    {**settled, WINDOWS: [windows, 0, ""], CLOSE_DIALOGS: ["Broadcast completed: result=0", 0, ""]}):
                with self.assertRaisesRegex(Failure, "app.avoska"):
                    self.device.settled()

    def test_startup_waits_through_pending_draw(self):
        boot = {"getprop sys.boot_completed": ["1", 0, ""]}
        pending = CLEAR_WINDOWS.replace("mDrawState=HAS_DRAWN", "mDrawState=DRAW_PENDING")
        with self.fake({**boot, WINDOWS: [pending, 0, ""]}):
            self.assertIs(self.device.system_ui_ready()[0], False)
        with self.fake({**boot, WINDOWS: [CLEAR_WINDOWS, 0, ""]}):
            self.assertIs(self.device.system_ui_ready()[0], True)

    def test_readiness_waits_for_focus_and_fails_on_a_dialog_with_and_without_system_ui(self):
        launcher = "com.android.launcher3/.uioverrides.QuickstepLauncher"
        grant = "com.android.permissioncontroller/.permission.ui.GrantPermissionsActivity"
        wifi = "com.android.wifi.dialog/.WifiDialogActivity"
        anr = "Application Not Responding: com.android.systemui"
        for packages, clear in ((PHONE_PACKAGES, CLEAR_WINDOWS), (ATD_PACKAGES, ATD_WINDOWS)):
            def shown(title, kind):
                return add_window(title, title.partition("/")[0], kind, focused=True, dump=clear)

            for name, dump, expected in (
                ("app", clear, True),
                ("launcher", shown(launcher, "BASE_APPLICATION"), True),
                ("null focus", set_focus(clear, "mCurrentFocus=null"), False),
                ("missing focus", set_focus(clear, ""), False),
                ("permission prompt", shown(grant, "BASE_APPLICATION"), grant),
                ("Wi-Fi dialog", shown(wifi, "BASE_APPLICATION"), wifi),
                ("ANR", shown(anr, "SYSTEM_ERROR"), anr),
            ):
                with self.subTest(name=name, system_ui=packages == PHONE_PACKAGES), self.fake({
                    "getprop sys.boot_completed": ["1", 0, ""], PACKAGES: [packages, 0, ""], WINDOWS: [dump, 0, ""],
                }):
                    if isinstance(expected, bool):
                        self.assertIs(self.device.system_ui_ready()[0], expected)
                    else:
                        with self.assertRaisesRegex(Failure, re.escape(f"system dialog is showing: {expected}")):
                            self.device.system_ui_ready()

    def test_a_phone_without_its_status_bar_or_package_list_is_not_ready(self):
        boot = {"getprop sys.boot_completed": ["1", 0, ""]}
        # System UI has not started: the image is not taken for one without it.
        with self.fake({**boot, WINDOWS: [ATD_WINDOWS, 0, ""]}):
            self.assertIs(self.device.system_ui_ready()[0], False)
        for packages in (["", 0, ""], [ATD_PACKAGES, 0, "cut"]):
            with self.subTest(packages=packages), self.fake({
                **boot, PACKAGES: packages, WINDOWS: [ATD_WINDOWS, 0, ""],
            }):
                self.assertIsNone(self.device.system_ui_ready()[0])

    def test_wifi_dialog_blocks_even_when_the_app_still_has_focus(self):
        wifi = """  Window #2 Window{efab12 u0 com.android.wifi.dialog/.WifiDialogActivity}:
    mHasSurface=true isReadyForDisplay()=true
"""
        with self.fake({WINDOWS: [CLEAR_WINDOWS + wifi, 0, ""]}):
            with self.assertRaisesRegex(Failure, "WifiDialogActivity"):
                UI(self.device, None, self.fail).has("Sync")

    def test_screenshot_script_rejects_a_dialog_appearing_during_capture(self):
        (self.out / "sleep").symlink_to("/bin/true")
        png = sample_png()
        anr = "Application Not Responding: com.android.systemui"
        aosp = "com.android.permissioncontroller"
        google = "com.google.android.permissioncontroller"
        grant = "com.android.permissioncontroller.permission.ui.GrantPermissionsActivity"
        cases = [
            (anr, add_window(anr, "android", "SYSTEM_ERROR", focused=True)),
            (f"{aosp}/{grant}", add_window(f"{aosp}/{grant}", aosp, "BASE_APPLICATION", focused=True)),
            (f"{google}/{grant}", add_window(f"{google}/{grant}", google, "BASE_APPLICATION")),
            ("VolumeDialogImpl", add_window("VolumeDialogImpl", "com.android.systemui", "VOLUME_OVERLAY")),
            ("", ""),
        ]
        for index, (title, windows) in enumerate(cases):
            with self.subTest(title=title), self.fake({
                "getprop sys.boot_completed": ["1", 0, ""], WINDOWS: [CLEAR_WINDOWS, 0, ""],
                "cat /proc/loadavg && nproc": ["0.50 0.40 0.30 1/200 999\n4", 0, ""],
            }, mode="screenshot"), patch.dict(os.environ, {
                "FAKE_PNG": base64.b64encode(png).decode(),
                "FAKE_WINDOWS_AFTER_CAPTURE": windows,
                "FAKE_DIALOG_MARKER": str(self.out / f"dialog-{index}"),
            }):
                result = subprocess.run(
                    ["bash", "dev/screenshots.sh", "--capture", "app.apk", str(self.out), "settings"],
                    capture_output=True, text=True, timeout=15,
                )
                self.assertEqual(result.returncode, int(bool(title)), result.stderr)
                if title:
                    self.assertIn(f"system dialog is showing: {title}", result.stderr)
                    self.assertFalse(list(self.out.glob("*.png")))
                else:
                    for theme in ("light", "dark"):
                        self.assertEqual((self.out / f"settings-{theme}.png").read_bytes(), png)

    def test_notification_shade_and_vlc_resolver_can_take_focus(self):
        for title, package, kind in (
            ("NotificationShade", "com.android.systemui", "NOTIFICATION_SHADE"),
            ("com.android.intentresolver/.ChooserActivity", "com.android.intentresolver", "BASE_APPLICATION"),
        ):
            with self.subTest(title=title), self.fake({
                WINDOWS: [add_window(title, package, kind, focused=True), 0, ""],
            }):
                self.assertIn(title, UI(self.device, None, self.fail).focus())

    def test_early_failure_collects_logs_without_capturing(self):
        scenario = self.scenario()
        scenario.waits.scale = 0.0005
        undrawn = CLEAR_WINDOWS.replace("mHasSurface=true", "mHasSurface=false", 1)
        with self.fake({
            "getprop sys.boot_completed": ["0", 0, ""], WINDOWS: [undrawn, 0, ""],
        }, mode="screenshot"), patch.dict(os.environ, {
            "FAKE_PNG": base64.b64encode(sample_png()).decode(), "FAKE_WINDOWS_AFTER_CAPTURE": "",
        }):
            with self.assertRaises(waits.Timeout):
                scenario.device_setup()
            self.assertFalse(scenario.collect_diagnostics(False))
        self.assertEqual((self.out / "logcat.txt").read_text(), "fake device log\n")
        self.assertFalse((self.out / "failure.png").exists())

    def test_device_setup_settles_before_system_ui_ready(self):
        scenario = self.scenario()
        calls = []

        def settled():
            calls.append("settled")
            return True, ""

        def system_ui_ready():
            calls.append("system UI ready")
            raise Failure("stop")

        with patch.object(scenario.device, "settled", settled), \
                patch.object(scenario.device, "system_ui_ready", system_ui_ready), \
                self.assertRaises(Failure):
            scenario.device_setup()
        self.assertEqual(["settled", "system UI ready"], calls)

    def test_static_peer_address_retries_a_lost_patch_until_the_phone_holds_it(self):
        scenario = self.scenario()
        scenario.peer_id = "PEER"
        with patch.dict(os.environ, {"PEER_BEP": "10.0.2.2:22000"}), patch.object(waits.time, "sleep"), \
                patch.object(scenario.device, "phone", side_effect=[(None, None), (True, b"{}")]) as phone, \
                patch.object(scenario.device, "phone_holds", return_value=True) as holds:
            scenario.set_static_peer_address()
        self.assertEqual(2, phone.call_count)
        phone.assert_called_with("PATCH", "/rest/config/devices/PEER", {"addresses": ["tcp://10.0.2.2:22000"]})
        holds.assert_called_once()

    def test_find_requires_a_successful_completed_read(self):
        path = "files/library/.avoska-parts-media/a.part\n"
        for payload, code, behavior, expected in (
            ("", 0, "", False), (path, 0, "", True), (path, 0, "cut", None),
            ("", 0, "cut", None), ("", 0, "stderr", None), ("", 1, "", None),
        ):
            item = [payload, code, behavior]
            with self.subTest(behavior=behavior, code=code), self.fake({PARTS: item, LIBRARY: item}):
                self.assertIs(self.device.has_part(), expected)
                self.assertEqual(self.device.library_files(), None if expected is None else payload.rstrip("\n"))
        with self.fake({PARTS: ["", 0, ""], ALL_PARTS: [path, 0, ""]}):
            self.assertFalse(self.device.has_part())
            self.assertTrue(self.device.has_part(with_bytes=False))

    def test_digest_shell_escapes_an_apostrophe_and_find_pattern(self):
        name = "Owner's notes [copy].pdf"
        path = f"files/library/{name}"
        (self.out / name).write_bytes(b"hello")
        digest = hashlib.sha256(b"hello").hexdigest()
        with self.fake({
            LIBRARY + r""" -name 'Owner'"'"'s notes \[copy].pdf'""": [path + "\n", 0, ""],
            r"""run-as app.avoska sha256sum 'files/library/Owner'"'"'s notes [copy].pdf'""": [
                f"{digest}  {path}\n", 0, "",
            ],
        }):
            self.assertTrue(self.device.matches_peer_file(self.out, name))

    def test_phone_response_needs_a_completed_command_and_http_body(self):
        config = ("<configuration><gui><address>127.0.0.1:0</address>"
                  "<apikey>fake-key</apikey></gui></configuration>")
        response = "HTTP/1.0 200 OK\r\nContent-Length: 2\r\n\r\n{}"
        refused = "nc: connect: Connection refused\n"
        for payload, code, behavior, expected in (
            (response, 0, "", True), (response[:-1], 0, "", None),
            (response, 0, "transport", None), (response, 0, "stderr", None), (response, 0, "cut", None),
            ("HTTP/1.0 404 Not Found\r\nContent-Length: 0\r\n\r\n", 0, "", False),
            (refused, 1, "", REFUSED), (refused, 1, "cut", None), ("nc: Timeout\n", 1, "", None),
        ):
            probe = json.dumps({"boot": "boot", "engine": {"apiAddress": "127.0.0.1:8384", "running": True, "starts": 1}})
            with self.fake({"run-as app.avoska cat files/syncthing/config.xml": [config, 0, ""],
                            PROBE_STATE: [probe, 0, ""],
                            "timeout 15 nc -w 10 127.0.0.1 8384 2>&1": [payload, code, behavior]}):
                self.assertIs(self.device.phone("GET", "/rest/noauth/health")[0], expected)

    def test_phone_closed_probes_retained_address_without_credentials(self):
        probe = json.dumps({"boot": "boot", "engine": {"apiAddress": "127.0.0.1:8384", "running": False, "starts": 1}})
        refused = "nc: connect: Connection refused\n"
        for behavior, expected in (("", True), ("cut", None)):
            with self.fake({PROBE_STATE: [probe, 0, ""],
                            "timeout 15 nc -w 10 127.0.0.1 8384 2>&1": [refused, 1, behavior]}, mode="no_key"):
                self.assertIs(self.device.phone_closed(), expected)

    def test_phone_discards_key_if_session_restarts_during_config_read(self):
        config_read = "run-as app.avoska cat files/syncthing/config.xml"
        config = "<configuration><gui><apikey>fake-key</apikey></gui></configuration>"
        probe = {"boot": "boot", "engine": {"apiAddress": "127.0.0.1:8384", "running": True, "starts": 1}}
        answers = {PROBE_STATE: [json.dumps(probe), 0, ""], config_read: [config, 0, ""],
                   "timeout 15 nc -w 10 127.0.0.1 8384 2>&1": ["HTTP/1.0 200 OK\r\nContent-Length: 2\r\n\r\n{}", 0, ""]}
        read = self.device.read

        def restart(command, **options):
            if command == config_read:
                # The listener may reuse the same port across a full session restart.
                probe["engine"]["starts"] = 2
                answers[PROBE_STATE] = [json.dumps(probe), 0, ""]
                os.environ["FAKE_ADB_ANSWERS"] = json.dumps(answers)
            return read(command, **options)

        with self.fake(answers), patch.object(self.device, "read", side_effect=restart):
            self.assertEqual((None, None), self.device.phone("GET", "/rest/noauth/health"))

    def test_ui_rejects_a_truncated_fresh_dump(self):
        ui = UI(self.device, None, self.fail)
        dump = """<hierarchy>
          <node text="Notes.pdf" bounds="[10,10][50,30]" />
          <node checkable="true" checked="false" bounds="[80,10][110,30]" />
        </hierarchy>"""
        commands = {WINDOWS: [CLEAR_WINDOWS, 0, ""], "uiautomator dump /sdcard/ui.xml": ["UI hierarchy dumped to: /sdcard/ui.xml\n", 0, ""]}
        with self.fake({**commands, "cat /sdcard/ui.xml": [dump, 0, ""]}):
            self.assertTrue(ui.has("Notes.pdf"))
            self.assertFalse(ui.checked("Notes.pdf"))
            self.assertIsNone(ui.checked("Missing row"))
            self.assertFalse(ui.all_checked("Notes.pdf"))
            self.assertIsNone(ui.all_checked("Notes.pdf", "Missing row"))
        with self.fake({**commands, "cat /sdcard/ui.xml": [dump, 0, "cut"]}):
            self.assertIsNone(ui.has("Notes.pdf"))
        with self.fake({**commands, "cat /sdcard/ui.xml": [dump[:-6], 0, ""]}):
            self.assertIsNone(ui.has("Notes.pdf"))

    def test_a_memory_map_unread_for_a_lost_connection_is_read_again(self):
        scenario = self.scenario()
        scenario.device.snapshot = {"pid": 41}
        line = "7000-8000 r--p 00001000 fe:35 41 /data/app/app.avoska/base.apk"
        with patch.dict(os.environ, {"GOJNI_RANGE": "4096:8192"}), \
                patch.object(scenario.device, "app_read", side_effect=[None, line]) as app_read, \
                patch.object(scenario.device, "completed", return_value=(0, b"41")):
            scenario.verify_engine_mapping()
        self.assertEqual(2, app_read.call_count)
        self.assertEqual(line, (self.out / "maps.txt").read_text())

    def test_unreadable_memory_mappings_say_why(self):
        scenario = self.scenario()
        scenario.waits.scale = 0.01
        scenario.device.snapshot = {"pid": 41}
        maps, pidof = "run-as app.avoska cat /proc/41/maps", "pidof app.avoska"
        for answer, running, expected in (
            (["", 1, "stderr"], ["41\n", 0, ""],
             r"pid 41: command wrote to stderr \(truncated read\); incomplete device read, remote status 1; app processes now: 41$"),
            (["", 1, ""], ["57\n", 0, ""], r"pid 41: remote status 1; app processes now: 57$"),
            (["7f", 0, "cut"], ["", 1, ""], r"pid 41: incomplete device read; app processes now: none$"),
            (["", 0, "transport"], ["41", 0, "cut"],
             r"exit code 255; incomplete device read, remote status 0; app processes now: unknown: incomplete device read$"),
        ):
            with self.subTest(answer=answer), self.fake({maps: answer, pidof: running}):
                with self.assertRaisesRegex(Failure, expected):
                    scenario.verify_engine_mapping()
        timeout = subprocess.TimeoutExpired("adb", 20, stderr=b"")
        with patch.object(waits.subprocess, "run", side_effect=timeout), self.assertRaisesRegex(
                Failure, r"timed out after 20 s; incomplete device read; app processes now: unknown: timed out"):
            scenario.verify_engine_mapping()

    def test_an_unread_screen_is_unknown_and_says_why(self):
        scenario = self.scenario()
        tree = '<hierarchy><node text="Notes.pdf" bounds="[10,10][50,30]" /></hierarchy>'
        for answer, expected, reason in (
            ([tree, 0, ""], True, ""), (["busy", 0, ""], None, "busy"), (["incomplete", 0, ""], None, "incomplete"),
            (["no active window", 0, ""], None, "no active window"), (["", 0, ""], None, "empty answer"),
            ([tree, 0, "cut"], None, "incomplete device read"), ([tree[:-6], 0, ""], None, "unreadable elements: ParseError"),
            (["<hierarchy />", 0, ""], None, "unreadable elements: ValueError: no elements"),
            (["nc: connect: Connection refused", 1, ""], None, "remote status 1"),
        ):
            with self.subTest(answer=answer), self.fake({WINDOWS: [CLEAR_WINDOWS, 0, ""], READ: answer}):
                self.assertIs(negate(scenario.ui.has)("Missing"), expected)
                seen, why = waits.explain(lambda: scenario.ui.has("Notes.pdf"))
                self.assertIs(seen, expected)
                self.assertTrue(why.startswith(reason) and bool(why) == bool(reason), why)

    def test_the_device_restarts_the_reader_until_it_is_uninstalled(self):
        starts, package = self.out / "starts", self.out / "package"
        for name, body in (("pm", f"cat {package}"), ("am", f'echo "$*" >> {starts}'), ("log", ":"), ("sleep", ":")):
            tool = self.out / name
            tool.write_text(f"#!/bin/sh\n{body}\n")
            tool.chmod(0o700)
        self.assertEqual(subprocess.run(["sh", "-c", START], capture_output=True, timeout=10).returncode, 1)
        package.write_text("package:/data/app/one/base.apk")
        started = subprocess.run(["sh", "-c", START + " echo $!"], capture_output=True, text=True, timeout=10)
        pid = int(started.stdout)
        wait = waits.Waits(self.out / "waits.jsonl")
        try:
            wait.wait(10, "a second start", lambda: starts.exists() and len(starts.read_text().splitlines()) > 1)
            # Another installation has a loop of its own.
            package.write_text("package:/data/app/two/base.apk")
            wait.wait(10, "the loop ends", lambda: not Path(f"/proc/{pid}").exists())
        finally:
            package.unlink()
        self.assertIn("instrument -w app.avoska.e2e.screens/.ScreenReader", starts.read_text())

    def test_the_reader_is_stopped_after_the_diagnostics_whatever_the_result(self):
        for failure, expected in ((None, 0), (Failure("a step"), 1)):
            scenario = Mock()
            scenario.run.side_effect = failure
            scenario.collect_diagnostics.side_effect = lambda success: success
            with self.subTest(failure=failure), patch("dev.e2e.run.Scenario", return_value=scenario), \
                    patch.dict(os.environ, {"OUT": str(self.out)}):
                self.assertEqual(main(), expected)
            calls = [name for name, _, _ in scenario.mock_calls if name != "log"]
            self.assertEqual(calls, ["run", "collect_diagnostics", "screen.stop"])

    def test_a_crash_of_the_reader_is_logged_and_does_not_fail_the_run(self):
        scenario = self.scenario()
        scenario.marker, scenario.log = "crash-interval-1", Mock()
        entry = "1765000001.2  7  9 {}\n"
        dump = entry.format("I AvoskaCrashCheck: crash-interval-1") + entry.format(
            "E AndroidRuntime: Process: app.avoska.e2e.screens, PID: 7")
        scenario.device.require = Mock(return_value=dump)
        scenario.verify_crash_buffer()
        self.assertIn("the screen reader crashed", scenario.log.call_args[0][0])
        scenario.device.require.return_value = dump + entry.format("F DEBUG   : pid: 7  >>> app.avoska <<<")
        with self.assertRaisesRegex(Failure, "crash buffer check failed"):
            scenario.verify_crash_buffer()

    def test_probe_advances_only_on_complete_snapshots(self):
        uri = "content read --uri 'content://app.avoska.e2e/await?"
        first = uri + "after=-1&boot=&timeout=1000'"
        next_read = uri + "after=4&boot=boot-1&timeout=1000'"
        snapshot = {"seq": 4, "boot": "boot-1"}
        with self.fake({first: [json.dumps(snapshot), 0, ""]}):
            self.assertTrue(self.device.probe_holds(lambda d: d["seq"] == 4))
        with self.fake({next_read: ['{"seq":5,"boot":"boot-1"}', 0, "cut"]}):
            self.assertIsNone(self.device.probe_holds(lambda d: True))
            self.assertEqual(self.device.snapshot, snapshot)

    def test_wait_cannot_reach_a_log_read(self):
        with patch.dict(os.environ, {"PEER_DIR": str(self.out), "PEER_ID": "peer"}):
            scenario = Scenario(self.out)
        with self.assertRaisesRegex(Failure, "reached a diagnostic log"):
            scenario.wait(3, "log access", lambda: scenario.verify_crash_buffer())

    def test_network_pause_matches_the_reason_in_the_sync_bar(self):
        with patch.dict(os.environ, {"PEER_DIR": str(self.out), "PEER_ID": "peer"}):
            scenario = Scenario(self.out)
        for reason, expected in (("Changes sync on Wi-Fi", True),
                                 ("No network connection", True), ("Device paused", False)):
            xml = f"""<hierarchy>
              <node text="Sync paused" bounds="[10,10][50,30]" />
              <node text="{reason}" bounds="[10,40][100,70]" />
            </hierarchy>"""
            with self.subTest(reason=reason), self.fake({
                WINDOWS: [CLEAR_WINDOWS, 0, ""], READ: [xml, 0, ""],
            }):
                self.assertIs(scenario.paused_for_network(), expected)

    def scenario(self):
        with patch.dict(os.environ, {"PEER_DIR": str(self.out), "PEER_ID": "peer"}):
            return Scenario(self.out)

    def test_expanding_a_notification_targets_its_own_row(self):
        device = Mock()
        device.out = self.out
        device.read.side_effect = [
            "UI hierarchy dumped to: /sdcard/ui.xml",
            """<hierarchy>
              <node resource-id="com.android.systemui:id/notification_children_container" bounds="[0,0][100,50]">
                <node content-desc="Expand" bounds="[80,0][100,10]" />
                <node text="Waiting for an allowed network" bounds="[0,20][80,30]" />
              </node>
            </hierarchy>""",
            "UI hierarchy dumped to: /sdcard/ui.xml",
            """<hierarchy>
              <node resource-id="android:id/status_bar_latest_event_content" bounds="[0,0][100,50]">
                <node content-desc="Expand" bounds="[80,10][100,30]" />
              </node>
              <node resource-id="android:id/status_bar_latest_event_content" bounds="[0,50][100,100]">
                <node text="Waiting for an allowed network" bounds="[0,50][80,80]" />
                <node content-desc="Expand" bounds="[80,60][100,80]" />
              </node>
            </hierarchy>""",
        ]
        ui = UI(device, lambda _, __, poll, *args: self.assertTrue(poll(*args)), self.fail)
        ui.expand_notification("Waiting for an allowed network")
        self.assertEqual([call("input", "tap", "90", "5"), call("input", "tap", "90", "70")],
                         device.shell.call_args_list)

    def test_ui_distinguishes_an_app_filename_from_an_anr_window(self):
        name = "Report isn't responding"
        ui = UI(self.device, None, self.fail)
        commands = {
            "uiautomator dump /sdcard/ui.xml": ["UI hierarchy dumped to: /sdcard/ui.xml", 0, ""],
            "cat /sdcard/ui.xml": [
                f'<hierarchy><node text="{name}" package="app.avoska" bounds="[0,0][100,30]" /></hierarchy>',
                0, "",
            ],
        }
        with self.fake({**commands, WINDOWS: [CLEAR_WINDOWS, 0, ""]}):
            self.assertTrue(ui.has(name))
        title = "Application Not Responding: com.android.systemui"
        with self.fake({WINDOWS: [add_window(title, "android", "SYSTEM_ERROR", focused=True), 0, ""]}):
            with self.assertRaisesRegex(Failure, "Application Not Responding: com.android.systemui"):
                ui.has(name)

    def test_enabled_checks_the_button_instead_of_its_text_label(self):
        for enabled, expected in (("false", False), ("true", True)):
            device = Mock()
            device.out = self.out
            device.read.side_effect = [
                "UI hierarchy dumped to: /sdcard/ui.xml",
                f"""<hierarchy><node clickable="true" enabled="{enabled}" bounds="[0,0][100,60]">
                <node text="Sync" clickable="false" enabled="true" bounds="[10,10][50,30]" />
                </node></hierarchy>""",
            ]
            self.assertIs(UI(device, None, self.fail).enabled("Sync"), expected)

    def test_capture_requires_complete_png_chunks(self):
        png = sample_png()
        for raw in (png[:8], png[:-1], png[:-12], png[:-1] + bytes([png[-1] ^ 1]), png + b"extra", png):
            target = self.out / f"capture-{len(raw)}-{zlib.crc32(raw)}.png"
            with patch.object(self.device, "clear_focus", return_value="focus"), \
                 patch.object(self.device, "adb", return_value=(0, raw)):
                self.assertIs(self.device.capture(target), True if raw == png else None)
                self.assertEqual(target.exists(), raw == png)

    def test_a_screenshot_waits_for_a_window_with_focus(self):
        scenario = self.scenario()
        with patch.object(scenario.device, "clear_focus", side_effect=["focus", None, "focus", "focus"]), \
             patch.object(scenario.device, "adb", return_value=(0, sample_png())) as adb:
            scenario.transfer_screenshot("deselect-done")
        self.assertEqual(adb.call_count, 2)
        self.assertTrue((self.out.parent / "screenshots" / "deselect-done.png").exists())

    def test_pairing_types_and_logs_the_verified_device_id(self):
        scenario = self.scenario()
        typed = []

        def read(command):
            self.assertEqual(command, READ)
            field_text = "".join(typed)
            return ('<hierarchy><node class="android.widget.EditText" focused="true" '
                    f'text="{field_text}" bounds="[0,0][100,30]" /></hierarchy>')

        def shell(*args):
            if args[:2] == ("input", "text"):
                typed.append(args[2])

        with patch.object(scenario.device, "clear_focus", return_value="focus"), \
             patch.object(scenario.device, "read", side_effect=read), \
             patch.object(scenario.device, "shell", side_effect=shell):
            scenario.ui.type_device_id("ABCDEFG-HIJKLMN", scenario.waits.until)

        self.assertEqual(typed, ["ABCDEFGH", "IJKLMN"])
        self.assertIn("typed the peer's device ID into the field (attempt 1)",
                      (self.out / "result.txt").read_text())

    def test_pairing_process_absence_requires_completed_pidof(self):
        scenario = self.scenario()
        for answer, mode, expected in (
            (["", 1, ""], "", True),
            (["123 456\n", 0, ""], "", False),
            (["", 0, ""], "", None),
            (["", 1, ""], "offline", None),
        ):
            with self.subTest(answer=answer, mode=mode), self.fake({"pidof app.avoska": answer}, mode):
                self.assertIs(scenario.process_stopped(), expected)

    def test_series_staging_ignores_the_part_for_a_different_fixture(self):
        scenario = self.scenario()
        names = [hashlib.sha256(f"{FOLDER}\0{name}".encode()).hexdigest() + ".part" for name in SERIES_FILES]
        answers = {f"{LIBRARY} -name {name} -size +0c": ["", 0, ""] for name in names}
        answers[PARTS] = ["files/library/stage/old-timeout.part\n", 0, ""]
        with self.fake(answers):
            self.assertTrue(scenario.device.has_part())
            self.assertFalse(scenario.series_has_part())
        answers[f"{LIBRARY} -name {names[1]} -size +0c"] = [f"files/library/stage/{names[1]}\n", 0, ""]
        with self.fake(answers):
            self.assertTrue(scenario.series_has_part())

    def test_deselect_finishes_and_discards_the_part_while_peer_is_paused(self):
        scenario = self.scenario()
        scenario.ui, scenario.device = Mock(), Mock()
        scenario.hold_transfer, scenario.pause_peer = Mock(), Mock()
        scenario.wait = lambda seconds, description, predicate, *args: self.assertIs(predicate(*args), True, description)
        scenario.cursor = lambda: {"job": {"ends": 1}, "downloads": {"published": 2}}
        scenario.device.snapshot = {"job": {"ends": 2, "result": "Finished(files=0)"}, "downloads": {"published": 2},
                                   "transfer": {"phase": "IDLE"}}
        scenario.device.probe_holds.side_effect = lambda predicate: predicate(scenario.device.snapshot)
        scenario.device.library_has.return_value = False
        scenario.ui.enabled.return_value = scenario.ui.has.return_value = True
        scenario.ui.checked.return_value = False
        scenario.series_has_part = Mock(return_value=False)
        scenario.uidt_running = Mock(return_value=True)
        scenario.peer_connected = Mock(return_value=False)
        scenario.peer_paused = Mock(return_value=True)
        def sync(_):
            self.assertTrue(scenario.ui.checked("Series"))
            scenario.series_has_part.return_value = True

        def toggle(_):
            if scenario.ui.checked("Series"):
                scenario.ui.checked.return_value = False
                scenario.series_has_part.return_value = False
                scenario.uidt_running.return_value = False
            else:
                scenario.ui.checked.return_value = True

        scenario.ui.tap.side_effect = sync

        def reconnect():
            self.assertFalse(scenario.series_has_part())
            self.assertFalse(scenario.uidt_running())
            scenario.peer_paused.return_value = False
            scenario.peer_connected.return_value = True

        scenario.ui.tap_switch.side_effect = toggle
        scenario.open_peer_gate = reconnect
        scenario.deselect_in_flight()

    def test_mobile_data_case_runs_through_on_a_non_local_peer_and_restores_it(self):
        scenario = self.scenario()
        scenario.ui, scenario.device = Mock(), Mock()
        scenario.peer_id = "peer"
        waited = []

        def wait(_, description, observer, *args):
            waited.append(description)
            observer(*args)

        before = {"boot": "b", "job": {"starts": 1, "ends": 1}}
        after = {"boot": "b", "transfer": {"phase": "IDLE"},
                 "job": {"starts": 2, "ends": 2, "result": f"Finished(files={len(SERIES_FILES)})"}}

        def probe(_, description, predicate):
            waited.append(description)
            self.assertTrue(predicate(after), description)

        scenario.wait, scenario.wait_probe, scenario.cursor = wait, probe, lambda: before
        scenario.expect = lambda description, predicate: self.assertTrue(predicate(after), description)
        for name in ("set_levels", "automatic_sync", "set_peer_gate", "patch_phone_config", "set_static_peer_address",
                     "peer_address_local", "transfer_screenshot", "check", "deselect_with_dialog", "removal_settled",
                     "matches_peer_file", "peer_connected", "wifi_on", "metered_default"):
            setattr(scenario, name, Mock())
        env = {"E2E_SIZES": "4095 4096", "PEER_WAN_BEP": "192.0.2.7:4000", "PEER_ON_LINK": "1", "WAN_GATE_PORT": "9"}
        with patch.dict(os.environ, env):
            scenario.mobile_data_case()
        for description in ("the phone's link to the peer is not local", "Sizes/4096.bin arrives over mobile data",
                            "Download now asks before using mobile data", f"{SERIES_FILES[-1]} arrives over mobile data"):
            self.assertIn(description, waited)
        self.assertEqual(scenario.set_peer_gate.call_args_list,
                         [call("open", port="9"), call("refuse"), call("refuse", port="9"), call("open")])
        scenario.patch_phone_config.assert_called_with("/rest/config/devices/peer", "addresses", ["tcp://192.0.2.7:4000"])
        scenario.set_static_peer_address.assert_called_once_with()
        scenario.set_levels.assert_called_with("WIFI", "WIFI")

        # A routed peer loses the links made over mobile data once the phone is back on Wi-Fi alone.
        steps = Mock()
        scenario.device.shell, scenario.set_peer_gate, scenario.metered_default = steps.shell, steps.gate, steps.metered
        steps.metered.return_value = False
        with patch.dict(os.environ, env | {"PEER_ON_LINK": "0"}):
            scenario.mobile_data_case()
        self.assertEqual(steps.mock_calls[-4:], [
            call.shell("svc", "wifi", "enable"), call.shell("svc", "data", "disable"),
            call.metered(), call.gate("disconnect"),
        ])

    def test_a_routed_peer_loses_its_old_links_once_its_address_is_not_local(self):
        scenario = self.scenario()
        scenario.peer_id = "peer"
        steps = Mock()
        scenario.wait = lambda _, description, observer, *args: observer(*args)
        scenario.patch_phone_config, scenario.set_peer_gate = steps.patch, steps.gate
        with patch.dict(os.environ, {"PEER_WAN_BEP": "192.0.2.7:4000", "PEER_ON_LINK": "0"}):
            scenario.peer_not_local()
        self.assertEqual(steps.mock_calls, [
            call.patch("/rest/config/options", "alwaysLocalNets", []),
            call.gate("disconnect"),
            call.patch("/rest/config/devices/peer", "addresses", ["tcp://192.0.2.7:4000"]),
        ])

    def test_a_link_counts_as_not_local_only_when_no_link_is(self):
        local = {"isLocal": True, "type": "tcp-client"}
        routed = {"isLocal": False, "type": "tcp-client"}
        self.assertTrue(not_local({"connected": True, "primary": routed, "secondary": []}))
        self.assertFalse(not_local({"connected": True, "primary": routed, "secondary": [local]}))
        self.assertFalse(not_local({"connected": False, "primary": routed}))

    def test_timeout_keeps_the_peer_connected_and_checks_the_callback_result(self):
        scenario = self.scenario()
        scenario.ui = Mock()
        scenario.wait = Mock()
        scenario.cursor = lambda: {"job": {"starts": 6, "stops": 2, "ends": 5}}
        scenario.hold_transfer, scenario.pause_peer, scenario.set_peer_gate = Mock(), Mock(), Mock()
        scenario.transfer_screenshot, scenario.wait_probe = Mock(), Mock()
        scenario.system_timeout()
        scenario.hold_transfer.assert_called_once_with(0)
        scenario.pause_peer.assert_not_called()
        predicate = scenario.wait_probe.call_args.args[2]
        job = {"stops": 3, "stopReason": 3, "ends": 6, "result": "Failed(reason=OTHER)"}
        self.assertTrue(predicate({"job": job}))
        self.assertFalse(predicate({"job": {**job, "stopReason": 7}}))
        self.assertFalse(predicate({"job": {**job, "result": "Failed(reason=CONNECTION_LOST)"}}))

    def test_peer_disconnection_requires_a_completed_state_before_reconnect(self):
        scenario = self.scenario()
        scenario.phone_id = "phone"
        scenario.peer = Mock(side_effect=[
            {"connections": {"phone": {"connected": True}}},
            None,
            {"connections": {"phone": {"connected": False}}},
            {"connections": {"phone": {"connected": True}}},
        ])
        scenario.wait = lambda seconds, description, predicate: [
            predicate(), predicate(), predicate(),
        ] == [False, None, True] or self.fail(description)
        scenario.wait_disconnected()
        self.assertTrue(scenario.peer_connected())

    def test_background_completion_uses_counters_from_the_reporting_process(self):
        before = {"boot": "first", "engine": {"stops": 0}, "job": {"ends": 1}, "downloads": {"published": 1}}
        finished = {
            "boot": "restarted",
            "engine": {"stops": 1, "running": False},
            "job": {"ends": 1, "result": "Finished(files=1)"},
            "downloads": {"published": 1, "last": "Big video.mkv"},
            "session": {"visible": False, "holds": 0},
        }
        self.assertTrue(background_transfer_finished(finished, before, file_verified=True))
        same_process = {**finished, "boot": "first"}
        self.assertFalse(background_transfer_finished(same_process, before, file_verified=True))
        self.assertTrue(background_transfer_finished({
            **same_process,
            "job": {**finished["job"], "ends": 2},
            "downloads": {**finished["downloads"], "published": 2},
        }, before, file_verified=True))
        for group, field, value in (
            ("job", "ends", 0), ("job", "result", "Finished(files=0)"),
            ("downloads", "published", 0), ("downloads", "last", "Notes.pdf"),
            ("engine", "stops", 0), ("engine", "running", True),
            ("session", "holds", 1), ("session", "visible", True),
        ):
            with self.subTest(group=group, field=field):
                snapshot = {**finished, group: {**finished[group], field: value}}
                self.assertFalse(background_transfer_finished(snapshot, before, file_verified=True))

    def test_wifi_resume_accepts_a_new_probe_but_still_requires_background_start_and_block_reuse(self):
        before = {"boot": "old", "job": {"starts": 6}, "downloads": {"published": 4}}
        after = {
            "boot": "new", "job": {"starts": 1}, "transfer": {"phase": "RUNNING"},
            "session": {"visible": False}, "downloads": {"published": 1, "last": "Big resume.mkv", "reused": 3},
        }
        self.assertTrue(background_sync_restarted(after, before))
        self.assertTrue(sync_published_with_reuse(after, before, "Big resume.mkv"))
        same = {**after, "boot": "old"}
        self.assertFalse(background_sync_restarted(same, before))
        self.assertFalse(sync_published_with_reuse(same, before, "Big resume.mkv"))
        self.assertTrue(background_sync_restarted({**same, "job": {"starts": 7}}, before))
        self.assertTrue(sync_published_with_reuse(
            {**same, "downloads": {**after["downloads"], "published": 5}}, before, "Big resume.mkv",
        ))
        self.assertFalse(background_sync_restarted({**after, "session": {"visible": True}}, before))
        self.assertFalse(sync_published_with_reuse(
            {**after, "downloads": {**after["downloads"], "reused": 0}}, before, "Big resume.mkv",
        ))

    def test_wifi_setup_associates_before_turning_off_mobile_data(self):
        scenario = self.scenario()
        scenario.device = Mock()
        scenario.device.read.side_effect = [
            "1", "Wifi is enabled\nWifi is not connected", "Wifi is enabled\nWifi is connected to AndroidWifi",
        ]
        scenario.wait = lambda seconds, description, predicate: self.assertTrue(predicate(), description)
        scenario.prepare_wifi()
        self.assertEqual(scenario.device.method_calls, [
            call.shell("svc", "wifi", "enable"), call.read("settings get global wifi_on"),
            call.read("cmd wifi status"), call.shell("cmd", "wifi", "connect-network", "AndroidWifi", "open"),
            call.read("cmd wifi status"), call.shell("svc", "data", "disable"),
        ])

    def test_wifi_setup_reports_missing_association_before_turning_off_mobile_data(self):
        scenario = self.scenario()
        scenario.device = Mock()
        scenario.device.read.side_effect = ["1", "Wifi is enabled", "Wifi is enabled"]
        scenario.wait = lambda seconds, description, predicate: self.assertTrue(predicate(), description)
        with self.assertRaisesRegex(AssertionError, "associates with Wi-Fi before pairing"):
            scenario.prepare_wifi()
        self.assertNotIn(call.shell("svc", "data", "disable"), scenario.device.method_calls)

    def test_background_completion_retains_verified_publication_when_the_replacement_has_no_work(self):
        before = {"boot": "first", "engine": {"stops": 0}, "job": {"ends": 1}, "downloads": {"published": 1}}
        finished = {
            "boot": "restarted",
            "engine": {"stops": 1, "running": False},
            "job": {"ends": 1, "result": "Finished(files=0)"},
            "downloads": {"published": 0, "last": None},
            "session": {"visible": False, "holds": 0},
        }
        self.assertTrue(background_transfer_finished(finished, before, file_verified=True))
        self.assertFalse(background_transfer_finished(finished, before, file_verified=False))
        for group, field, value in (
            ("job", "ends", 0), ("engine", "stops", 0), ("downloads", "published", 1),
        ):
            with self.subTest(group=group, field=field):
                snapshot = {**finished, group: {**finished[group], field: value}}
                self.assertFalse(background_transfer_finished(snapshot, before, file_verified=True))

    def test_vlc_first_open_requires_absence_and_a_new_avi_publication(self):
        scenario = self.scenario()
        scenario.cursor = lambda: {"downloads": {"published": 1}}
        scenario.wait = lambda seconds, description, predicate, *args: self.assertIs(predicate(*args), True, description)
        player = Playback(scenario)
        player.open_clip = Mock()
        with patch.object(scenario.device, "library_has", return_value=True), self.assertRaises(AssertionError):
            player.download_clip()
        player.open_clip.assert_not_called()
        with patch.object(scenario.device, "library_has", return_value=False), patch.object(scenario, "wait_probe") as probe:
            player.download_clip()
        player.open_clip.assert_called_once()
        predicate = probe.call_args.args[2]
        self.assertFalse(predicate({"downloads": {"published": 1, "last": CLIP_PATH}}))
        self.assertFalse(predicate({"downloads": {"published": 2, "last": "Clips/Colour clip.srt"}}))
        self.assertFalse(predicate({"downloads": {"published": 2, "last": CLIP}}))
        self.assertTrue(predicate({"downloads": {"published": 2, "last": CLIP_PATH}}))

    def test_seed_replays_pacing_at_outer_wait_boundaries(self):
        schedules = []
        for iteration in range(2):
            out = self.out / str(iteration)
            out.mkdir()
            env = {"PEER_DIR": str(out), "PEER_ID": "peer", "E2E_DELAY_SEED": "42", "E2E_LANE": "jitter"}
            with patch.dict(os.environ, env), patch.object(waits, "delay_between_actions") as delay:
                scenario = Scenario(out)

                def nested():
                    scenario.wait(3, "inner", lambda: True)
                    return True

                scenario.wait(3, "outer", nested)
                scenario.wait(3, "next", lambda: True)
            delays = [json.loads(line) for line in (out / "pacing.jsonl").read_text().splitlines()]
            self.assertEqual(["outer", "next"], [entry["after"] for entry in delays])
            self.assertTrue(all(1 <= entry["delay_ms"] <= 250 for entry in delays))
            self.assertEqual([entry["delay_ms"] / 1000 for entry in delays],
                             [call.args[0] for call in delay.call_args_list])
            schedules.append(delays)
        self.assertEqual(*schedules)


if __name__ == "__main__":
    unittest.main()
