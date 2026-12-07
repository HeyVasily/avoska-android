"""Host tests for the peer relay with a loopback stand-in for Syncthing."""

import asyncio
import unittest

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


if __name__ == "__main__":
    unittest.main()
