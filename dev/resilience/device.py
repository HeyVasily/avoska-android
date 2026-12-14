"""The phone: bounded adb calls, the debug app's state probe and engine commands, its files and
its Syncthing REST API. Every adb call has a timeout; a call that fails or times out answers None,
which observers read as unknown."""

import hashlib
import json
import os
import re
import shlex
import xml.etree.ElementTree as ET
from typing import NamedTuple

import waits

PKG = "app.avoska"
VIEWER_PKG = f"{PKG}.test"
PROBE = f"content://{PKG}.e2e"
PROBE_STATE = f"content read --uri '{PROBE}/state'"
COMMANDS = f"content://{PKG}.e2e.command"
ADB_TIMEOUT = int(os.environ.get("ADB_TIMEOUT", "60"))


def adb(*args, timeout=ADB_TIMEOUT, binary=False, sensitive=False):
    """(returncode, output) of an adb command; None as returncode when it could not run."""
    return waits.run(["adb", *args], timeout=timeout, binary=binary, sensitive=sensitive)


def shell(command, timeout=ADB_TIMEOUT, sensitive=False):
    """Output of a device shell command line, or None when adb failed."""
    rc, out = adb("shell", command, timeout=timeout, sensitive=sensitive)
    return out.replace("\r", "") if rc == 0 else None


def app_shell(command):
    """Build a shell command line as the app (run-as leaves its process alone)."""
    return f"run-as {PKG} sh -c {shlex.quote(command)}"


def unread(command, reason):
    waits.failure(["adb", "shell", command], reason)
    return None


def storage_untouched(pid):
    """
    Whether the app process `pid` has not built its object graph, through which every read and
    repair of stored files goes; None when unknown or answered by another process.
    """
    snapshot = probe_snapshot(PROBE_STATE)
    if snapshot is None:
        return None
    if str(snapshot.get("pid")) != pid:
        return unread(PROBE_STATE, f"expected the answer of PID {pid}")
    if type(snapshot.get("container")) is not bool:
        return unread(PROBE_STATE, "expected a boolean container in probe snapshot")
    return not snapshot["container"]


def probe_snapshot(command):
    out = shell(command)
    if out is None:
        return None
    try:
        snapshot = json.loads(out)
    except ValueError:
        return unread(command, "expected a JSON probe snapshot")
    if (not isinstance(snapshot, dict) or type(snapshot.get("seq")) is not int
            or not isinstance(snapshot.get("boot"), str)):
        return unread(command, "expected integer seq and string boot in probe snapshot")
    return snapshot


def folder_dir_name(folder_id):
    """RestSyncEngine.folderDirName: the library directory of a folder."""
    readable = "".join(c if c.isalnum() or c in "-_" else "_" for c in folder_id)[:40]
    return f"{readable or 'folder'}-{hashlib.sha256(folder_id.encode()).hexdigest()[:12]}"


class Probe:
    """The state probe: the last snapshot seen, and waits for the next one."""

    def __init__(self):
        self.last = None

    def _command(self, timeout_ms):
        after = self.last["seq"] if self.last else -1
        boot = self.last["boot"] if self.last else ""
        return f"content read --uri '{PROBE}/await?after={after}&boot={boot}&timeout={timeout_ms}'"

    def _read(self, command):
        snapshot = probe_snapshot(command)
        if snapshot is not None:
            self.last = snapshot
        return snapshot

    def read(self, timeout_ms=1000):
        """The first snapshot after the last one seen (or the current one after timeout_ms), or None."""
        return self._read(self._command(timeout_ms))

    def holds(self, predicate):
        """An observer: the next snapshot satisfies predicate(snapshot)."""
        def observe():
            command = self._command(1000)
            snapshot = self._read(command)
            if snapshot is None:
                return None, "the probe did not answer"
            try:
                return bool(predicate(snapshot)), json.dumps(snapshot)[:600]
            except (KeyError, TypeError) as e:
                reason = f"probe snapshot fields: {type(e).__name__}: {e}"
                return unread(command, reason), reason
        return observe


