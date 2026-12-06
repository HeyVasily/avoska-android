"""The computer-side peer: stock Syncthing from the pinned module (the e2e harness binary in
helper mode, as dev/e2e-emulator.sh runs it), with discovery, relays and NAT off and a throttled
send rate. The harness is the folder's only writer: the watcher and periodic rescans are off, every
content is written outside the folder and renamed in, and each change is followed by a scan."""

import datetime
import json
import os
import re
import secrets
import socket
import urllib.error
import urllib.parse
import urllib.request

import waits

REST_TIMEOUT = 30
SEND_KBPS = 1024


def free_port():
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


def epoch(stamp, whole=True):
    """Seconds since the epoch of a Syncthing time stamp (RFC 3339, up to nanoseconds), or None."""
    try:
        t = datetime.datetime.fromisoformat(re.sub(r"(\.\d{6})\d+", r"\1", stamp)).timestamp()
    except (TypeError, ValueError):
        return None
    return int(t) if whole else t


class Peer:
    def __init__(self, binary, run_dir, bind_ip, host_ip, log_path):
        self.binary = binary
        self.home = os.path.join(run_dir, "home")
        self.folder = os.path.join(run_dir, "folder")
        self.incoming = os.path.join(run_dir, "incoming")
        self.gui = f"127.0.0.1:{free_port()}"
        port = free_port()
        self.listen = f"tcp://{bind_ip}:{port}"
        self.address = f"tcp://{host_ip}:{port}"
        self.key = secrets.token_hex(16)
        self.log_path = log_path
        self.process = None
        self.log = None
        self.device_id = None

    def start(self):
        for d in (self.home, os.path.join(self.folder, ".stfolder"), self.incoming):
            os.makedirs(d, exist_ok=True)
        with open(os.path.join(self.home, "config.xml"), "w", encoding="utf-8") as f:
            f.write(f"""<configuration version="52">
    <gui enabled="true" tls="false">
        <address>{self.gui}</address>
        <apikey>{self.key}</apikey>
    </gui>
    <options>
        <listenAddress>{self.listen}</listenAddress>
        <globalAnnounceEnabled>false</globalAnnounceEnabled>
        <localAnnounceEnabled>false</localAnnounceEnabled>
        <relaysEnabled>false</relaysEnabled>
        <natEnabled>false</natEnabled>
        <maxSendKbps>{SEND_KBPS}</maxSendKbps>
        <limitBandwidthInLan>true</limitBandwidthInLan>
        <urAccepted>-1</urAccepted>
        <crashReportingEnabled>false</crashReportingEnabled>
        <autoUpgradeIntervalH>0</autoUpgradeIntervalH>
        <startBrowser>false</startBrowser>
    </options>
</configuration>
""")
        env = dict(os.environ, ENGINE_HELPER_HOME=self.home)
        self.log = open(self.log_path, "wb")
        self.process = waits.start([self.binary, "-test.run=^$"], self.log, env=env)

    def stop(self):
        waits.stop(self.process)
        if self.log:
            self.log.close()

    def rest(self, method, path, body=None, timeout=REST_TIMEOUT):
        """The answer's JSON (or text), or None when the request failed."""
        timeout = waits.budget(timeout)
        if timeout is None:
            return None
        data = json.dumps(body).encode() if body is not None else None
        request = urllib.request.Request(f"http://{self.gui}{path}", data=data, method=method,
                                         headers={"X-API-Key": self.key, "Content-Type": "application/json"})
        try:
            with urllib.request.urlopen(request, timeout=timeout) as answer:
                text = answer.read().decode()
        except (urllib.error.URLError, OSError, TimeoutError):
            return None
        try:
            return json.loads(text) if text else {}
        except ValueError:
            return text

    def up(self):
        return self.rest("GET", "/rest/system/ping") is not None

    def status(self, folder_id):
        return self.rest("GET", f"/rest/db/status?folder={urllib.parse.quote(folder_id)}")

    def scan(self, folder_id):
        """Scans the folder; Syncthing answers once the scan is done. False when it failed."""
        return self.rest("POST", f"/rest/db/scan?folder={urllib.parse.quote(folder_id)}", timeout=120) is not None

    def index(self, folder_id):
        """{path: {size, mtime}} of the indexed files, from /rest/db/browse, or None. The mtime
        is in whole seconds; the harness gives every content its own."""
        tree = self.rest("GET", f"/rest/db/browse?folder={urllib.parse.quote(folder_id)}")
        if not isinstance(tree, list):
            return None
        files = {}

        def walk(entries, prefix):
            for e in entries:
                path = prefix + e["name"]
                if "DIRECTORY" in str(e.get("type", "")).upper() or e.get("children"):
                    walk(e.get("children") or [], path + "/")
                else:
                    files[path] = {"size": e.get("size"), "mtime": epoch(e.get("modTime", ""))}
        walk(tree, "")
        return files

    def connected_since(self, device_id, second):
        """An observer: the peer has a connection to the device that it set up at or after the
        whole second `second` (Syncthing reports startedAt in whole seconds)."""
        answer = self.rest("GET", "/rest/system/connections")
        if not isinstance(answer, dict):
            return None, "no answer"
        c = answer.get("connections", {}).get(device_id, {})
        if not c.get("connected"):
            return False, "not connected"
        t = epoch(c.get("startedAt", ""), whole=False)
        if t is None:
            return None, f"startedAt {c.get('startedAt')!r}"
        return t >= second, f"connection started at {c.get('startedAt')}"

    def write(self, rel, data, mtime):
        """Installs a content at `rel`: written outside the folder, mtime set, renamed in."""
        tmp = os.path.join(self.incoming, f"c{secrets.token_hex(6)}")
        with open(tmp, "wb") as f:
            f.write(data)
            f.flush()
            os.fsync(f.fileno())
        os.utime(tmp, (mtime, mtime))
        target = os.path.join(self.folder, rel)
        os.makedirs(os.path.dirname(target), exist_ok=True)
        os.replace(tmp, target)

    def rename(self, old, new):
        target = os.path.join(self.folder, new)
        os.makedirs(os.path.dirname(target), exist_ok=True)
        os.replace(os.path.join(self.folder, old), target)

    def delete(self, rel):
        os.unlink(os.path.join(self.folder, rel))
