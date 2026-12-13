"""The local discovery packet the harness sends for the peer."""

import hashlib
import struct
import unittest

from dev.e2e.run import device_id_bytes, local_announcement

# protocol.NewDeviceID of the bytes i*7 from the pinned Syncthing: the text of their SHA-256.
DEVICE_ID = "FX6WAKT-2EYFXUI-EUQL7JO-XVFZVTJ-2J53KWC-5MLTS4W-JZPGO4O-E24AWQ4"
RAW = hashlib.sha256(bytes(i * 7 for i in range(32))).digest()


def fields(message):
    """Decodes the length-delimited and varint fields of a protobuf message."""
    found, at = [], 0
    while at < len(message):
        tag = message[at]
        at += 1
        if tag & 7 == 2:
            size = message[at]
            found.append((tag >> 3, message[at + 1:at + 1 + size]))
            at += 1 + size
        else:
            value, shift = 0, 0
            while True:
                byte = message[at]
                at += 1
                value |= (byte & 0x7F) << shift
                shift += 7
                if byte < 0x80:
                    break
            found.append((tag >> 3, value))
    return found


class AnnouncementTest(unittest.TestCase):
    def test_device_id_bytes_drop_the_check_characters(self):
        self.assertEqual(RAW, device_id_bytes(DEVICE_ID))

    def test_packet_carries_the_magic_id_addresses_and_instance(self):
        addresses = ["tcp://10.0.2.2:22000", f"relay://10.0.2.2:22067/?id={DEVICE_ID}"]
        packet = local_announcement(DEVICE_ID, addresses, 1234567)
        self.assertEqual(0x2EA7D90B, struct.unpack(">I", packet[:4])[0])
        self.assertEqual([(1, RAW), (2, addresses[0].encode()), (2, addresses[1].encode()), (3, 1234567)],
                         fields(packet[4:]))


if __name__ == "__main__":
    unittest.main()