def command(method, **extras):
    """Runs an engine command (EngineCommandProvider): (ok, detail), or (None, error) when the
    call failed."""
    args = ["content", "call", "--uri", COMMANDS, "--method", method]
    for key, value in extras.items():
        # Android's content command parses colons and backslashes after shlex quoting.
        escaped = str(value).replace("\\", "\\\\").replace(":", "\\:")
        args += ["--extra", f"{key}:s:{escaped}"]
    command = shlex.join(args)
    out = shell(command)
    if out is None:
        return None, "adb failed"
    m = re.search(r"\bok=(true|false)", out)
    if not m:
        reason = "expected an ok field in the engine command response"
        return unread(command, reason), reason
    detail = re.search(r"detail=([^,}]*)", out)
    return m.group(1) == "true", (detail.group(1).strip() if detail else "")


def phone_api_address(snapshot, *, running):
    engine = snapshot.get("engine") if isinstance(snapshot, dict) else None
    address = engine.get("apiAddress") if isinstance(engine, dict) and engine.get("running") is running else None
    if isinstance(address, str):
        match = re.fullmatch(r"127\.0\.0\.1:([1-9][0-9]{0,4})", address)
        if match and int(match[1]) <= 65535:
            return address
    return None


def phone_api_session(snapshot):
    address = phone_api_address(snapshot, running=True)
    if address is not None:
        boot = snapshot.get("boot")
        starts = snapshot["engine"].get("starts")
        if isinstance(boot, str) and boot and type(starts) is int and starts > 0:
            return boot, starts, address
    return None


def phone_rest(method, path, body=""):
    """The phone's Syncthing REST API from adb shell (it listens on the device's loopback), with
    the bound address from the debug probe and key from config.xml. (status, text): True for HTTP
    200, False for a valid HTTP 404, and None when the observation failed."""
    session = phone_api_session(probe_snapshot(PROBE_STATE))
    if session is None:
        reason = "expected a running REST session from the state probe"
        return unread(PROBE_STATE, reason), reason
    command = app_shell("cat files/syncthing/config.xml")
    cfg = shell(command, sensitive=True)
    if cfg is None:
        return None, "no config"
    gui = re.search(r"<gui [^>]*>(.*?)</gui>", cfg, re.S)
    key = re.search(r"<apikey>(.*?)</apikey>", gui.group(1)) if gui else None
    if not key:
        reason = "expected a REST key in config.xml"
        return unread(command, reason), reason
    if phone_api_session(probe_snapshot(PROBE_STATE)) != session:
        reason = "REST session changed during the config read"
        return unread(PROBE_STATE, reason), reason
    address = session[2]
    port = address.split(":")[1]
    data = body.encode()
    request = (f"{method} {path} HTTP/1.0\r\nHost: {address}\r\nX-API-Key: {key.group(1)}\r\n"
               f"Content-Type: application/json\r\nContent-Length: {len(data)}\r\n\r\n").encode() + data
    # Keep the key on stdin and retain only safe diagnostics. The trailer follows a successful nc
    # exit, so the shell preserves a transport error's exit code.
    trailer = b"\nAVOSKA-NC-DONE\n"
    args = ["adb", "shell", "-T", "cat > /data/local/tmp/avoska-request.http && "
            f"nc -w 10 127.0.0.1 {port} < /data/local/tmp/avoska-request.http && printf '\\nAVOSKA-NC-DONE\\n'"]
    operation = f"{method} {path}"
    rc, out = waits.run(args, timeout=ADB_TIMEOUT, stdin=request, binary=True, operation=operation, sensitive=True)
    if rc != 0:
        return None, "the request did not run"
    if not out.endswith(trailer):
        reason = "expected the REST command completion marker"
        waits.failure(args, reason, operation)
        return None, reason
    try:
        status, body, has_length = phone_http_response(out.removesuffix(trailer))
        if not has_length:
            if status != 200:
                raise ValueError("expected one numeric HTTP Content-Length")
            try:
                value = json.loads(body.decode("utf-8"), parse_constant=invalid_json_constant)
            except (ValueError, RecursionError):
                value = None
            if not isinstance(value, dict):
                raise ValueError("expected a complete JSON object in HTTP 200 without Content-Length")
    except ValueError as e:
        reason = str(e)
        waits.failure(args, reason, operation)
        return None, reason
    if status == 200:
        return True, body.decode("utf-8", "replace")
    reason = f"HTTP {status}"
    waits.failure(args, reason, operation)
    return (False if status == 404 else None), reason


