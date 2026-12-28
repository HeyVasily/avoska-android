#!/usr/bin/env python3
"""Crash check over one interval of the device's crash buffer.

`mark MARKER` starts an interval: it writes MARKER into the crash buffer itself, as the shell user
may (toybox `log` writes only to the main buffer, so the entry goes to logd's socket directly),
and confirms it with a whole read of that buffer, all within one time budget (CRASH_MARK_SECONDS,
default 60). `check DUMP MARKER PACKAGE` reads a whole dump of the buffer in epoch format
(`adb logcat -d -b crash -v epoch`): lines after the marker entry belong to the interval. The
marker entry is a line whose priority is I, tag exactly AvoskaCrashCheck and message exactly
MARKER. Without it the buffer was cleared or rotated: the check cannot tell a clean run from a lost
crash, so it fails.

Usage: crash-coverage.py mark MARKER
       crash-coverage.py check DUMP MARKER PACKAGE
Exit status of check: 0 no crash of PACKAGE in the interval, 1 a crash (its lines are printed),
2 no coverage (the marker is missing). Exit status 3: usage, read or adb error.
"""
import os
import re
import struct
import subprocess
import sys
import time

TAG = "AvoskaCrashCheck"
LOG_ID_CRASH = 4
ANDROID_LOG_INFO = 4
ATTEMPTS = 5
# One budget for marking: every adb call gets at most what is left of it.
MARK_SECONDS = float(os.environ.get("CRASH_MARK_SECONDS", "60"))
# A line of `logcat -v epoch`: seconds, pid, tid, priority, tag (padded), message.
EPOCH_LINE = re.compile(r"^\s*\d+\.\d+\s+\d+\s+\d+\s+([VDIWEFS]) (.+?)\s*: (.*)$")
DUMP = ["adb", "logcat", "-d", "-b", "crash", "-v", "epoch"]


def packet(marker, now):
    """A logd socket datagram (liblog's android_log_header_t, then priority, tag and message)."""
    return (struct.pack("<BHII", LOG_ID_CRASH, 1, int(now), int(now % 1 * 1e9))
            + bytes([ANDROID_LOG_INFO]) + TAG.encode() + b"\0" + marker.encode() + b"\0")


def is_marker(line, marker):
    """The line is the marker entry itself: priority I, tag exactly TAG, message exactly marker."""
    m = EPOCH_LINE.match(line.rstrip("\r\n"))
    return bool(m) and m.groups() == ("I", TAG, marker)


def mark(marker):
    """Writes the marker and confirms it in the crash buffer; retries a write that did not land,
    within MARK_SECONDS in all."""
    if not re.fullmatch(r"[A-Za-z0-9._-]+", marker):
        print(f"crash-coverage: unsafe marker {marker!r}", file=sys.stderr)
        return 3
    deadline = time.monotonic() + MARK_SECONDS
    write = read = "not tried"
    for attempt in range(ATTEMPTS):
        if attempt:
            time.sleep(min(1, max(0, deadline - time.monotonic())))
        escaped = "".join(f"\\{b:03o}" for b in packet(marker, time.time()))
        # toybox nc waits for an answer that a datagram socket never sends: the device's own
        # timeout ends it once the datagram is out (exit 124).
        try:
            left = deadline - time.monotonic()
            if left <= 0:
                break
            w = subprocess.run(["adb", "shell", f"printf '{escaped}' | timeout 2 nc -U -u -w 1 /dev/socket/logdw"],
                               capture_output=True, text=True, errors="replace", timeout=left, check=False)
            write = f"exit {w.returncode} {(w.stdout + w.stderr).strip()}".strip()
            left = deadline - time.monotonic()
            if left <= 0:
                break
            dump = subprocess.run(DUMP, capture_output=True, text=True, errors="replace", timeout=left, check=False)
        except subprocess.TimeoutExpired as e:
            read = f"out of time in {' '.join(e.cmd)}"
            break
        if dump.returncode != 0:
            read = f"logcat -d -b crash failed: {dump.stderr.strip()}"
            continue
        if any(is_marker(l, marker) for l in dump.stdout.splitlines()):
            return 0
        read = "the marker is not in the crash buffer"
    print(f"crash-coverage: could not mark the crash buffer with {marker} within {MARK_SECONDS:g}s: "
          f"last write: {write}; last read: {read}", file=sys.stderr)
    return 3


def check(lines, marker, package):
    """(status, lines of the package's crashes after the last marker entry)."""
    start = None
    for i, line in enumerate(lines):
        if is_marker(line, marker):
            start = i
    if start is None:
        return 2, []
    # Every crash names its process: PACKAGE or PACKAGE:name, but not another package PACKAGE.name.
    process = re.compile(rf"(?<![\w.]){re.escape(package)}(?!\.?\w)")
    interval = [l.rstrip("\r\n") for l in lines[start + 1:]]
    if not any(process.search(l) for l in interval):
        return 0, []
    return 1, [l for l in interval if package in l]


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
