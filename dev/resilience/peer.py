"""The computer-side peer: stock Syncthing from the pinned module (the e2e harness binary in
helper mode, as dev/e2e-emulator.sh runs it), with discovery, relays and NAT off and a throttled
send rate. The harness is the folder's only writer: the watcher and periodic rescans are off, every
content is written outside the folder and renamed in, and each change is followed by a scan."""

from contextlib import ExitStack, contextmanager, nullcontext
import datetime
import http.client
import io
import json
import os
from pathlib import Path
import re
import secrets
import signal
import socket
import time
import urllib.parse

import waits

REST_TIMEOUT = 30
SEND_KBPS = 1024


class PeerExited(RuntimeError):
    """The peer process ended during startup."""


def free_ports(count):
    with ExitStack() as stack:
        sockets = [stack.enter_context(socket.socket()) for _ in range(count)]
        for listener in sockets:
            listener.bind(("127.0.0.1", 0))
        return [listener.getsockname()[1] for listener in sockets]



def epoch(stamp, whole=True):
    """Seconds since the epoch of a Syncthing time stamp (RFC 3339, up to nanoseconds), or None."""
    try:
        t = datetime.datetime.fromisoformat(re.sub(r"(\.\d{6})\d+", r"\1", stamp)).timestamp()
    except (TypeError, ValueError):
        return None
    return int(t) if whole else t


class _Received:
    """A finished response's bytes, for http.client to parse (status, headers, chunked body)."""

    def __init__(self, data):
        self.data = data

    def makefile(self, *args, **kwargs):
        return io.BytesIO(self.data)


def http_request(address, method, path, headers, body, timeout, context=None):
    """One HTTP/1.1 request within `timeout` seconds of wall-clock time for the connect, the
    request, the headers and the body together. Returns (status, body bytes); raises
    OSError, TimeoutError, or HTTPException."""
    deadline = time.monotonic() + timeout

    def left():
        rest = deadline - time.monotonic()
        if rest <= 0:
            raise TimeoutError(f"no whole answer within {timeout} s")
        return rest
    host, port = address.rsplit(":", 1)
    lines = [f"{method} {path} HTTP/1.1", f"Host: {address}", "Connection: close", f"Content-Length: {len(body or b'')}"]
    lines += [f"{k}: {v}" for k, v in headers.items()]
    request = ("\r\n".join(lines) + "\r\n\r\n").encode() + (body or b"")
    received = []
    with socket.create_connection((host, int(port)), timeout=left()) as connected:
        connected.settimeout(left())
        wrapped = context.wrap_socket(connected, server_hostname=host) if context else nullcontext(connected)
        with wrapped as sock:
            sock.settimeout(left())
            sock.sendall(request)
            while True:
                sock.settimeout(left())
                data = sock.recv(65536)
                if not data:
                    break
                received.append(data)
    answer = http.client.HTTPResponse(_Received(b"".join(received)), method=method)
    answer.begin()
    status, data = answer.status, answer.read()
    left()  # a whole answer, read and parsed within the deadline
    return status, data


class Peer:
    def __init__(self, binary, run_dir, bind_ip, host_ip, log_path, send_kbps=SEND_KBPS):
        self.binary = binary
        self.home = os.path.join(run_dir, "home")
        self.folder = os.path.join(run_dir, "folder")
        self.incoming = os.path.join(run_dir, "incoming")
        gui_port, port = free_ports(2)
        self.gui = f"127.0.0.1:{gui_port}"
        self.listen = f"tcp://{bind_ip}:{port}"
        self.address = f"tcp://{host_ip}:{port}"
        self.key = secrets.token_hex(16)
        self.log_path = log_path
        self.send_kbps = send_kbps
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
        <relaysEnabled>{str(self.listen.startswith("relay://")).lower()}</relaysEnabled>
        <natEnabled>false</natEnabled>
        <maxSendKbps>{self.send_kbps}</maxSendKbps>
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

    @contextmanager
    def suspended(self, wait):
        self.check_started_process()
        self.process.send_signal(signal.SIGSTOP)
        try:
            def stopped():
                self.check_started_process()
                status = Path(f"/proc/{self.process.pid}/status").read_text(encoding="utf-8")
                return re.search(r"(?m)^State:\s+T\b", status) is not None

            wait(10, "the host peer is suspended", stopped, "HARNESS")
            yield
        finally:
            self.process.send_signal(signal.SIGCONT)

    def rest(self, method, path, body=None, timeout=REST_TIMEOUT, expected=None, starting=False):
        """The answer's JSON (or text), or None when the request failed."""
        command = [method, f"http://{self.gui}{path}"]
        timeout = waits.budget(timeout)
        if timeout is None:
            waits.failure(command, "wait deadline reached before request start")
            return None
        data = json.dumps(body).encode() if body is not None else None
        try:
            status, raw = http_request(self.gui, method, path, {"X-API-Key": self.key, "Content-Type": "application/json"},
                                       data, timeout)
        except TimeoutError:
            waits.failure(command, f"timed out after {timeout:g} s")
            return None
        except http.client.HTTPException as e:
            waits.failure(command, f"malformed HTTP response ({type(e).__name__})")
            return None
        except OSError as e:
            if starting and isinstance(e, ConnectionRefusedError):
                return False
            waits.failure(command, f"HTTP request failed ({type(e).__name__})")
            return None
        if not 200 <= status < 300:
            waits.failure(command, f"HTTP {status}")
            return None
        text = raw.decode("utf-8", "replace")
        try:
            answer = json.loads(text) if text else {}
        except ValueError:
            answer = text
        if expected is not None and not isinstance(answer, expected):
            waits.failure(command, f"expected a JSON {expected.__name__} in the peer's REST response")
            return None
        return answer

    def up(self):
        """Wait for a live peer to answer the startup ping with pong."""
        self.check_started_process()
        path = "/rest/system/ping"
        answer = self.rest("GET", path, expected=dict, starting=True)
        self.check_started_process()
        if answer is False:
            return False, "peer is not listening yet"
        if answer is None:
            return None, "peer ping failed"
        if answer.get("ping") != "pong":
            reason = "expected pong in the peer ping response"
            waits.failure(["GET", f"http://{self.gui}{path}"], reason)
            return None, reason
        return True

    def check_started_process(self):
        status = self.process.poll()
        if status is not None:
            raise PeerExited(f"the peer exited during startup with code {status}")

    def status(self, folder_id):
        return self.rest("GET", f"/rest/db/status?folder={urllib.parse.quote(folder_id)}", expected=dict)

    def scan(self, folder_id):
        """Scans the folder; Syncthing answers once the scan is done. False when it failed."""
        return self.rest("POST", f"/rest/db/scan?folder={urllib.parse.quote(folder_id)}", timeout=120) is not None

    def index(self, folder_id):
        """{path: {size, mtime}} of the indexed files, from /rest/db/browse, or None. The mtime
        is in whole seconds; the harness gives every content its own."""
        tree = self.rest("GET", f"/rest/db/browse?folder={urllib.parse.quote(folder_id)}", expected=list)
        if tree is None:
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
        path = "/rest/system/connections"
        answer = self.rest("GET", path, expected=dict)
        if answer is None:
            return None, "no answer"
        c = answer.get("connections", {}).get(device_id, {})
        if not c.get("connected"):
            return False, "not connected"
        t = epoch(c.get("startedAt", ""), whole=False)
        if t is None:
            reason = "expected an RFC 3339 startedAt in the peer connection"
            waits.failure(["GET", f"http://{self.gui}{path}"], reason)
            return None, reason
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
