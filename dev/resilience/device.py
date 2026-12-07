"""The phone: bounded adb calls, the debug app's state probe and engine commands, its files and
its Syncthing REST API. Every adb call has a timeout; a call that fails or times out answers None,
which observers read as unknown."""

import hashlib
import json
import os
import re
import shlex
import time

import waits

PKG = "app.avoska"
PROBE = f"content://{PKG}.e2e"
PROBE_STATE = f"content read --uri '{PROBE}/state'"
COMMANDS = f"content://{PKG}.e2e.command"
ADB_TIMEOUT = int(os.environ.get("ADB_TIMEOUT", "60"))


def adb(*args, timeout=ADB_TIMEOUT, binary=False):
    """(returncode, output) of an adb command; None as returncode when it could not run."""
    return waits.run(["adb", *args], timeout=timeout, binary=binary)


def shell(command, timeout=ADB_TIMEOUT):
    """Output of a device shell command line, or None when adb failed."""
    rc, out = adb("shell", command, timeout=timeout)
    return out.replace("\r", "") if rc == 0 else None


def app_shell(command):
    """Build a shell command line as the app (run-as leaves its process alone)."""
    return f"run-as {PKG} sh -c {shlex.quote(command)}"


def unread(command, reason):
    waits.failure(["adb", "shell", command], reason)
    return None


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
        args += ["--extra", f"{key}:s:{value}"]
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


def phone_rest(method, path, body=""):
    """The phone's Syncthing REST API from adb shell (it listens on the device's loopback), with
    the address and key from the debug app's config. (status, text): status None when the request
    could not be made, False when it did not answer 200."""
    command = app_shell("cat files/syncthing/config.xml")
    cfg = shell(command)
    if cfg is None:
        return None, "no config"
    gui = re.search(r"<gui [^>]*>(.*?)</gui>", cfg, re.S)
    addr = re.search(r"<address>(.*?)</address>", gui.group(1)) if gui else None
    key = re.search(r"<apikey>(.*?)</apikey>", gui.group(1)) if gui else None
    if not addr or not key:
        reason = "expected a REST address and key in config.xml"
        return unread(command, reason), reason
    host, port = addr.group(1).rsplit(":", 1)
    data = body.encode()
    request = (f"{method} {path} HTTP/1.0\r\nHost: {addr.group(1)}\r\nX-API-Key: {key.group(1)}\r\n"
               f"Content-Type: application/json\r\nContent-Length: {len(data)}\r\n\r\n").encode() + data
    # The request goes in on stdin, so the key is never part of a command line. nc fails when
    # nothing listens: an answer that is not 200. Without the trailer the request did not run.
    args = ["adb", "shell", "-T", "cat > /data/local/tmp/avoska-request.http && "
            f"nc -w 10 {host} {port} < /data/local/tmp/avoska-request.http; echo; echo AVOSKA-NC-DONE"]
    operation = f"{method} {path}"
    rc, out = waits.run(args, timeout=ADB_TIMEOUT, stdin=request, operation=operation)
    if rc != 0:
        return None, "the request did not run"
    if not out.rstrip().endswith("AVOSKA-NC-DONE"):
        reason = "expected the REST command completion marker"
        waits.failure(args, reason, operation)
        return None, reason
    text = out.rstrip()[: -len("AVOSKA-NC-DONE")]
    head, _, body = text.replace("\r\n", "\n").partition("\n\n")
    if not re.match(r"HTTP/1\.\d 200 ", head):
        status = re.match(r"HTTP/1\.\d (\d{3})\b", head)
        reason = f"HTTP {status[1]}" if status else "expected an HTTP status line"
        waits.failure(args, reason, operation)
        return False, reason
    return True, body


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


def inventory(folder_id):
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
    return parse_inventory(shell(command), lib, command)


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


def staged_parts():
    """Names of non-empty part files in staging (their names are hashes), or None."""
    command = app_shell("if [ -d files/library ]; then find files/library -path 'files/library/.avoska-parts-*' "
                        "-name '*.part' -size +0c; fi; echo \"== rc $?\"")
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


PUBLISHED = re.compile(r" [VDIWEF] AvoskaTransfers *: Download published: (.*)$")


def published_names(text):
    """The names in the debug probe's "Download published:" lines of a logcat text."""
    return {m.group(1) for m in (PUBLISHED.search(line.rstrip("\r")) for line in text.split("\n")) if m}


class Logcat:
    """One logcat stream (main, system and crash buffers) for the whole run; crash lines of the
    app are read from it."""

    def __init__(self, path):
        self.path = path
        self.process = None

    def start(self):
        adb("logcat", "-c")
        self.file = open(self.path, "wb")
        self.process = waits.start(["adb", "logcat", "-b", "main,system,crash", "-D", "-v", "epoch"], self.file)

    def stop(self):
        waits.stop(self.process)
        if self.process is not None:
            self.file.close()

    def running(self):
        return self.process is not None and self.process.poll() is None

    def mark(self, w, text):
        """Writes a marker to the device log, waits until the stream has it and returns it."""
        token = f"resilience mark {time.time_ns()} {re.sub(r'[^A-Za-z0-9 ]', '', text)}"
        shell(f"log -t AvoskaResilience {shlex.quote(token)}")
        w.wait(20, f"the logcat stream has '{token}'", lambda: token.encode() in open(self.path, "rb").read())
        return token

    def published_after(self, token):
        """The names the debug probe logged as published after the marker `token`."""
        with open(self.path, "rb") as f:
            text = f.read().decode("utf-8", "replace")
        return published_names(text[text.find(token):] if token in text else "")

    def crashes(self):
        lines, crash = [], False
        with open(self.path, "rb") as f:
            for raw in f.read().decode("utf-8", "replace").split("\n"):
                if raw.startswith("--------- "):
                    crash = raw.split()[-1] == "crash"
                    continue
                if crash and PKG in raw:
                    lines.append(raw.strip())
        return lines

    def engine_line(self, pattern):
        with open(self.path, "rb") as f:
            for raw in f.read().decode("utf-8", "replace").split("\n"):
                if re.search(r" [IWEF] AvoskaEngine *: " + pattern, raw):
                    return raw
        return None
