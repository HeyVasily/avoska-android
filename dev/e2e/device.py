"""Bounded adb commands, completed shell reads and Android observations."""

import hashlib
import json
import os
from pathlib import Path
import re
import secrets
import shlex
import sys
import struct
import zlib
import xml.etree.ElementTree as ET

DEV = Path(__file__).resolve().parents[1]
sys.path.append(str(DEV / "resilience"))
import waits
from dev.resilience.device import PROBE_STATE, phone_api_address, phone_api_session, phone_http_response

PKG = "app.avoska"
ADB_TIMEOUT = int(os.environ.get("ADB_TIMEOUT", "60"))
WINDOWS = "dumpsys window displays && dumpsys window windows"
PACKAGES = "pm list packages"
CLOSE_DIALOGS = "am broadcast -a android.intent.action.CLOSE_SYSTEM_DIALOGS"
# System apps whose "not responding" dialog from a loaded boot is closed while settling.
BOOT_ANR_PACKAGES = {
    "com.android.systemui",
    "com.android.launcher3",
    "com.google.android.apps.nexuslauncher",
    "com.google.android.gms",
    "com.google.android.gms.persistent",
}
WINDOW_HEADER = r"^  Window #\d+ Window\{(\S+) u\d+ ([^\n]+)\}:[ \t]*$"
NAVIGATION_INSET = r"\btype=navigationBars,.*?\binsetsSize=(Insets\{[^}]*\})"
SYSTEM_DIALOG_TYPES = {"SYSTEM_DIALOG", "SYSTEM_ALERT", "SYSTEM_ERROR", "KEYGUARD_DIALOG"}
PERMISSION_CONTROLLERS = {"com.android.permissioncontroller", "com.google.android.permissioncontroller"}
PERMISSION_DIALOGS = {
    "GrantPermissionsActivity", "ReviewPermissionsActivity", "PermissionRationaleActivity",
    "PermissionDialogStreamingBlockedActivity",
}


class Failure(RuntimeError):
    """The scenario could not establish a required condition."""


def negate(observer):
    def inverted(*args):
        answer = observer(*args)
        return None if answer is None else not answer
    return inverted


REFUSED = object()


