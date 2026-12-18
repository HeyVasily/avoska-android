"""Large peer fixtures and their device assertions."""

import base64
import hashlib
import json
from pathlib import Path
import re
import runpy
import shlex
import struct
import sys
from types import SimpleNamespace
from urllib.parse import unquote

import device
import waits

VLC = "org.videolan.vlc"

INDEX_COUNT = 100_000
GAP = 1 << 32
INDEX_TARGET = "zz-last.txt"
LARGE_TARGET = "Long offset.mkv"
# The cue just after the gap. VLC buffers about 3 s ahead of a seek, so a skip from at most 5 s
# into the video lands before it without reading across the gap.
GAP_CUE = 19_000
START_LIMIT = 5_000
ROOT = Path(__file__).resolve().parents[2]


def index_fixture(folder):
    for shard in range(100):
        directory = folder / f"shard-{shard:03}"
        directory.mkdir()
        for item in range(1000 - (shard == 99)):
            (directory / f"entry-{item:03}.txt").write_text(f"{shard:03}/{item:03}\n", encoding="ascii")
    (folder / INDEX_TARGET).write_bytes(b"the last of 100000 files\n")
    return folder / INDEX_TARGET


def uint(value, width=None):
    return value.to_bytes(width or max(1, (value.bit_length() + 7) // 8), "big")


def vint(value):
    width = next(n for n in range(1, 9) if value < (1 << (7 * n)) - 1)
    return uint(value | (1 << (7 * width)), width)


def element(tag, value):
    if isinstance(value, int):
        value = uint(value)
    elif isinstance(value, str):
        value = value.encode("ascii")
    return uint(tag) + vint(len(value)) + value


def matroska(path, frames, gap=GAP):
    """Write a seekable Motion JPEG track with a cue immediately after the gap at 19 seconds."""
    tags = (0x1549A966, 0x1654AE6B, 0x1C53BB6B, 0x1F43B675)
    groups = [(i * 10_000, 10, jpeg) for i, jpeg in enumerate(frames)]
    groups[1:2] = [(10_000, GAP_CUE // 1000 - 10, frames[1]), (GAP_CUE, 20 - GAP_CUE // 1000, frames[1])]

    def seek_head(offsets):
        return element(0x114D9B74, b"".join(
            element(0x4DBB, element(0x53AB, uint(tag)) + element(0x53AC, uint(position, 8)))
            for tag, position in zip(tags, offsets)
        ))

    def cues(offsets):
        return element(tags[2], b"".join(
            element(0xBB, element(0xB3, start) +
                    element(0xB7, element(0xF7, 1) + element(0xF1, uint(position, 8))))
            for (start, _, _), position in zip(groups, offsets)
        ))

    info = element(tags[0], element(0x2AD7B1, 1_000_000) + element(0x4489, struct.pack(">d", len(frames) * 10_000)) +
                   element(0x4D80, "Avoska fixture") + element(0x5741, "Avoska fixture"))
    video = element(0xE0, element(0xB0, 160) + element(0xBA, 90))
    tracks = element(tags[1], element(0xAE, element(0xD7, 1) + element(0x73C5, 1) +
                     element(0x83, 1) + element(0x86, "V_MJPEG") + element(0x23E383, 1_000_000_000) + video))
    clusters = [
        element(tags[3], element(0xE7, start) + b"".join(
            element(0xA3, struct.pack(">BhB", 0x81, second * 1000, 0x80) + jpeg) for second in range(seconds)
        ))
        for start, seconds, jpeg in groups
    ]
    metadata = [len(seek_head([0] * 4))]
    for content in (info, tracks, cues([0] * len(clusters))):
        metadata.append(metadata[-1] + len(content))
    position = metadata[-1]
    void = uint(0xEC) + vint(gap)
    offsets = []
    for i, cluster in enumerate(clusters):
        if groups[i][0] == GAP_CUE:
            position += len(void) + gap
        offsets.append(position)
        position += len(cluster)
    header = element(0x1A45DFA3, element(0x4286, 1) + element(0x42F7, 1) + element(0x42F2, 4) +
                     element(0x42F3, 8) + element(0x4282, "matroska") + element(0x4287, 4) + element(0x4285, 2))
    with path.open("wb") as stream:
        stream.write(header + uint(0x18538067) + vint(position))
        segment_start = stream.tell()
        stream.write(seek_head(metadata) + info + tracks + cues(offsets))
        for i, cluster in enumerate(clusters):
            if groups[i][0] == GAP_CUE:
                stream.write(void)
                stream.seek(gap, 1)
            assert stream.tell() == segment_start + offsets[i]
            stream.write(cluster)
    return [segment_start + offset for (start, _, _), offset in zip(groups, offsets) if start % 10_000 == 0]


def large_fixture(folder):
    palette = runpy.run_path(str(ROOT / "dev/e2e-clip.py"))["PALETTE"]
    frames = []
    for r, g, b in palette:
        rc, jpeg = waits.run(["convert", "-size", "160x90", f"xc:rgb({r},{g},{b})", "jpeg:-"], binary=True)
        if rc != 0:
            raise RuntimeError("ImageMagick could not encode a fixture frame")
        frames.append(jpeg)
    target = folder / LARGE_TARGET
    return target, matroska(target, frames)


def committed_blocks(folder_id, path):
    bitmap = device.part_name(folder_id, path).replace(".part", ".bitmap")
    cmd = f"find files/library -path 'files/library/.avoska-parts-*' -name {bitmap} -exec cat {{}} +"
    out = device.shell(device.app_shell(cmd))
    if out is None:
        return None
    if not out.strip():
        return 0
    return sum(byte.bit_count() for byte in base64.b64decode(json.loads(out)["Bits"], validate=True))


def published_size(folder_id, path):
    q = shlex.quote(f"files/library/{device.folder_dir_name(folder_id)}/{path}")
    out = device.shell(device.app_shell(f"if [ -f {q} ]; then stat -c %s {q}; else echo 0; fi"))
    return None if out is None or not out.strip().isdecimal() else int(out)


def publication(run, folder_id, target, reused, fail):
    path = target.name
    size = target.stat().st_size

    def published(snapshot):
        downloads = snapshot["downloads"]
        if not downloads["published"]:
            return False
        if not (downloads["published"] == 1 and downloads["last"] == path and
                downloads["reused"] >= reused and downloads["fetched"] > 0):
            fail("publication did not record one completed transfer with the expected reuse", downloads)
        return True

    run.wait(720, f"{path!r} is published", run.probe.holds(published))
    run.wait(40, "the transfer is idle", run.probe.holds(lambda d: d["transfer"]["phase"] == "IDLE"))
    with target.open("rb") as stream:
        expected = hashlib.file_digest(stream, "sha256").hexdigest()
    # Read the library and staging after publication, including the final on-device hash.
    inventory = {}

    def read_inventory():
        inventory["value"] = device.inventory(folder_id, timeout=180)
        return True if inventory["value"] is not None else None
    run.wait(190, "the completed transfer's library is readable", read_inventory, "HARNESS")
    observed = inventory["value"]
    if set(observed["files"]) != {path} or observed["staging"] or observed["other"]:
        fail("library contains an unexpected published or staged file", observed)
    if observed["files"][path] != {"size": size, "sha256": expected}:
        fail("published size or SHA-256 differs from the fixture", observed["files"][path])
    run.trace(op="scale_publication", path=path, size=size, sha256=expected, committed_before_kill=reused,
              downloads=run.probe.last["downloads"])


def resume(run, folder_id, target, fail):
    def partial():
        bits = committed_blocks(folder_id, target.name)
        size = published_size(folder_id, target.name)
        snapshot = run.probe.read()
        if None in (size, bits, snapshot):
            return None, "cannot observe staging, publication or the probe"
        if size:
            fail("completed before the interruption", size)
        return bits > 0 and snapshot["transfer"]["phase"] == "RUNNING", bits

    run.wait(90, "the large transfer has committed blocks without publication", partial)
    bits = committed_blocks(folder_id, target.name)
    if not bits:
        fail("the committed bitmap disappeared before the kill", bits)
    boot = run.probe.last["boot"]
    killed = run.kill()
    run.heal()
    if run.probe.last["boot"] == boot:
        fail("the large transfer did not restart in a fresh process", killed)
    run.trace(op="scale_kill", committed=bits, old_boot=boot, new_boot=run.probe.last["boot"], **killed)
    run.wait(90, "the replacement process resumes the interrupted Sync",
             run.probe.holds(lambda d: d["downloads"]["published"] > 0 or
                             (d["transfer"]["kind"], d["transfer"]["phase"]) == ("SYNC", "RUNNING")))
    return bits


def playback(run, target, offsets, fail):
    sys.path.insert(0, str(ROOT))
    from dev.e2e.device import Device, Failure
    from dev.e2e.ui import UI
    from dev.e2e.vlc import Playback

    out = Path(run.out) / "vlc"
    out.mkdir(exist_ok=True)
    android = Device(out)

    def wait(seconds, description, observer, *args):
        return run.wait(seconds, description, lambda: observer(*args))

    ui = UI(android, wait, run.log)
    player = Playback(SimpleNamespace(out=out, device=android, ui=ui, wait=wait, waits=run.w, log=run.log, check=run.log,
                                      transfer_screenshot=lambda name: None))

    def open_video():
        player.open_through_player(target.name)
        run.wait(120, "VLC opens the large video from Avoska's content URI", player.vlc_playing)
        activities = android.dump("dumpsys activity activities") or ""
        if f"content://{device.PKG}.files/" not in activities or target.name not in unquote(activities):
            fail("VLC did not receive the large video's content URI", target.name)

    try:
        # Match the end-to-end guest setup before VLC enters full-screen playback.
        run.setting("secure", "immersive_mode_confirmations", "confirmed")
        player.prepare(run.args.vlc)
        run.open_app()
        open_video()
        player.dismiss_first_run()
        ui.key("BACK")
        run.wait(30, "Back returns from VLC to Avoska", device.app_on_top)
        open_video()
        run.wait(10, "VLC shows the first pre-gap color", lambda: player.frame_index() and player.frame == 0)
        initial, start = player.frame, player.frame_from

        def near_start():
            position = vlc_position(android)
            return None if position is None else (position <= START_LIMIT, f"position {position} ms")

        # A later start lets the first skip buffer across the gap, and VLC then stalls on it.
        run.wait(5, f"VLC is at most {START_LIMIT} ms into the video before the skips", near_start, "HARNESS")
        # The second skip lands after the cue past the gap.
        for _ in range(3):
            ui.key("MEDIA_FAST_FORWARD")

        def after_seek():
            beyond_playback = player.seeked_past(initial, start)
            # Three skips of 10 s from at most 5 s in, plus the time since, reach frame 3 at most;
            # a later frame is a misread.
            possible = player.frame <= 4 + int((player.frame_at - start) // 10)
            return beyond_playback and 2 <= player.frame and possible, f"frame {player.frame}, initial {initial}"

        run.wait(8, "VLC seeks to a post-gap frame faster than ordinary playback could reach it", after_seek)
        if not offsets[initial] < GAP < offsets[player.frame]:
            fail("the observed frames do not straddle the 4 GiB offset", [initial, player.frame])
        run.trace(op="scale_vlc_seek", frames=[initial, player.frame],
                  offsets=[offsets[initial], offsets[player.frame]], seconds=player.frame_at - start)
    except Failure as e:
        fail("VLC could not play the large video", str(e))


def vlc_position(android):
    """VLC's playback position in milliseconds from its media session, or None."""
    out = android.dump("cat /proc/uptime && dumpsys media_session")
    if out is None:
        return None
    uptime = re.match(r"(\d+\.\d+) ", out)
    vlc = False
    for line in out.splitlines()[1:]:
        if "package=" in line:
            vlc = line.strip().split()[0] == f"package={VLC}"
        state = re.search(r"state=PlaybackState \{state=(\w+)\(\d+\), position=(-?\d+), .*?speed=([\d.]+), "
                          r"updated=(\d+),", line) if vlc else None
        if state and uptime:
            # updated is elapsedRealtime, which /proc/uptime reads as well.
            moving = float(state[3]) if state[1] == "PLAYING" else 0
            return int(state[2]) + int((float(uptime[1]) * 1000 - int(state[4])) * moving)
    return None


def api37_fixture(folder):
    target = folder / "Local network recovery.bin"
    chunk = hashlib.shake_256(b"API 37 local network recovery").digest(1024 * 1024)
    with target.open("wb") as stream:
        for _ in range(48):
            stream.write(chunk)
    return target


def api37_permission(run, fail):
    operation = "ACCESS_LOCAL_NETWORK"
    package = device.PKG

    def change(mode):
        run.device_command(f"cmd appops set --uid {package} {operation} {mode}")
        run.wait(15, f"Android reports local network AppOp {mode}",
                 lambda: run.equals(device.field(f"cmd appops get --uid {package} {operation}",
                                                 r"(?m)ACCESS_LOCAL_NETWORK: ([a-z]+)"), mode), "HARNESS")

    if run.api != "37":
        fail("the permission profile requires the Android API 37 image", run.api)
    try:
        change("ignore")
        run.kill()

        def denied():
            status, details = device.phone_json("/rest/system/status")
            link, link_details = run.peer.connected_since(run.phone_id, 0)
            if status is None or link is None:
                return None, f"{details}; {link_details}"
            dial = status.get("lastDialStatus", {}).get(run.peer.address, {})
            error = str(dial.get("error", "")).lower()
            # Android drops restricted TCP packets, which can time out instead of returning EPERM.
            # The peer was connected before changing the AppOp and must reconnect after restoring it.
            blocked = any(word in error for word in ("not permitted", "permission denied", "i/o timeout"))
            return not link and blocked, f"dial={dial}, peer={link_details}"

        evidence = run.wait(90, "the engine's fresh direct dial is denied by the local network gate", denied)
        run.trace(op="local_network_denied", app_op="ignore", dial=evidence)
    finally:
        change("allow")
    run.kill()
    run.heal()
    run.trace(op="local_network_restored", app_op="allow")