def invalid_json_constant(_):
    raise ValueError("invalid JSON numeric constant")


def phone_http_response(raw):
    """Parse status and headers, and verify any Content-Length against the original bytes."""
    head, separator, body = raw.partition(b"\r\n\r\n")
    line, *headers = head.split(b"\r\n")
    status = re.fullmatch(rb"HTTP/1\.[01] ([1-5][0-9]{2}) [\x09\x20-\x7e\x80-\xff]*", line)
    if not separator or not status:
        raise ValueError("expected a complete HTTP status and header section")
    lengths = []
    for header in headers:
        field = re.fullmatch(rb"([!#$%&'*+.^_`|~0-9a-zA-Z-]+):([\x09\x20-\x7e\x80-\xff]*)", header)
        if not field:
            raise ValueError("malformed HTTP header")
        name, value = field[1].lower(), field[2].strip(b" \t")
        if name == b"transfer-encoding":
            raise ValueError("expected an HTTP/1.0 response without Transfer-Encoding")
        if name == b"content-length":
            lengths.append(value)
    if lengths:
        if len(lengths) != 1 or not lengths[0].isdigit():
            raise ValueError("expected one numeric HTTP Content-Length")
        if (lengths[0].lstrip(b"0") or b"0") != str(len(body)).encode():
            raise ValueError("HTTP body length differs from Content-Length")
    return int(status[1]), body, bool(lengths)


def phone_json(path):
    """An observer helper: (dict or None, detail)."""
    ok, text = phone_rest("GET", path)
    if ok is not True:
        return None, text
    try:
        value = json.loads(text)
    except ValueError:
        value = None
    if not isinstance(value, dict):
        reason = "expected a JSON object in the phone's REST response"
        waits.failure(["GET", path], reason)
        return None, reason
    return value, ""


def phone_id():
    path = "/rest/system/status"
    status, detail = phone_json(path)
    if status is None:
        return None, detail
    value = status.get("myID")
    if not isinstance(value, str) or not re.fullmatch(r"[A-Z0-9-]+", value):
        reason = "expected a Syncthing device ID in myID"
        waits.failure(["GET", path], reason)
        return None, reason
    return value, ""


def inventory(folder_id, timeout=ADB_TIMEOUT):
    """Files under files/library: the folder's copies {path: {size, sha256}}, the staging files by
    name, anything that is not a file or directory, and the names directly in files/. None when the
    phone could not be read in full."""
    lib = folder_dir_name(folder_id)
    # Every listing reports its own exit status, so a failed find, stat or hash reads as unknown.
    command = app_shell(
        "cd files || exit 3; "
        "echo '== list'; if [ -d library ]; then find library ! -type d -exec stat -c '%F|%s|%n' {} +; fi; echo \"== rc $?\"; "
        f"echo '== sha'; if [ -d library/{lib} ]; then find library/{lib} -type f -exec sha256sum {{}} +; fi; echo \"== rc $?\"; "
        "echo '== files'; ls -a; echo \"== rc $?\"; echo '== end'")
    return parse_inventory(shell(command, timeout=timeout), lib, command)


