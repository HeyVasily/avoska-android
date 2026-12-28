"""Host tests for the peer relay with a loopback stand-in for Syncthing."""

import asyncio
import unittest
from unittest.mock import patch

from dev.e2e.peer_gate import Relay


class RelayTest(unittest.IsolatedAsyncioTestCase):
    async def test_byte_allowance_holds_the_reply_until_release(self):
        requests = asyncio.Queue()

        async def peer(reader, writer):
            try:
                await requests.put(await reader.readexactly(4))
                writer.write(b"abcdefgh")
                await writer.drain()
                await requests.put(await reader.readexactly(4))
                await reader.read()
            finally:
                writer.close()
                await writer.wait_closed()

        async with await asyncio.start_server(peer, "127.0.0.1", 0) as backend:
            relay = Relay(backend.sockets[0].getsockname()[1])
            relay.set_allowance(3)
            async with await asyncio.start_server(relay.forward, "127.0.0.1", 0) as server:
                reader, writer = await asyncio.open_connection("127.0.0.1", server.sockets[0].getsockname()[1])
                try:
                    writer.write(b"ping")
                    await writer.drain()
                    self.assertEqual(await asyncio.wait_for(requests.get(), 3), b"ping")
                    self.assertEqual(await asyncio.wait_for(reader.readexactly(3), 3), b"abc")
                    writer.write(b"pong")
                    await writer.drain()
                    self.assertEqual(await asyncio.wait_for(requests.get(), 3), b"pong")
                    with self.assertRaises(TimeoutError):
                        await asyncio.wait_for(reader.read(1), 0.1)
                    relay.set_allowance(2)
                    self.assertEqual(await asyncio.wait_for(reader.readexactly(2), 3), b"de")
                    self.assertEqual(relay.remaining, 0)
                    relay.set_allowance(None)
                    self.assertEqual(await asyncio.wait_for(reader.readexactly(3), 3), b"fgh")
                finally:
                    writer.close()
                    await writer.wait_closed()

    async def test_disconnect_completes_while_peer_eof_is_behind_held_bytes(self):
        async def peer(reader, writer):
            writer.write(b"abcdefgh")
            await writer.drain()
            writer.close()
            await writer.wait_closed()

        async with await asyncio.start_server(peer, "127.0.0.1", 0) as backend:
            relay = Relay(backend.sockets[0].getsockname()[1])
            relay.set_allowance(3)
            async with (await asyncio.start_server(relay.forward, "127.0.0.1", 0) as data,
                        await asyncio.start_server(relay.control, "127.0.0.1", 0) as control):
                reader, writer = await asyncio.open_connection("127.0.0.1", data.sockets[0].getsockname()[1])
                control_reader, control_writer = await asyncio.open_connection(
                    "127.0.0.1", control.sockets[0].getsockname()[1]
                )
                try:
                    self.assertEqual(await asyncio.wait_for(reader.readexactly(3), 3), b"abc")
                    control_writer.write(b"disconnect\n")
                    await control_writer.drain()
                    self.assertEqual(await asyncio.wait_for(control_reader.readline(), 3), b"ok\n")
                    self.assertEqual(await asyncio.wait_for(reader.read(), 3), b"")
                    self.assertEqual(relay.remaining, 0)
                finally:
                    control_writer.close()
                    writer.close()
                    await control_writer.wait_closed()
                    await writer.wait_closed()

    async def test_refuse_turns_new_connections_away_until_open(self):
        async def peer(reader, writer):
            writer.write(b"hello")
            await writer.drain()
            await reader.read()
            writer.close()

        async def command(port, line):
            control_reader, control_writer = await asyncio.open_connection("127.0.0.1", port)
            control_writer.write(line)
            await control_writer.drain()
            self.assertEqual(await asyncio.wait_for(control_reader.readline(), 3), b"ok\n")
            control_writer.close()
            await control_writer.wait_closed()

        async with await asyncio.start_server(peer, "127.0.0.1", 0) as backend:
            relay = Relay(backend.sockets[0].getsockname()[1])
            async with (await asyncio.start_server(relay.forward, "127.0.0.1", 0) as data,
                        await asyncio.start_server(relay.control, "127.0.0.1", 0) as control):
                data_port = data.sockets[0].getsockname()[1]
                control_port = control.sockets[0].getsockname()[1]
                await command(control_port, b"refuse\n")
                reader, writer = await asyncio.open_connection("127.0.0.1", data_port)
                self.assertEqual(await asyncio.wait_for(reader.read(), 3), b"")
                writer.close()
                await command(control_port, b"open\n")
                reader, writer = await asyncio.open_connection("127.0.0.1", data_port)
                try:
                    self.assertEqual(await asyncio.wait_for(reader.readexactly(5), 3), b"hello")
                finally:
                    writer.close()
                    await writer.wait_closed()

    async def test_the_log_says_which_side_ended_a_connection(self):
        async def peer(reader, writer):
            if await reader.read(4) == b"bye!":
                writer.close()
            else:
                await reader.read()
                writer.close()

        async with await asyncio.start_server(peer, "127.0.0.1", 0) as backend:
            relay = Relay(backend.sockets[0].getsockname()[1])
            async with await asyncio.start_server(relay.forward, "127.0.0.1", 0) as server:
                port = server.sockets[0].getsockname()[1]
                for message, ended in ((b"bye!", "peer closed first"), (b"stay", "phone closed first")):
                    with self.subTest(ended=ended), patch("dev.e2e.peer_gate.log") as log:
                        reader, writer = await asyncio.open_connection("127.0.0.1", port)
                        writer.write(message)
                        await writer.drain()
                        if ended == "phone closed first":
                            writer.close()
                        await asyncio.wait_for(reader.read(), 3)
                        writer.close()
                        for _ in range(100):
                            if not relay.connections:
                                break
                            await asyncio.sleep(0.01)
                        self.assertTrue(log.call_args.args[0].endswith(f"closed: {ended}"), log.call_args)


if __name__ == "__main__":
    unittest.main()
