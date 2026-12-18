"""Colour-coded test clip for the end-to-end VLC stage, and frame checks on raw screenshots.

  python3 -I dev/e2e-clip.py make DIR        writes DIR/Colour clip.avi and DIR/Colour clip.srt
  python3 -I dev/e2e-clip.py index RAW       prints the palette index shown around mid-screen, or -1
  python3 -I dev/e2e-clip.py subtitle RAW    prints the near-white pixels in the video's lower third

The clip is an uncompressed AVI at 1 frame per second, 120 s long: twelve solid colours of
10 s each, none near white. RAW is `adb exec-out screencap` output without -p (RGBA_8888).
"""
import os
import struct
import sys

WIDTH, HEIGHT, SECONDS, SPAN = 160, 90, 120, 10
NAME = "Colour clip"
PALETTE = [
    (230, 0, 0), (0, 170, 0), (0, 0, 230), (220, 220, 0), (0, 190, 190), (200, 0, 200),
    (255, 130, 0), (120, 0, 255), (0, 90, 0), (0, 0, 110), (120, 0, 0), (0, 110, 110),
]
MATCH = 70  # largest distance from a palette colour that still counts as that colour


def chunk(fourcc, data):
    pad = b"\0" if len(data) % 2 else b""
    return fourcc + struct.pack("<I", len(data)) + data + pad


def riff_list(kind, fourcc, payload):
    return kind + struct.pack("<I", len(payload) + 4) + fourcc + payload


def make(directory):
    os.makedirs(directory, exist_ok=True)
    row = WIDTH * 3  # 480, already a multiple of 4
    size = row * HEIGHT
    frames = [bytes(PALETTE[(s // SPAN) % len(PALETTE)][::-1]) * (WIDTH * HEIGHT) for s in range(SECONDS)]
    avih = struct.pack("<10I4I", 1_000_000, size, 0, 0x10, SECONDS, 0, 1, size, WIDTH, HEIGHT, 0, 0, 0, 0)
    strh = b"vids" + b"DIB " + struct.pack("<IHHIIIIIIiI4h", 0, 0, 0, 0, 1, 1, 0, SECONDS, size, -1, 0, 0, 0, WIDTH, HEIGHT)
    strf = struct.pack("<IiiHHIIiiII", 40, WIDTH, HEIGHT, 1, 24, 0, size, 0, 0, 0, 0)
    hdrl = riff_list(b"LIST", b"hdrl", chunk(b"avih", avih) + riff_list(b"LIST", b"strl", chunk(b"strh", strh) + chunk(b"strf", strf)))
    movi_data = b""
    index = b""
    for frame in frames:
        offset = 4 + len(movi_data)  # from the 'movi' fourcc
        movi_data += chunk(b"00db", frame)
        index += b"00db" + struct.pack("<III", 0x10, offset, len(frame))
    body = b"AVI " + hdrl + riff_list(b"LIST", b"movi", movi_data) + chunk(b"idx1", index)
    with open(os.path.join(directory, NAME + ".avi"), "wb") as f:
        f.write(b"RIFF" + struct.pack("<I", len(body)) + body)
    with open(os.path.join(directory, NAME + ".srt"), "w", encoding="utf-8") as f:
        f.write("1\n00:00:00,000 --> 00:02:00,000\nAVOSKA SUBTITLE TEST\n")


def load(path):
    with open(path, "rb") as f:
        data = f.read()
    header_size = 16  # The supported Android devices write width, height, format and dataspace.
    if len(data) < header_size:
        sys.exit(f"{path}: incomplete screencap header")
    width, height, pixel_format, _ = struct.unpack_from("<4I", data)
    if not width or not height or pixel_format not in (1, 2) or len(data) != header_size + width * height * 4:
        sys.exit(f"{path}: {len(data)} bytes is not a {width}x{height} screencap")
    return width, height, data[header_size:]


def pixel(frame, x, y):
    width, _, px = frame
    i = (y * width + x) * 4
    return px[i], px[i + 1], px[i + 2]


def palette_index(rgb):
    best = min(range(len(PALETTE)), key=lambda i: sum((a - b) ** 2 for a, b in zip(rgb, PALETTE[i])))
    distance = sum((a - b) ** 2 for a, b in zip(rgb, PALETTE[best])) ** 0.5
    return best if distance <= MATCH else -1


def index(path):
    frame = load(path)
    width, height, _ = frame
    # Off the centre, where VLC draws its loading cone: four points on the middle row near the
    # sides and one above the centre, inside a 16:9 picture in either orientation.
    above = height // 2 - min(height, width * 9 // 16) // 3
    points = [(width * k // 10, height // 2) for k in (1, 2, 8, 9)] + [(width // 2, above)]
    votes = [palette_index(pixel(frame, x, y)) for x, y in points]
    best = max(set(votes), key=votes.count)
    return best if best >= 0 and votes.count(best) >= 4 else -1


def subtitle(path):
    frame = load(path)
    width, height, _ = frame
    x = width * 3 // 10
    rows = [y for y in range(height) if palette_index(pixel(frame, x, y)) >= 0]
    if not rows:
        return 0
    top, bottom = min(rows), max(rows)
    start = bottom - (bottom - top) // 3
    return sum(
        1 for y in range(start, bottom + 1) for x in range(0, width, 2)
        if min(pixel(frame, x, y)) >= 215
    )


if __name__ == "__main__":
    command, target = sys.argv[1], sys.argv[2]
    if command == "make":
        make(target)
    elif command == "index":
        print(index(target))
    elif command == "subtitle":
        print(subtitle(target))
    else:
        sys.exit(f"unknown command {command}")
