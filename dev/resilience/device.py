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
COMMANDS = f"content://{PKG}.e2e.command"
ADB_TIMEOUT = int(os.environ.get("ADB_TIMEOUT", "60"))


def adb(*args, timeout=ADB_TIMEOUT, binary=False):
    """(returncode, output) of an adb command; None as returncode when it could not run."""
    return waits.run(["adb", *args], timeout=timeout, binary=binary)


def shell(command, timeout=ADB_TIMEOUT):
    """Output of a device shell command line, or None when adb failed."""
    rc, out = adb("shell", command, timeout=timeout)
    return out.replace("\r", "") if rc == 0 else None


def run_as(command, timeout=ADB_TIMEOUT):
    """A shell command line as the app (run-as does not start the app's process)."""
    return shell(f"run-as {PKG} sh -c {shlex.quote(command)}", timeout=timeout)


def folder_dir_name(folder_id):
    """RestSyncEngine.folderDirName: the library directory of a folder."""
    readable = "".join(c if c.isalnum() or c in "-_" else "_" for c in folder_id)[:40]
    return f"{readable or 'folder'}-{hashlib.sha256(folder_id.encode()).hexdigest()[:12]}"


class Probe:
    """The state probe: the last snapshot seen, and waits for the next one."""

    def __init__(self):
        self.last = None

    def read(self, timeout_ms=1000):
        """The first snapshot after the last one seen (or the current one after timeout_ms), or None."""
        after = self.last["seq"] if self.last else -1
        boot = self.last["boot"] if self.last else ""
        out = shell(f"content read --uri '{PROBE}/await?after={after}&boot={boot}&timeout={timeout_ms}'")
        if out is None:
            return None
        try:
            snapshot = json.loads(out)
            snapshot["seq"], snapshot["boot"]
        except (ValueError, KeyError, TypeError):
            return None
        self.last = snapshot
        return snapshot

    def holds(self, predicate):
        """An observer: the next snapshot satisfies predicate(snapshot)."""
        def observe():
            snapshot = self.read()
            if snapshot is None:
                return None, "the probe did not answer"
            try:
                return bool(predicate(snapshot)), json.dumps(snapshot)[:600]
            except (KeyError, TypeError) as e:
                return None, f"{type(e).__name__}: {e}"
        return observe


def command(method, **extras):
    """Runs an engine command (EngineCommandProvider): (ok, detail), or (None, error) when the
    call failed."""
    args = ["content", "call", "--uri", COMMANDS, "--method", method]
    for key, value in extras.items():
        args += ["--extra", f"{key}:s:{value}"]
    out = shell(" ".join(shlex.quote(a) for a in args))
    if out is None:
        return None, "adb failed"
    m = re.search(r"\bok=(true|false)", out)
    if not m:
        return None, out.strip()[:300]
    detail = re.search(r"detail=([^,}]*)", out)
    return m.group(1) == "true", (detail.group(1).strip() if detail else "")


def phone_rest(method, path, body=""):
    """The phone's Syncthing REST API from adb shell (it listens on the device's loopback), with
    the address and key from the debug app's config. (status, text): status None when the request
    could not be made, False when it did not answer 200."""
    cfg = run_as("cat files/syncthing/config.xml")
    if cfg is None:
        return None, "no config"
    gui = re.search(r"<gui [^>]*>(.*?)</gui>", cfg, re.S)
    addr = re.search(r"<address>(.*?)</address>", gui.group(1)) if gui else None
    key = re.search(r"<apikey>(.*?)</apikey>", gui.group(1)) if gui else None
    if not addr or not key:
        return None, "no REST address or key"
    host, port = addr.group(1).rsplit(":", 1)
    data = body.encode()
    request = (f"{method} {path} HTTP/1.0\r\nHost: {addr.group(1)}\r\nX-API-Key: {key.group(1)}\r\n"
               f"Content-Type: application/json\r\nContent-Length: {len(data)}\r\n\r\n").encode() + data
    # The request goes in on stdin, so the key is never part of a command line. nc fails when
    # nothing listens: an answer that is not 200. Without the trailer the request did not run.
    rc, out = waits.run(
        ["adb", "shell", "-T", "cat > /data/local/tmp/avoska-request.http && "
         f"nc -w 10 {host} {port} < /data/local/tmp/avoska-request.http; echo; echo AVOSKA-NC-DONE"],
        timeout=ADB_TIMEOUT, stdin=request)
    return _phone_answer(rc, out)


