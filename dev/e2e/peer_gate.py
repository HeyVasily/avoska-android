#!/usr/bin/env python3
"""Relay the peer's BEP stream, with a byte allowance for in-flight test steps."""

import argparse
import asyncio
from datetime import datetime, timezone
import itertools
from pathlib import Path
import socket


def log(message):
    """One line per connection event, in UTC, for lining up with the phone's and the peer's logs."""
    print(f"{datetime.now(timezone.utc).isoformat(timespec='milliseconds')} {message}", flush=True)


class Relay:
    def __init__(self, peer_port):
        self.peer_port = peer_port
        self.remaining = None
        self.can_send = asyncio.Event()
        self.connections = set()
        self.refusing = False
        self.ids = itertools.count(1)
        self.set_allowance(None)

    def set_allowance(self, allowance):
        self.remaining = allowance
        if allowance == 0:
            self.can_send.clear()
        else:
            self.can_send.set()

    async def pump(self, reader, writer, *, to_phone=False):
        while data := await reader.read(64 * 1024):
            while data:
                count = len(data)
                if to_phone:
                    await self.can_send.wait()
                    if self.remaining is not None:
                        count = min(count, self.remaining)
                        self.set_allowance(self.remaining - count)
                writer.write(data[:count])
                data = data[count:]
                await writer.drain()

    async def forward(self, phone_reader, phone_writer):
        number = next(self.ids)
        phone = phone_writer.get_extra_info("peername")
        if self.refusing:
            log(f"#{number} from {phone} refused")
            phone_writer.close()
            return
        connection = asyncio.current_task()
        self.connections.add(connection)
        peer_writer = None
        tasks = []
        ended = "cancelled"
        log(f"#{number} from {phone} open")
        try:
            try:
                peer_reader, peer_writer = await asyncio.open_connection("127.0.0.1", self.peer_port)
            except OSError as e:
                ended = f"peer unreachable: {e}"
                raise
            tasks = [
                asyncio.create_task(self.pump(phone_reader, peer_writer)),
                asyncio.create_task(self.pump(peer_reader, phone_writer, to_phone=True)),
            ]
            done, _ = await asyncio.wait(tasks, return_when=asyncio.FIRST_COMPLETED)
            ended = "phone closed first" if tasks[0] in done else "peer closed first"
        finally:
            log(f"#{number} closed: {ended}")
            for task in tasks:
                task.cancel()
            phone_writer.close()
            if peer_writer is not None:
                peer_writer.close()
            await asyncio.gather(*tasks, return_exceptions=True)
            self.connections.discard(connection)

    async def control(self, reader, writer):
        try:
            line = await asyncio.wait_for(reader.readline(), timeout=3)
            if line == b"open\n":
                self.refusing = False
                self.set_allowance(None)
            elif line in (b"disconnect\n", b"refuse\n"):
                # "refuse" also turns new connections away until "open".
                self.refusing = line == b"refuse\n"
                # A blocked pump can have peer data buffered ahead of EOF. Propagate
                # the peer pause to the phone without releasing those bytes.
                connections = tuple(self.connections)
                for connection in connections:
                    connection.cancel()
                await asyncio.gather(*connections, return_exceptions=True)
            elif line.rstrip(b"\n").isdigit():
                self.set_allowance(int(line))
            else:
                return
            writer.write(b"ok\n")
            await writer.drain()
        finally:
            writer.close()


async def serve(host, peer_port, ready):
    relay = Relay(peer_port)
    async with await asyncio.start_server(relay.forward, host, 0) as data:
        async with await asyncio.start_server(relay.control, "127.0.0.1", 0) as control:
            data_port = data.sockets[0].getsockname()[1]
            control_port = control.sockets[0].getsockname()[1]
            pending = ready.with_suffix(".tmp")
            pending.write_text(f"{data_port} {control_port}\n")
            pending.replace(ready)
            await asyncio.Future()


def set_allowance(port, allowance):
    with socket.create_connection(("127.0.0.1", port), timeout=3) as connection:
        connection.sendall(f"{allowance}\n".encode())
        with connection.makefile("rb") as response:
            if response.readline() != b"ok\n":
                raise SystemExit("peer gate rejected the allowance")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    server = commands.add_parser("serve")
    server.add_argument("host")
    server.add_argument("peer_port", type=int)
    server.add_argument("ready", type=Path)
    control = commands.add_parser("set")
    control.add_argument("port", type=int)
    control.add_argument("allowance")
    args = parser.parse_args()
    if args.command == "serve":
        asyncio.run(serve(args.host, args.peer_port, args.ready))
    else:
        set_allowance(args.port, args.allowance)


if __name__ == "__main__":
    main()