class Device:
    def __init__(self, out):
        self.out = out
        self.snapshot = None

    def adb(self, *args, timeout=ADB_TIMEOUT, **options):
        return waits.run(["adb", *args], timeout=timeout, **options)

    def require(self, *args, timeout=ADB_TIMEOUT):
        status, out = self.adb(*args, timeout=timeout)
        if status != 0:
            raise Failure(f"adb {' '.join(args)} exited {status}")
        return out

    def shell(self, *args):
        return self.require("shell", shlex.join(args))

    def completed(self, command, *, stdin=None, sensitive=False):
        trailer = f"AVOSKA-RC-{secrets.token_hex(16)}=".encode()
        script = f"{command}; avoska_rc=$?; printf '\\n{trailer.decode()}%s\\n' \"$avoska_rc\""
        status, raw = self.adb(
            "shell", "-T", script, timeout=20, stdin=stdin, binary=True,
            sensitive=sensitive, clean_stderr=True,
        )
        match = re.search(rb"\n" + trailer + rb"([0-9]+)\r?\n\Z", raw)
        if status != 0 or not match:
            remote = f", remote status {int(match[1])}" if match else ""
            waits.failure(["adb", "shell", command], f"incomplete device read{remote}")
            return None
        return int(match[1]), raw[:match.start()]

    def read(self, command, *, sensitive=False):
        answer = self.completed(command, sensitive=sensitive)
        if answer is None:
            return None
        status, raw = answer
        if status != 0:
            waits.failure(["adb", "shell", command], f"remote status {status}")
            return None
        return raw.decode("utf-8", "replace").replace("\r", "").rstrip("\n")

    def dump(self, command):
        out = self.read(command)
        if not out or re.search(
            r"^\s*(Error dumping service|Can.t find service|Permission Denial|Exception occurred|\*\*\* SERVICE .*DUMP TIMEOUT)",
            out, re.IGNORECASE | re.MULTILINE,
        ):
            waits.failure(["adb", "shell", command], "invalid service dump")
            return None
        return out

    def app_read(self, *args):
        return self.read(shlex.join(["run-as", PKG, *args]))

    def phone_probe(self):
        try:
            return json.loads(self.read(PROBE_STATE))
        except (TypeError, ValueError):
            return None

    def phone(self, method, path, body=None):
        session = phone_api_session(self.phone_probe())
        if session is None:
            return None, None
        config = self.read(f"run-as {PKG} cat files/syncthing/config.xml", sensitive=True)
        try:
            gui = ET.fromstring(config).find("gui")
            key = gui.findtext("apikey")
            if not key:
                return None, None
        except (AttributeError, TypeError, ET.ParseError, ValueError):
            return None, None
        if phone_api_session(self.phone_probe()) != session:
            return None, None
        return self.phone_request(method, path, session[2], body, key)

    def phone_request(self, method, path, addr, body=None, key=None):
        port = addr.split(":")[1]
        payload = b"" if body is None else json.dumps(body).encode()
        auth = f"X-API-Key: {key}\r\n" if key is not None else ""
        headers = (
            f"{method} {path} HTTP/1.0\r\nHost: {addr}\r\n{auth}"
            f"Content-Type: application/json\r\nContent-Length: {len(payload)}\r\n\r\n"
        ).encode()
        result = self.completed(
            f"timeout 15 nc -w 10 127.0.0.1 {port} 2>&1",
            stdin=headers + payload, sensitive=key is not None,
        )
        if result is None:
            return None, None
        status, raw = result
        if status == 1 and re.fullmatch(rb"(nc|netcat): connect: Connection refused\r?\n", raw):
            return REFUSED, None
        if status != 0:
            return None, None
        try:
            status, body, has_length = phone_http_response(raw)
            if not has_length and (status != 200 or not isinstance(json.loads(body), dict)):
                return None, None
        except (ValueError, RecursionError):
            return None, None
        if status == 200:
            return True, body
        return (False if status == 404 else None), None

    def phone_holds(self, path, predicate):
        ok, raw = self.phone("GET", path)
        return evaluate(raw, predicate) if ok is True else (None if ok is REFUSED else ok)

    def phone_closed(self):
        address = phone_api_address(self.phone_probe(), running=False)
        if address is None:
            return None
        outcome, _ = self.phone_request("GET", "/rest/noauth/health", address)
        return None if outcome is None else outcome is REFUSED

    def command(self, method, **extras):
        """Runs a debug engine command (EngineCommandProvider): the app's ok answer, or None when
        the call or its answer was incomplete."""
        args = ["content", "call", "--uri", f"content://{PKG}.e2e.command", "--method", method]
        for key, value in extras.items():
            args += ["--extra", f"{key}:s:{value}"]
        out = self.read(shlex.join(args))
        match = re.search(r"\bok=(true|false)", out or "")
        return None if match is None else match.group(1) == "true"

    def probe_holds(self, predicate):
        last = self.snapshot or {"seq": -1, "boot": ""}
        query = f"after={last['seq']}&boot={last['boot']}&timeout=1000"
        command = f"content read --uri 'content://{PKG}.e2e/await?{query}'"
        raw = self.read(command)
        try:
            current = json.loads(raw)
            if type(current["seq"]) is not int or not re.fullmatch(r"[a-zA-Z0-9_-]+", current["boot"]):
                return None
        except (TypeError, ValueError, KeyError):
            return None
        self.snapshot = current
        (self.out / "probe.json").write_text(raw + "\n")
        return evaluate(current, predicate)

    def library_files(self, *filters):
        return self.app_read("find", "files", "-path", "files/library/*", "-type", "f", *filters)

    def library_file(self, name):
        pattern = re.sub(r"([\\*?\[])", r"\\\1", name)
        out = self.library_files("-name", pattern)
        if out is None or any(
            not path.startswith("files/library/") or path.rsplit("/", 1)[-1] != name for path in out.splitlines()
        ):
            return None
        return out.partition("\n")[0]

    def library_has(self, name):
        path = self.library_file(name)
        return None if path is None else bool(path)

    def matches_peer_file(self, source, name):
        path = self.library_file(Path(name).name)
        if not path:
            return None if path is None else False
        digest = self.app_read("sha256sum", path)
        if digest is None or not re.match(r"[0-9a-f]{64} ", digest):
            return None
        with (source / name).open("rb") as peer_file:
            return digest[:64] == hashlib.file_digest(peer_file, "sha256").hexdigest()

    def has_part(self, name=None, *, with_bytes=True):
        pattern = "*.part"
        if name is not None:
            folder, path = name
            pattern = hashlib.sha256(f"{folder}\0{path}".encode()).hexdigest() + ".part"
        size = ("-size", "+0c") if with_bytes else ()
        parts = self.library_files("-name", pattern, *size)
        return None if parts is None else bool(parts)

    def device_json_holds(self, path, predicate):
        raw = self.app_read("cat", path)
        if raw is not None:
            (self.out / Path(path).name).write_text(raw + "\n")
        return evaluate(raw, predicate)

    def has_system_ui(self):
        """Whether the image has System UI; Automated Test Device images do not."""
        packages = (self.read(PACKAGES) or "").splitlines()
        # Every complete list names the framework package.
        return "package:com.android.systemui" in packages if "package:android" in packages else None

    def clear_focus(self, *, starting=False, system_ui=True):
        """Return the focused window when System UI is ready and the screen is clear.

        An image without `system_ui` has no status bar: a focused activity shows it is ready.
        """
        dump = self.dump(WINDOWS)
        if not dump or not dump.startswith("WINDOW MANAGER DISPLAY CONTENTS"):
            return None
        displays, header, windows = dump.partition("\nWINDOW MANAGER WINDOWS")
        if not header:
            return None
        focus = re.search(r"^[ \t]*mCurrentFocus=Window\{(\S+) u\d+ [^\n]+\}$", displays, re.MULTILINE)
        matches = list(re.finditer(WINDOW_HEADER, windows, re.MULTILINE))
        status_bar = focus_found = activity_focused = False
        for index, window in enumerate(matches):
            window_id, title = window.groups()
            end = matches[index + 1].start() if index + 1 < len(matches) else len(windows)
            details = windows[window.end():end]
            has_surface = "mHasSurface=true" in details
            visible = has_surface and "isReadyForDisplay()=true" in details
            focused = focus is not None and focus[1] == window_id
            focus_found |= focused
            from_system_ui = re.search(r"\bpackage=com\.android\.systemui\b", details) or title.startswith(
                "com.android.systemui/"
            )
            match = re.search(r"\bty=(\w+)", details)
            kind = match[1] if match else ""
            activity_focused |= focused and kind == "BASE_APPLICATION"
            if title == "StatusBar" and kind == "STATUS_BAR":
                status_bar = not starting or (visible and bool(re.search(r"\bmDrawState=HAS_DRAWN\b", details)))
            if visible or focused:
                owner, _, component = title.partition("/")
                permission_dialog = owner in PERMISSION_CONTROLLERS and component.rsplit(".", 1)[-1] in PERMISSION_DIALOGS
                volume_overlay = from_system_ui and kind == "VOLUME_OVERLAY"
                named_dialog = re.match(r"Application (?:Not Responding|Error):", title)
                wifi_dialog = re.search(r"(?i)wifi[^ /]*dialog|wifi\.dialog", title)
                unexpected_system_ui = focused and from_system_ui and title not in {"NotificationShade", "StatusBar"}
                if (kind in SYSTEM_DIALOG_TYPES or named_dialog or wifi_dialog
                        or permission_dialog or volume_overlay or unexpected_system_ui):
                    raise Failure(f"system dialog is showing: {title}")
        ready = status_bar if system_ui else activity_focused
        if ready and focus_found:
            return focus[0].strip()
        waits.failure(["adb", "shell", WINDOWS], "the screen is not ready" if not ready else
                      "no window has focus" if focus is None else "the focused window is gone")
        return None

    def system_ui_ready(self):
        boot = self.read("getprop sys.boot_completed")
        if boot != "1":
            return (False if boot is not None else None), "Android boot has not completed"
        system_ui = self.has_system_ui()
        if system_ui is None:
            return None, "could not list the installed packages"
        if self.clear_focus(starting=True, system_ui=system_ui) is not None:
            return True, ""
        return False, ("waiting for the System UI status bar to draw and a window to have focus" if system_ui
                       else "no System UI on this image; waiting for an activity to have focus")

    def navigation_bar_ready(self):
        """Whether the navigation bar window has the size its launcher set.

        A display change while the launcher adds this window can leave it at the old display's
        height: it then takes the taps at the bottom of every app until the launcher restarts.
        Its current inset then matches none of its insets per rotation. An image without a
        navigation bar has nothing to compare.
        """
        dump = self.dump(WINDOWS)
        if dump is None:
            return None, "could not read the windows"
        for window in re.split(r"^  Window #", dump, flags=re.MULTILINE)[1:]:
            current, _, rotations = window.partition("paramsForRotation:")
            if "ty=NAVIGATION_BAR " not in current:
                continue
            inset = re.search(NAVIGATION_INSET, current)
            rotated = re.findall(NAVIGATION_INSET, rotations)
            if inset and rotated and inset[1] not in rotated:
                return False, f"its window has {inset[1]}, but {rotated[0]} at rotation 0"
        return True, ""

    def settled(self):
        """Whether Android has booted, its one-minute load fell below 1.5 per CPU and no app
        shows that it is not responding.

        Right after a boot on a busy host the load can stay far above that for minutes, and
        System UI or the launcher then stop responding and show a dialog. That dialog stays
        after the load falls, so it is closed here, before the app under test is installed.
        Any other app's dialog fails at once.
        """
        boot = self.read("getprop sys.boot_completed")
        if boot != "1":
            return (False if boot is not None else None), "Android boot has not completed"
        raw = self.read("cat /proc/loadavg && nproc")
        match = re.fullmatch(r"(\d+\.\d+) \S+ \S+ \S+ \S+\s+(\d+)", (raw or "").strip())
        if match is None:
            return None, "could not read the load average and CPU count"
        load, cpus = float(match[1]), int(match[2])
        if load >= 1.5 * cpus:
            return False, f"load {load} on {cpus} CPUs"
        windows = self.dump(WINDOWS)
        if windows is None:
            return None, "could not read the windows"
        anrs = re.findall(r"^  Window #\d+ Window\{\S+ u\d+ (Application Not Responding: ([^\n]+))\}:", windows, re.MULTILINE)
        if anrs:
            # Only system apps' dialogs are closed, and the broadcast closes every dialog, so any
            # other app's dialog fails at once, before it.
            for title, package in anrs:
                if package not in BOOT_ANR_PACKAGES:
                    raise Failure(f"system dialog is showing: {title}")
            titles = ", ".join(title for title, _ in anrs)
            if self.read(CLOSE_DIALOGS) is None:
                return None, f"could not close {titles}"
            return False, f"closed {titles}, shown while the boot loaded the device"
        return True, ""

    def require_clear_screen(self):
        if self.clear_focus() is None:
            raise Failure("could not verify that System UI is ready and the screen is clear")

    def capture(self, path, *, png=True):
        if self.clear_focus() is None:
            return None
        args = ["exec-out", "screencap"]
        if png:
            args.append("-p")
        status, raw = self.adb(*args, binary=True, clean_stderr=True)
        if self.clear_focus() is None or status != 0:
            return None
        if not raw or (png and not complete_png(raw)):
            waits.failure(["adb", *args], "incomplete screenshot")
            return None
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(raw)
        return True

    def top_activity(self):
        dump = self.dump("dumpsys activity activities")
        if not dump or not dump.startswith("ACTIVITY MANAGER ACTIVITIES"):
            return None
        match = re.search(r"^.*(?:topResumedActivity|mResumedActivity)[=:]\s*ActivityRecord\{.*$", dump, re.MULTILINE)
        return match[0] if match else ""


