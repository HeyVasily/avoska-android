"""Oracles for the private relay and discovery fixture."""

from pathlib import Path
import shlex
import sys
import tempfile
import unittest
from unittest.mock import Mock, patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

import device
import relay


class RelayTest(unittest.TestCase):
    def test_requires_a_connected_relay_and_checks_every_link(self):
        relayed = {"type": "relay-server"}
        direct = {"type": "tcp-server"}
        self.assertTrue(relay.all_relay(dict(connected=True, primary=relayed, secondary=[relayed])))
        self.assertFalse(relay.all_relay(dict(connected=True, primary=relayed, secondary=[direct])))
        self.assertFalse(relay.all_relay(dict(connected=True)))
        self.assertFalse(relay.all_relay(dict(connected=False, primary=relayed)))

    def test_the_discovery_announcement_uses_the_guest_alias_and_peer_identity(self):
        with tempfile.TemporaryDirectory() as output:
            fixture = relay.Servers(output, "10.0.2.2", Mock())
            fixture.relay_id = "fixture"
            allocated = (fixture.relay_port, fixture.status_port, fixture.discovery_port, int(fixture.peer_gui.split(":")[1]))
            self.assertEqual(len(set(allocated)), 4)
            peer = Mock(home="peer-home")
            address = fixture.phone_relay
            self.assertTrue(address.startswith("relay://10.0.2.2:"))
            self.assertTrue(fixture.host_relay.startswith("relay://127.0.0.1:"))
            with patch.object(fixture, "discover", return_value=(204, None)) as request:
                self.assertTrue(fixture.announce(peer))
                request.assert_called_once_with("POST", "/", {"addresses": [address]}, peer_home=peer.home)
            with patch.object(fixture, "discover", return_value=(200, {"addresses": [address]})):
                self.assertEqual(fixture.addresses("computer"), [address])

    def test_android_content_extras_preserve_the_private_service_urls(self):
        with patch.object(device, "shell", return_value="Result: Bundle[{ok=true}]") as shell:
            success, _ = device.command("privateNetworkServers", discovery="https://10.0.2.2:8043/?noannounce")
        self.assertTrue(success)
        self.assertIn(r"discovery:s:https\://10.0.2.2\:8043/?noannounce", shlex.split(shell.call_args.args[0]))
