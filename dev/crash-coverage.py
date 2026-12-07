#!/usr/bin/env python3
"""Crash check over one interval of the device's crash buffer.

`mark MARKER` starts an interval: it writes MARKER into the crash buffer itself, as the shell user
may (toybox `log` writes only to the main buffer, so the entry goes to logd's socket directly),
and confirms it with a whole read of that buffer. `check DUMP MARKER PACKAGE` reads a whole dump
of the buffer (`adb logcat -d -b crash`): lines after the marker belong to the interval. Without
the marker the buffer was cleared or rotated: the check cannot tell a clean run from a lost
crash, so it fails.

Usage: crash-coverage.py mark MARKER
       crash-coverage.py check DUMP MARKER PACKAGE
Exit status of check: 0 no crash of PACKAGE in the interval, 1 a crash (its lines are printed),
2 no coverage (the marker is missing). Exit status 3: usage, read or adb error.
"""
import re
import struct
import subprocess
import sys
import time

TAG = "AvoskaCrashCheck"
LOG_ID_CRASH = 4
ANDROID_LOG_INFO = 4
ATTEMPTS = 5


def packet(marker, now):
    """A logd socket datagram (liblog's android_log_header_t, then priority, tag and message)."""
    return (struct.pack("<BHII", LOG_ID_CRASH, 1, int(now), int(now % 1 * 1e9))
            + bytes([ANDROID_LOG_INFO]) + TAG.encode() + b"\0" + marker.encode() + b"\0")


def has_marker(lines, marker):
    return any(f" {TAG}" in l and l.rstrip("\r\n").endswith(f": {marker}") for l in lines)


def mark(marker):
    """Writes the marker and confirms it in the crash buffer; retries a write that did not land."""
    if not re.fullmatch(r"[A-Za-z0-9._-]+", marker):
        print(f"crash-coverage: unsafe marker {marker!r}", file=sys.stderr)
        return 3
    error = ""
    for _ in range(ATTEMPTS):
        escaped = "".join(f"\\{b:03o}" for b in packet(marker, time.time()))
        # toybox nc waits for an answer that a datagram socket never sends: the device's own
        # timeout ends it once the datagram is out.
        try:
            subprocess.run(["adb", "shell", f"printf '{escaped}' | timeout 2 nc -U -u -w 1 /dev/socket/logdw"],
                           capture_output=True, timeout=20, check=False)
            dump = subprocess.run(["adb", "logcat", "-d", "-b", "crash", "-v", "epoch"],
                                  capture_output=True, text=True, errors="replace", timeout=30, check=False)
        except subprocess.TimeoutExpired as e:
            error = f"timed out: {e.cmd}"
            continue
        if dump.returncode != 0:
            error = f"logcat -d -b crash failed: {dump.stderr.strip()}"
            continue
        if has_marker(dump.stdout.splitlines(), marker):
            return 0
        error = "the marker is not in the crash buffer"
        time.sleep(1)
    print(f"crash-coverage: could not mark the crash buffer with {marker}: {error}", file=sys.stderr)
    return 3


def check(lines, marker, package):
    """(status, lines of the package's crashes after the marker)."""
    start = None
    for i, line in enumerate(lines):
        text = line.rstrip("\r\n")
        if f" {TAG}" in text and text.endswith(f": {marker}"):
            start = i
    if start is None:
        return 2, []
    crashes = [l.rstrip("\r\n") for l in lines[start + 1:] if package in l]
    return (1 if crashes else 0), crashes


USAGE = "usage: crash-coverage.py mark MARKER | check DUMP MARKER PACKAGE"


def main(argv):
    if len(argv) == 3 and argv[1] == "mark":
        return mark(argv[2])
    if len(argv) != 5 or argv[1] != "check" or not argv[3] or not argv[4]:
        print(USAGE, file=sys.stderr)
        return 3
    argv = argv[1:]
    try:
        with open(argv[1], encoding="utf-8", errors="replace") as f:
            lines = f.readlines()
    except OSError as e:
        print(f"crash-coverage: {e}", file=sys.stderr)
        return 3
    status, crashes = check(lines, argv[2], argv[3])
    if status == 2:
        print(f"crash-coverage: the crash buffer lacks the interval marker {argv[2]}: it was cleared or "
              "rotated, or the marker never reached it, so a crash could be lost", file=sys.stderr)
    for line in crashes:
        print(line)
    return status


if __name__ == "__main__":
    sys.exit(main(sys.argv))