def complete_png(raw):
    """Check the PNG framing and chunk CRCs through the final IEND."""
    if not raw.startswith(b"\x89PNG\r\n\x1a\n"):
        return False
    offset = 8
    has_data = False
    while offset + 12 <= len(raw):
        length, kind = struct.unpack_from(">I4s", raw, offset)
        end = offset + length + 12
        if end > len(raw):
            return False
        if offset == 8 and (kind != b"IHDR" or length != 13):
            return False
        if zlib.crc32(raw[offset + 4:end - 4]) != struct.unpack_from(">I", raw, end - 4)[0]:
            return False
        if kind == b"IEND":
            return length == 0 and end == len(raw) and has_data
        has_data |= kind == b"IDAT" and length > 0
        offset = end
    return False


def evaluate(raw, predicate):
    if raw is None:
        return None
    try:
        return bool(predicate(raw if isinstance(raw, dict) else json.loads(raw)))
    except (TypeError, ValueError, KeyError, AttributeError):
        return None


def main():
    action, destination = sys.argv[1:]
    path = Path(destination)
    device = Device(path if action in {"settle", "wait"} else path.parent)
    try:
        if action == "settle":
            waits.Waits(path / "settle-waits.jsonl", scale=1).wait(600, "the emulator settles after boot", device.settled)
        elif action == "wait":
            wait = waits.Waits(path / "system-ui-waits.jsonl", scale=1).wait
            wait(600, "System UI ready", device.system_ui_ready)
            wait(30, "a navigation bar sized for this display, not left over from another size", device.navigation_bar_ready)
        elif action == "check":
            device.require_clear_screen()
        elif action != "capture":
            raise Failure(f"unknown System UI action: {action}")
        elif device.capture(path) is None:
            raise Failure(f"could not capture {path.name} with System UI ready and the screen clear")
    except (Failure, waits.Timeout) as error:
        print(error, file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
