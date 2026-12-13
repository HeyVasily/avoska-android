"""The peer's REST calls end within one wall-clock deadline, also when the answer keeps streaming."""

import json
import os
from pathlib import Path
import socket
import sys
import threading
import tempfile
import time
import types
import unittest
from unittest import mock

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))

import peer  # noqa: E402
import waits  # noqa: E402


class Server:
    """A one-connection HTTP server on 127.0.0.1 that sends `parts`, `gap` seconds apart."""

    def __init__(self, parts, gap):
        self.listener = socket.create_server(("127.0.0.1", 0))
        self.address = f"127.0.0.1:{self.listener.getsockname()[1]}"
        self.stopped = threading.Event()
        self.thread = threading.Thread(target=self.serve, args=(parts, gap), daemon=True)
        self.thread.start()

    def serve(self, parts, gap):
        conn, _ = self.listener.accept()
        with conn:
            conn.recv(65536)
            for part in parts:
                if self.stopped.wait(gap):
                    return
                try:
                    conn.sendall(part)
                except OSError:
                    return

    def close(self):
        self.stopped.set()
        self.thread.join(timeout=10)
        self.listener.close()


class HttpRequestTest(unittest.TestCase):
    def test_only_a_reported_bind_collision_restarts_a_service(self):
        with tempfile.TemporaryDirectory() as output:
            log = Path(output) / "service.log"
            messages = iter(["listen tcp 127.0.0.1:30875: bind: address already in use", "ready"])

            def start():
                log.write_text(next(messages), encoding="utf-8")
                return log

            stop, ready = mock.Mock(), mock.Mock(return_value=True)
            wait = waits.Waits(Path(output) / "waits.jsonl")
            with mock.patch("builtins.print"):
                peer.start_bound(start, ready, stop, lambda limit, label, check, _: wait.wait(limit, label, check), 5, "service")
            stop.assert_called_once_with()
            ready.assert_called_once_with()
            log.write_text("database corruption", encoding="utf-8")
            ready.side_effect = peer.PeerExited("database corruption")
            stop.reset_mock()
            with self.assertRaisesRegex(peer.PeerExited, "database corruption"):
                peer.start_bound(lambda: log, ready, stop, lambda _, __, check, ___: check(), 5, "service")
            stop.assert_not_called()

    def test_guest_address_comes_from_the_bound_data_listener(self):
        p = peer.Peer("unused", "/nonexistent", "127.0.0.1", "10.0.2.2", "/nonexistent/log")
        with (mock.patch.object(p, "up", return_value=True),
              mock.patch.object(p, "rest", side_effect=[
                  {"connectionServiceStatus": {p.listen: {"lanAddresses": ["tcp://127.0.0.1:0"]}}},
                  {"connectionServiceStatus": {p.listen: {"lanAddresses": ["tcp://127.0.0.1:33007"]}}},
              ])):
            self.assertFalse(p.listeners_ready()[0])
            self.assertIsNone(p.address)
            self.assertTrue(p.listeners_ready())
            self.assertEqual(p.address, "tcp://10.0.2.2:33007")

    def test_a_chunked_answer_is_read_whole(self):
        server = Server([b"HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n", b"3\r\n{\"a\r\n", b"3\r\n\":1\r\n",
                         b"1\r\n}\r\n0\r\n\r\n"], 0.01)
        try:
            status, body = peer.http_request(server.address, "GET", "/x", {}, None, 10)
        finally:
            server.close()
        self.assertEqual((200, b'{"a":1}'), (status, body))

    def test_a_slow_stream_ends_at_the_deadline(self):
        # A byte every 0.1 s: a socket inactivity timeout of 1 s would never fire.
        server = Server([b"HTTP/1.1 200 OK\r\nContent-Length: 1000\r\n\r\n"] + [b"x"] * 1000, 0.1)
        start = time.monotonic()
        try:
            with self.assertRaises(TimeoutError):
                peer.http_request(server.address, "GET", "/x", {}, None, 1)
        finally:
            server.close()
        self.assertLess(time.monotonic() - start, 3)

    def test_slow_headers_end_at_the_deadline(self):
        server = Server([bytes([c]) for c in b"HTTP/1.1 200 OK\r\nX-Slow: " + b"y" * 1000], 0.1)
        start = time.monotonic()
        try:
            with self.assertRaises(TimeoutError):
                peer.http_request(server.address, "GET", "/x", {}, None, 1)
        finally:
            server.close()
        self.assertLess(time.monotonic() - start, 3)

    def test_an_answer_parsed_after_the_deadline_is_a_timeout(self):
        server = Server([b"HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok"], 0.01)
        clock, makefile = peer.time, peer._Received.makefile
        late = {"by": 0.0}

        def slow_makefile(received, *args, **kwargs):
            late["by"] = 10.0  # parsing starts after the deadline
            return makefile(received, *args, **kwargs)
        peer.time = types.SimpleNamespace(monotonic=lambda: clock.monotonic() + late["by"])
        peer._Received.makefile = slow_makefile
        try:
            with self.assertRaises(TimeoutError):
                peer.http_request(server.address, "GET", "/x", {}, None, 5)
        finally:
            peer.time, peer._Received.makefile = clock, makefile
            server.close()

    def test_rest_answers_none_for_a_slow_stream(self):
        server = Server([b"HTTP/1.1 200 OK\r\nContent-Length: 1000\r\n\r\n"] + [b"x"] * 1000, 0.1)
        p = peer.Peer("unused", "/nonexistent", "127.0.0.1", "127.0.0.1", "/nonexistent/log")
        p.gui = server.address
        start = time.monotonic()
        try:
            self.assertIsNone(p.rest("GET", "/rest/system/ping", timeout=1))
        finally:
            server.close()
        self.assertLess(time.monotonic() - start, 3)

    def test_an_error_status_is_no_answer(self):
        server = Server([b"HTTP/1.1 404 Not Found\r\nContent-Length: 2\r\n\r\nno"], 0.01)
        p = peer.Peer("unused", "/nonexistent", "127.0.0.1", "127.0.0.1", "/nonexistent/log")
        p.gui = server.address
        try:
            self.assertIsNone(p.rest("GET", "/rest/x", timeout=10))
        finally:
            server.close()

    def test_ping_retries_transport_and_truncated_body_as_unknown(self):
        fragment = "private-response-fragment"
        server = Server([f"HTTP/1.1 200 OK\r\nContent-Length: 42\r\n\r\n{fragment}".encode()], 0.01)
        self.addCleanup(server.close)
        p = peer.Peer("unused", "/nonexistent", "127.0.0.1", "127.0.0.1", "/nonexistent/log")
        p.gui = server.address
        p.process = mock.Mock(**{"poll.return_value": None})
        request = peer.http_request
        attempts = iter([mock.Mock(side_effect=TimeoutError), request,
                         mock.Mock(return_value=(200, b"{}")),
                         mock.Mock(return_value=(200, b'{"ping":"pong"}'))])
        with tempfile.TemporaryDirectory() as directory:
            w = waits.Waits(os.path.join(directory, "waits.jsonl"), scale=1)
            with (mock.patch.object(peer, "http_request", side_effect=lambda *args: next(attempts)(*args)),
                  mock.patch.object(waits.time, "sleep")):
                self.assertEqual("true", w.wait(10, "peer responds", p.up))
            with open(w.log_path, encoding="utf-8") as f:
                record = json.load(f)
            self.assertEqual((4, 3), (record["polls"], record["unknown"]))
            first, second, third = [poll["failures"][0]["reason"] for poll in record["unknown_observations"]]
            self.assertIn("timed out", first)
            self.assertEqual("malformed HTTP response (IncompleteRead)", second)
            self.assertEqual("expected pong in the peer ping response", third)
            self.assertNotIn(fragment, waits.summary(w.log_path))

    def test_refused_connection_is_observed_only_during_live_peer_startup(self):
        p = peer.Peer("unused", "/nonexistent", "127.0.0.1", "127.0.0.1", "/nonexistent/log")
        p.process = mock.Mock(**{"poll.return_value": None})
        with mock.patch.object(peer, "http_request", side_effect=ConnectionRefusedError):
            self.assertEqual((False, "peer is not listening yet"), p.up())
            self.assertIsNone(p.status("folder"))
            p.process.poll.side_effect = [None, 42]
            with self.assertRaisesRegex(peer.PeerExited, "exited during startup with code 42"):
                p.up()


if __name__ == "__main__":
    unittest.main()