def parse_inventory(out, lib, command=None):
    def invalid(reason):
        if command is not None:
            unread(command, reason)
        return None

    if out is None:
        return None
    if not out.rstrip().endswith("== end"):
        return invalid("expected the inventory completion marker")
    sections, ok, current = {}, set(), None
    for line in out.split("\n"):
        if line.startswith("== rc "):
            if line != "== rc 0" or current is None:
                status = line.removeprefix("== rc ")
                if current in ("list", "sha", "files") and status.isdecimal():
                    return invalid(f"inventory section {current} exited with code {status}")
                return invalid("expected an inventory section exit status")
            ok.add(current)
            current = None
        elif line.startswith("== "):
            current = line[3:]
            sections[current] = []
        elif current and line:
            sections[current].append(line)
    if ok != {"list", "sha", "files"}:
        return invalid("expected list, sha and files inventory sections")
    prefix = f"library/{lib}/"
    sizes, staging, other = {}, [], []
    for line in sections.get("list", []):
        fields = line.split("|", 2)
        if len(fields) != 3 or not fields[1].isdecimal():
            return invalid("expected type, size and path in the inventory listing")
        kind, size, path = fields
        if not kind.startswith("regular"):
            other.append(path)
        elif path.startswith(prefix):
            sizes[path[len(prefix):]] = int(size)
        elif path.startswith("library/.avoska-parts-"):
            staging.append(path)
        else:
            other.append(path)
    digests = {}
    for line in sections.get("sha", []):
        digest, _, path = line.partition("  ")
        if not re.fullmatch(r"[a-f0-9]{64}", digest) or not path.startswith(prefix):
            return invalid("expected a SHA-256 digest and library path in the inventory")
        digests[path[len(prefix):]] = digest
    if set(digests) != set(sizes):
        return invalid("file names differed between the inventory listing and hashing")
    files = {path: {"size": size, "sha256": digests[path]} for path, size in sizes.items()}
    return {"files": files, "staging": sorted(staging), "other": sorted(other), "app_files": sections.get("files", [])}


def staged_parts(*, nonempty=True):
    """Names of parts in staging (their names are hashes), or None on a failed read."""
    size_filter = " -size +0c" if nonempty else ""
    command = app_shell("if [ -d files/library ]; then find files/library -path 'files/library/.avoska-parts-*' "
                        f"-name '*.part'{size_filter}; fi; echo \"== rc $?\"")
    out = shell(command)
    if out is None:
        return None
    if not out.rstrip().endswith("== rc 0"):
        status = re.search(r"(?m)^== rc (\d+)\s*\Z", out)
        return unread(command, f"staging find exited with code {status[1]}" if status else "expected the staging exit status")
    return [os.path.basename(line) for line in out.split("\n") if line.endswith(".part")]


def copy_sha(folder_id, path):
    """The digest of the folder's copy of `path`, "" when there is none, or None when it could not
    be read."""
    q = shlex.quote(f"files/library/{folder_dir_name(folder_id)}/{path}")
    command = app_shell(f"if [ -f {q} ]; then sha256sum {q} && echo '== rc 0'; elif [ -e {q} ]; then echo odd; else echo '== none'; fi")
    out = shell(command)
    if out is None:
        return None
    lines = out.strip().split("\n")
    if lines == ["== none"]:
        return ""
    if len(lines) == 2 and lines[1] == "== rc 0" and re.match(r"[0-9a-f]{64} ", lines[0]):
        return lines[0][:64]
    return unread(command, "expected a copy digest or an absent copy")


def part_name(folder_id, path):
    """The bridge's staging name of a file (engine/bridge/partial.go, stagingNames)."""
    return hashlib.sha256(f"{folder_id}\0{path}".encode()).hexdigest() + ".part"


