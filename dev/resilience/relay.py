"""Private Syncthing discovery and relay services for the CI guest."""

import http.client
import json
from pathlib import Path
import re
import socket
import ssl
from urllib.parse import parse_qs, urlsplit

from peer import free_ports, http_request, start_bound
import waits

LOOPBACK = "127.0.0.1"


def all_relay(connection):
    if not connection.get("connected"):
        return False
    links = [connection.get("primary", {}), *(connection.get("secondary") or [])]
    return all(link.get("type", "").startswith("relay-") for link in links)


class Servers:
    def __init__(self, out, guest_host, wait):
        self.out = Path(out)
        self.state = self.out / "peer-run" / "servers"
        self.state.mkdir(parents=True)
        self.guest_host = guest_host
        self.wait = wait
        self.relay_port = self.status_port = self.discovery_port = None
        self.relay_id = self.discovery_id = None
        self.relay = self.discovery = None
        self.relay_reservation = None
        self.relay_boots = 0

    @property
    def host_relay(self):
        return f"relay://{LOOPBACK}:{self.relay_port}/?id={self.relay_id}"

    @property
    def phone_relay(self):
        return f"relay://{self.guest_host}:{self.relay_port}/?id={self.relay_id}"

    @property
    def phone_discovery(self):
        return f"https://{self.guest_host}:{self.discovery_port}/?id={self.discovery_id}&noannounce"

    def start_relay(self):
        start_bound(self.launch_relay, self.relay_ready, self.stop_relay, self.wait, 30,
                    "the private relay identifies itself and serves status")

    def launch_relay(self):
        if self.relay_id is None:
            self.relay_port, self.status_port = free_ports(2)
        else:
            self.status_port = next(port for port in free_ports(2) if port != self.relay_port)
        if self.relay_reservation:
            self.relay_reservation.close()
            self.relay_reservation = None
        self.relay_boots += 1
        log = self.out / f"relay-{self.relay_boots}.log"
        state = self.state / "relay"
        state.mkdir(exist_ok=True)
        with log.open("wb") as stream:
            self.relay = waits.start([str(self.out / "strelaysrv"), "-listen", f"{LOOPBACK}:{self.relay_port}",
                                      "-ext-address", f"0.0.0.0:{self.relay_port}", "-keys", str(state), "-pools=",
                                      "-status-srv", f"{LOOPBACK}:{self.status_port}", "-protocol", "tcp4"], stream)
        return log

    def relay_ready(self):
        log = self.out / f"relay-{self.relay_boots}.log"
        line = re.search(r"URI: (relay://\S+)", log.read_text(encoding="utf-8"))
        status = self.relay_status()
        if line is None or status is None:
            return None, "relay URI or status is not available"
        self.relay_id = parse_qs(urlsplit(line[1]).query)["id"][0]
        return True

    def relay_status(self):
        status, body = self.request(self.status_port, "GET", "/status")
        return body if status == 200 and isinstance(body, dict) else None

    def stop_relay(self, *, reserve=False):
        waits.stop(self.relay)
        if reserve:
            listener = socket.socket()
            try:
                listener.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
                listener.bind((LOOPBACK, self.relay_port))
            except OSError:
                listener.close()
                raise
            self.relay_reservation = listener

    def start_discovery(self):
        start_bound(self.launch_discovery, self.discovery_ready, lambda: waits.stop(self.discovery), self.wait, 60,
                    "the private discovery server identifies itself and answers HTTPS")

    def launch_discovery(self):
        self.discovery_port, = free_ports(1)
        log = self.out / "discovery.log"
        state = self.state / "discovery"
        state.mkdir(exist_ok=True)
        self.certificate = state / "cert.pem"
        with log.open("wb") as stream:
            self.discovery = waits.start([str(self.out / "stdiscosrv"), "--listen", f"{LOOPBACK}:{self.discovery_port}",
                                          "--cert", str(self.certificate), "--key", str(state / "key.pem"),
                                          "--db-dir", str(state)], stream)
        return log

    def discovery_ready(self):
        log = self.out / "discovery.log"
        match = re.search(r"deviceId=([A-Z0-9-]+)", log.read_text(encoding="utf-8"))
        if not match:
            return None, "discovery certificate ID is not available"
        self.discovery_id = match[1]
        return self.discover("GET", "/ping")[0] == 204

    def discover(self, method, path, body=None, peer_home=None):
        context = ssl.create_default_context(cafile=str(self.certificate))
        # The server is pinned by certificate here and by Syncthing Device ID on the phone.
        context.check_hostname = False
        if peer_home is not None:
            context.load_cert_chain(Path(peer_home) / "cert.pem", Path(peer_home) / "key.pem")
        return self.request(self.discovery_port, method, path, body, context)

    def addresses(self, peer_id):
        status, data = self.discover("GET", f"/?device={peer_id}")
        return data.get("addresses") if status == 200 and isinstance(data, dict) else None

    def announce(self, peer):
        # The discovery server discards loopback advertisements. Register the guest alias
        # through Syncthing's normal authenticated announcement endpoint instead.
        status, _ = self.discover("POST", "/", {"addresses": [self.phone_relay]}, peer_home=peer.home)
        return status == 204

    @staticmethod
    def request(port, method, path, body=None, context=None):
        budget = waits.budget(10)
        if budget is None:
            return None, None
        try:
            status, out = http_request(f"{LOOPBACK}:{port}", method, path, {"Content-Type": "application/json"},
                                       json.dumps(body).encode() if body is not None else None, budget, context=context)
        except (OSError, ValueError, http.client.HTTPException):
            return None, None
        try:
            return status, json.loads(out)
        except ValueError:
            return status, None

    def stop(self):
        self.stop_relay()
        if self.relay_reservation:
            self.relay_reservation.close()
        waits.stop(self.discovery)
