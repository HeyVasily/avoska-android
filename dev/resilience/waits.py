"""Waits on observed state, and bounded subprocess calls.

An observer answers one question about the system: True when the condition holds, False when it
does not, None when it could not observe (unknown). A wait asks once a second until the observer
holds or the scaled timeout has passed; unknown is retried like False. While a wait runs, every
subprocess and peer HTTP call gets at most the wait's remaining time (`budget`), none starts after
the deadline, and an answer that comes after the deadline counts as a timeout. This is the only module
that sleeps, and every subprocess call of the suite goes through `run` with a timeout
(docs/verification.md, "Resilience suite"). Every wait appends a line to waits.jsonl in the format
of the end-to-end test.
"""

import json
import os
import subprocess
import time

DEFAULT_TIMEOUT = 60
_deadlines = []  # the deadlines (monotonic) of the waits that run now


class Timeout(Exception):
    """A wait ran out of time; the message names it and its last observation."""


class Waits:
    def __init__(self, log_path, scale=None):
        self.log_path = log_path
        self.scale = float(scale if scale is not None else os.environ.get("E2E_TIMEOUT_SCALE", "1"))
        if self.scale <= 0:
            raise ValueError("E2E_TIMEOUT_SCALE must be a positive number")

    def until(self, limit, what, observer):
        """Polls `observer` (returning a bool or None, optionally with a detail: (answer, detail))
        until it holds. Returns (True, detail) or (False, last observation) on timeout."""
        start = time.monotonic()
        deadline = start + limit * self.scale
        polls = unknown = 0
        _deadlines.append(deadline)
        try:
            while True:
                polls += 1
                answer = observer()
                detail = ""
                if isinstance(answer, tuple):
                    answer, detail = answer
                now = time.monotonic()
                if now > deadline:
                    if answer is True:
                        answer, detail = False, f"held only after the deadline: {detail}"
                    break
                if answer is True:
                    break
                if answer is None:
                    unknown += 1
                time.sleep(min(1.0, max(0.0, deadline - now)))
        finally:
            _deadlines.pop()
        ok = answer is True
        with open(self.log_path, "a", encoding="utf-8") as f:
            f.write(json.dumps({
                "what": what, "limit_s": limit, "scaled_limit_s": round(limit * self.scale, 3),
                "elapsed_s": round(now - start, 3), "polls": polls, "unknown": unknown,
                "result": "ok" if ok else "timeout",
            }) + "\n")
        state = "true" if ok else ("unknown" if answer is None else "false")
        return ok, f"{state}: {detail}" if detail else state

    def wait(self, limit, what, observer):
        """`until`, raising Timeout when it runs out."""
        ok, last = self.until(limit, what, observer)
        if not ok:
            raise Timeout(f"timed out after {limit} s (scale {self.scale:g}) waiting for: {what}; last observation: {last}")
        return last


def budget(limit):
    """The time a blocking call may take: `limit`, cut to the remaining time of the waits that run
    now, or None when one of them has run out (the call must not start)."""
    if not _deadlines:
        return limit
    left = min(_deadlines) - time.monotonic()
    return min(limit, left) if left > 0 else None


def run(args, timeout=DEFAULT_TIMEOUT, stdin=None, binary=False):
    """Runs a command with a wall-clock timeout. Returns (returncode, stdout); a timeout or a
    missing program gives returncode None, which observers read as unknown."""
    timeout = budget(timeout)
    if timeout is None:
        return None, b"" if binary else ""
    try:
        p = subprocess.run(args, input=stdin, capture_output=True, timeout=timeout, check=False)
    except (subprocess.TimeoutExpired, OSError):
        return None, b"" if binary else ""
    out = p.stdout if binary else p.stdout.decode("utf-8", "replace")
    return p.returncode, out


def start(args, stdout, env=None):
    """Starts a process that runs until `stop` ends it (the logcat stream, the peer)."""
    return subprocess.Popen(args, stdout=stdout, stderr=subprocess.STDOUT, env=env)


def stop(process, timeout=15):
    """Ends a process from `start` within the timeout: terminate, then kill."""
    if process is None or process.poll() is not None:
        return
    process.terminate()
    try:
        process.wait(timeout=timeout)
    except subprocess.TimeoutExpired:
        process.kill()
        process.wait(timeout=timeout)


def summary(log_path):
    """The waits that used most of their timeout, as the end-to-end test's waits-summary.txt."""
    if not os.path.exists(log_path):
        return "no waits\n"
    waits = [json.loads(line) for line in open(log_path, encoding="utf-8") if line.strip()]
    for w in waits:
        w["used"] = w["elapsed_s"] / w["scaled_limit_s"] if w["scaled_limit_s"] else 1
    done = [w for w in waits if w["result"] == "ok"]
    tight = [w for w in done if w["used"] > 0.5]
    lines = [
        f"{len(waits)} waits, {len(waits) - len(done)} timed out, {len(tight)} used more than half of their timeout"
        f", {sum(w['unknown'] for w in waits)} unknown observations",
        "Most used (elapsed / timeout):",
    ]
    for w in sorted(waits, key=lambda w: -w["used"])[:10]:
        lines.append(f"  {w['used']:6.0%}  {w['elapsed_s']:7.1f} s / {w['scaled_limit_s']:5.0f} s  {w['result']:7}  {w['what']}")
    return "\n".join(lines) + "\n"