def read_json(path):
    """(value, True) for a JSON file of the app (None when it is absent, the text when it is not
    JSON), or (None, False) when it could not be read."""
    q = shlex.quote(path)
    command = app_shell(f"if [ -e {q} ]; then cat {q} && echo && echo '== end'; else echo '== end'; fi")
    out = shell(command)
    if out is None:
        return None, False
    if not out.rstrip().endswith("== end"):
        return unread(command, f"expected the completion marker for {path}"), False
    text = out.rstrip()[: -len("== end")].strip()
    if not text:
        return None, True
    try:
        return json.loads(text), True
    except ValueError:
        return text, True


def app_jobs():
    """The app's JobScheduler jobs that run (`active: …`) or wait to run (`pending: …`), from
    dumpsys, or None."""
    command = f"dumpsys jobscheduler {PKG}"
    out = shell(command)
    if out is None:
        return None
    if "Active jobs:" not in out:
        return unread(command, "expected the Active jobs section in dumpsys output")
    jobs, section = [], None
    for line in out.split("\n"):
        if line and not line[0].isspace():
            section = {"Active jobs:": "active", "Pending queue:": "pending", "Pending jobs:": "pending"}.get(line.strip())
        elif section and re.search(r"#u\w+/-?\d+ " + re.escape(PKG) + "/", line):
            jobs.append(f"{section}: {line.strip()}")
    return jobs


def pid():
    """The app's process IDs ("" when it has none), or None when adb failed."""
    # Normalize pidof's absent-process status on the phone, where adb errors cannot reach it.
    out = shell(f"pidof {PKG} || [ $? -eq 1 ]")
    return out.strip() if out is not None else None


def field(command, pattern, *, timeout=ADB_TIMEOUT):
    """Read one recognized shell field, or None when the state is unknown."""
    out = shell(command, timeout=timeout)
    if out is None:
        return None
    match = re.search(pattern, out.strip(), re.M)
    return match[1] if match else unread(command, "expected a recognized state in the response")


def boot_id():
    return field("cat /proc/sys/kernel/random/boot_id", r"^([0-9a-f-]{36})$", timeout=5)


def jobs_idle():
    return field("dumpsys jobscheduler", r"^[ \t]*DeviceIdleJobsController:\s*\n\s*Idle mode: (true|false)$")


def storage_not_low():
    return field("dumpsys jobscheduler", r"^[ \t]*StorageController:\s*\n\s*Not low: (true|false)$")


def free_bytes():
    value = field(app_shell("stat -f -c '%a %S' files"), r"^(\d+ [1-9]\d*)$")
    if value is None:
        return None
    available, block_size = map(int, value.split())
    return available * block_size


def mobile_data():
    return field("settings get global mobile_data", r"^([01])$")


def default_transport():
    command = "dumpsys connectivity"
    out = shell(command)
    if out is None:
        return None
    return parse_default_transport(out) or unread(command, "could not identify the active network transport")


def parse_default_transport(out):
    active = re.search(r"^\s*Active default network: (\d+|none)$", out, re.M)
    if active is None:
        return None
    if active[1] == "none":
        return "none"
    agent = re.search(rf"^\s*NetworkAgentInfo\{{[^\n]*\bnetwork[{{(]{active[1]}[}})][^\n]*"
                      r"\bTransports: ([A-Z_|]+)\b", out, re.M)
    return agent[1] if agent else None


def wifi_on():
    """Settings.Global.WIFI_ON: 1 and 2 are on, 0 and 3 off; anything else is unknown."""
    command = "settings get global wifi_on"
    out = shell(command)
    if out is None:
        return None
    state = {"1": True, "2": True, "0": False, "3": False}.get(out.strip())
    return unread(command, "expected a Wi-Fi setting from 0 to 3") if state is None else state


def focused():
    command = "dumpsys window"
    out = shell(command)
    if out is None:
        return None
    m = re.search(r"mCurrentFocus=.*", out)
    return m.group(0) if m else unread(command, "expected the mCurrentFocus field")