def _phone_answer(rc, out):
    if rc != 0 or not out.rstrip().endswith("AVOSKA-NC-DONE"):
        return None, "the request did not run"
    text = out.rstrip()[: -len("AVOSKA-NC-DONE")]
    head, _, body = text.replace("\r\n", "\n").partition("\n\n")
    if not re.match(r"HTTP/1\.\d 200 ", head):
        return False, head.split("\n", 1)[0]
    return True, body


def phone_json(path):
    """An observer helper: (dict or None, detail)."""
    ok, text = phone_rest("GET", path)
    if ok is not True:
        return None, text
    try:
        return json.loads(text), ""
    except ValueError:
        return None, text[:200]


def inventory(folder_id):
    """Files under files/library: the folder's copies {path: {size, sha256}}, the staging files,
    anything that is not a file or directory, and the names directly in files/. None when the
    phone could not be read."""
    lib = folder_dir_name(folder_id)
    out = run_as(
        "cd files || exit 3; echo '== sha'; find library -type f -exec sha256sum {} + 2>/dev/null; "
        "echo '== size'; find library -type f -exec stat -c '%s %n' {} + 2>/dev/null; "
        "echo '== other'; find library ! -type d ! -type f 2>/dev/null; echo '== files'; ls -a; echo '== end'")
    if out is None or "== end" not in out:
        return None
    sections, current = {}, None
    for line in out.split("\n"):
        if line.startswith("== "):
            current = line[3:]
            sections[current] = []
        elif current and line:
            sections[current].append(line)
    files, staging = {}, []
    prefix = f"library/{lib}/"
    sizes = {}
    for line in sections.get("size", []):
        size, _, path = line.partition(" ")
        sizes[path] = int(size)
    other = list(sections.get("other", []))
    for line in sections.get("sha", []):
        digest, _, path = line.partition("  ")
        if path.startswith(prefix):
            files[path[len(prefix):]] = {"size": sizes.get(path), "sha256": digest}
        elif path.startswith("library/.avoska-parts-"):
            staging.append(path)
        else:
            other.append(path)
    return {"files": files, "staging": sorted(staging), "other": sorted(other), "app_files": sections.get("files", [])}


def staged_parts():
    """Names of non-empty part files in staging (their names are hashes), or None."""
    out = run_as("find files/library -path 'files/library/.avoska-parts-*' -name '*.part' -size +0c 2>/dev/null; echo '== end'")
    if out is None or "== end" not in out:
        return None
    return [os.path.basename(line) for line in out.split("\n") if line.endswith(".part")]


def part_name(folder_id, path):
    """The bridge's staging name of a file (engine/bridge/partial.go, stagingNames)."""
    return hashlib.sha256(f"{folder_id}\0{path}".encode()).hexdigest() + ".part"


def read_json(path):
    out = run_as(f"cat {shlex.quote(path)} 2>/dev/null; echo; echo '== end'")
    if out is None or "== end" not in out:
        return None, False
    text = out.rsplit("== end", 1)[0].strip()
    if not text:
        return None, True
    try:
        return json.loads(text), True
    except ValueError:
        return text, True


def active_jobs():
    """The app's executing JobScheduler jobs (dumpsys), or None."""
    out = shell(f"dumpsys jobscheduler {PKG}")
    if out is None or "Active jobs:" not in out:
        return None
    jobs, active = [], False
    for line in out.split("\n"):
        if "Active jobs:" in line:
            active = True
        elif re.search(r"User-initiated jobs:|Pending jobs:|Recently completed jobs:|Job history:", line):
            active = False
        elif active and f"{PKG}/" in line:
            jobs.append(line.strip())
    return jobs


def pid():
    """The app's process IDs ("" when it has none), or None when adb failed."""
    rc, out = adb("shell", f"pidof {PKG}")
    if rc == 0:
        return out.strip()
    return "" if rc == 1 and not out.strip() else None


def wifi_on():
    out = shell("settings get global wifi_on")
    if out is None:
        return None
    return out.strip() != "0"


def focused():
    out = shell("dumpsys window")
    if out is None:
        return None
    m = re.search(r"mCurrentFocus=.*", out)
    return m.group(0) if m else None


def app_on_top():
    f = focused()
    if f is None:
        return None, "no focus"
    return f" {PKG}/" in f, f


def app_left():
    on_top, focus = app_on_top()
    return (None if on_top is None else not on_top), focus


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
        """Writes a marker to the device log and waits until the stream has it."""
        token = f"resilience mark {time.time_ns()} {re.sub(r'[^A-Za-z0-9 ]', '', text)}"
        shell(f"log -t AvoskaResilience {shlex.quote(token)}")
        w.wait(20, f"the logcat stream has '{token}'", lambda: token.encode() in open(self.path, "rb").read())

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