def app_on_top():
    f = focused()
    if f is None:
        return None, "no focus"
    return f" {PKG}/" in f, f


def app_left():
    on_top, focus = app_on_top()
    return (None if on_top is None else not on_top), focus


def ui_positions(labels):
    """Centers of visible text or descriptions in a fresh accessibility tree."""
    path = "/data/local/tmp/avoska-resilience-ui.xml"
    # Android can print a successful dump marker even when its XML writer fails.
    result = shell(f"rm -f -- {path} && test ! -e {path} && test ! -L {path} && uiautomator dump {path} && cat {path}")
    if result is None:
        return None
    status, marker, xml = result.partition("<?xml")
    if not marker or not any(line.endswith(f" dumped to: {path}") for line in status.splitlines()):
        return unread("uiautomator dump", "expected a successful fresh accessibility dump")
    try:
        root = ET.fromstring(marker + xml)
    except ET.ParseError:
        return unread("uiautomator dump", "could not parse the accessibility tree")
    if root.tag != "hierarchy" or root.find("node") is None:
        return unread("uiautomator dump", "expected a nonempty accessibility hierarchy")
    parents = {child: parent for parent in root.iter() for child in parent}

    def enabled(node):
        while node is not None:
            if node.get("enabled") == "false":
                return False
            node = parents.get(node)
        return True

    positions = {}
    for node in root.iter("node"):
        if node.get("package") != PKG:
            continue
        label = next((node.get(key) for key in ("text", "content-desc") if node.get(key) in labels), None)
        if label is not None and enabled(node):
            bounds = re.fullmatch(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", node.get("bounds", ""))
            if bounds is None:
                return unread("uiautomator dump", f"could not read bounds for {label!r}")
            left, top, right, bottom = map(int, bounds.groups())
            if left < right and top < bottom:
                positions[label] = ((left + right) // 2, (top + bottom) // 2)
    return positions


def viewer_events():
    path = "files/resilience-viewer.jsonl"
    command = f"run-as {VIEWER_PKG} sh -c 'if [ -e {path} ]; then cat {path}; fi'"
    out = shell(command)
    if out is None:
        return None
    try:
        events = [json.loads(line) for line in out.splitlines()]
    except ValueError:
        return unread(command, "could not parse the viewer's report")
    if not all(isinstance(event, dict) for event in events):
        return unread(command, "expected viewer event objects")
    return events


def crashes():
    """The app's crash-buffer lines from a full read, or None on a failed read."""
    rc, text = adb("logcat", "-d", "-b", "crash")
    return [line.strip() for line in text.splitlines() if PKG in line] if rc == 0 else None


class CrashLogCursor(NamedTuple):
    pid: int
    written: int
    discarded: int


def crash_log_cursor():
    """The logd PID, written entries and discarded entries, or None on a failed read."""
    command = "pidof logd && logcat -b crash -S"
    out = shell(command)
    if out is None:
        return None
    pid, _, stats = out.partition("\n")
    total = re.search(r"^Total[ \t]+[^\n]*/(\d+)[ \t]*$", stats, re.M)
    retained = re.search(r"^Now[ \t]+[^\n]*/(\d+)[ \t]*$", stats, re.M)
    if not pid.strip().isdecimal() or not total or not retained or int(retained[1]) > int(total[1]):
        return unread(command, "expected the logd PID and crash buffer Total and Now counters")
    return CrashLogCursor(int(pid), int(total[1]), int(total[1]) - int(retained[1]))


class Logcat:
    """Capture a live logcat stream as a diagnostic artifact."""

    def __init__(self, path):
        self.path = path
        self.process = None

    def start(self):
        with open(self.path, "ab") as stream:
            self.process = waits.start(["adb", "logcat", "-b", "main,system,crash", "-D", "-v", "epoch"], stream)

    def stop(self):
        waits.stop(self.process)
