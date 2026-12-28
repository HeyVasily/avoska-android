"""Waits on observed state, and bounded subprocess calls.

An observer answers one question about the system: True when the condition holds, False when it
does not, None when it could not observe (unknown). A wait asks once a second until the observer
holds or the scaled timeout has passed; unknown is retried like False. While a wait runs, every
subprocess and peer HTTP call gets at most the wait's remaining time (`budget`), none starts after
the deadline, and an answer that comes after the deadline counts as a timeout. This is the only module
that sleeps, and every subprocess call of the suite goes through `run` with a timeout
(docs/verification.md, "Resilience suite"). Every wait appends a line to waits.jsonl in the format
of the end-to-end test, with details of failed reads and changing snapshots.
"""

import json
import os
import shlex
import subprocess
import time

DEFAULT_TIMEOUT = 60
CHANGED = object()  # a successful set of reads that observed a changing snapshot
_deadlines = []  # the deadlines (monotonic) of the waits that run now
_polls = []  # each active poll's failures and subprocess stderr


def failure(command, reason, operation=""):
    """Record why a command or a check on its result could not answer this poll."""
    if _polls:
        failures, stderr = _polls[-1]
        error = {"command": shlex.join(command), "reason": f"{operation}: {reason}" if operation else reason}
        if excerpt := stderr.get(tuple(command)):
            error["stderr"] = excerpt
        failures.append(error)


def _remember_stderr(args, stderr):
    if _polls:
        excerpt = (stderr or b"")[:300].decode("utf-8", "replace")
        _polls[-1][1][tuple(args)] = " ".join(excerpt.split())


class Timeout(Exception):
    """A wait ran out of time; the message names it and its last observation."""


def timeout_description(limit, scale, what):
    return f"timed out after {limit} s (scale {scale:g}) waiting for: {what}"


class Waits:
    def __init__(self, log_path, scale=None):
        self.log_path = log_path
        self.scale = float(scale if scale is not None else os.environ.get("E2E_TIMEOUT_SCALE", "1"))
        if self.scale <= 0:
            raise ValueError("E2E_TIMEOUT_SCALE must be a positive number")

    def until(self, limit, what, observer):
        """Polls `observer` (returning a bool, None or CHANGED, optionally as (answer, detail))
        until it holds. Returns (True, detail) or (False, last observation) on timeout."""
        start = time.monotonic()
        deadline = min([start + limit * self.scale, *_deadlines])
        polls, unknown, changed, errors = 0, [], [], []
        result = "error"
        now = start
        _deadlines.append(deadline)
        try:
            while True:
                polls += 1
                observation = {"poll": polls, "started_at_epoch_s": round(time.time(), 3)}
                failures = []
                _polls.append((failures, {}))
                try:
                    answer = observer()
                except Exception as e:
                    now = time.monotonic()
                    errors.append({**observation, "detail": f"observer raised {type(e).__name__}", "failures": failures})
                    raise
                finally:
                    _polls.pop()
                detail = ""
                if isinstance(answer, tuple):
                    answer, detail = answer
                now = time.monotonic()
                if answer is None:
                    unknown.append({**observation, "failures": failures,
                                    "detail": "" if failures else detail or "observer returned no answer"})
                elif answer is CHANGED:
                    changed.append({**observation, "detail": detail})
                    answer = False
                if now > deadline:
                    if answer is True:
                        answer, detail = False, f"held only after the deadline: {detail}"
                    break
                if answer is True:
                    break
                time.sleep(min(1.0, max(0.0, deadline - now)))
                now = time.monotonic()
                if now >= deadline:
                    break
            result = "ok" if answer is True else "timeout"
        finally:
            _deadlines.pop()
            with open(self.log_path, "a", encoding="utf-8") as f:
                f.write(json.dumps({
                    "what": what, "limit_s": limit, "scaled_limit_s": round(limit * self.scale, 3),
                    "elapsed_s": round(now - start, 3), "polls": polls, "unknown": len(unknown),
                    "unknown_observations": unknown, "changed_observations": changed,
                    "observer_errors": errors, "result": result,
                }) + "\n")
        ok = result == "ok"
        state = "true" if ok else ("unknown" if answer is None else "false")
        return ok, f"{state}: {detail}" if detail else state

    def wait(self, limit, what, observer):
        """`until`, raising Timeout when it runs out."""
        ok, last = self.until(limit, what, observer)
        if not ok:
            raise Timeout(f"{timeout_description(limit, self.scale, what)}; last observation: {last}")
        return last


def budget(limit):
    """The time a blocking call may take: `limit`, cut to the remaining time of the waits that run
    now, or None when one of them has run out (the call must not start)."""
    if not _deadlines:
        return limit
    left = min(_deadlines) - time.monotonic()
    return min(limit, left) if left > 0 else None


def observing():
    """Whether an observer is running, including through a nested wait."""
    return bool(_polls)


def explain(read):
    """The answer of a read outside a wait, and the failures it recorded, as text."""
    failures = []
    _polls.append((failures, {}))
    try:
        answer = read()
    finally:
        _polls.pop()
    return answer, "; ".join(
        error["reason"] + (f" ({error['stderr']})" if error.get("stderr") else "") for error in failures)


def delay_between_actions(seconds):
    """Inject pacing outside the wait budget."""
    if _deadlines:
        raise RuntimeError("action pacing reached an active wait")
    time.sleep(seconds)


def run(args, timeout=DEFAULT_TIMEOUT, stdin=None, binary=False, operation="", sensitive=False,
        clean_stderr=False):
    """Runs a command with a wall-clock timeout. Returns (returncode, stdout); a timeout or a
    missing program gives returncode None, which observers read as unknown. So does stderr output
    with `clean_stderr`, beside the stdout that came with it. Sensitive commands
    keep their error category and exit status as diagnostics."""
    if sensitive:
        _remember_stderr(args, None)
    timeout = budget(timeout)
    if timeout is None:
        failure(args, "wait deadline reached before command start", operation)
        return None, b"" if binary else ""
    try:
        p = subprocess.run(args, input=stdin, capture_output=True, timeout=timeout, check=False)
    except subprocess.TimeoutExpired as e:
        if not sensitive:
            _remember_stderr(args, e.stderr)
        failure(args, f"timed out after {timeout:g} s", operation)
        return None, b"" if binary else ""
    except OSError as e:
        reason = type(e).__name__ if sensitive else e.strerror or type(e).__name__
        failure(args, f"could not start ({reason})", operation)
        return None, b"" if binary else ""
    if not sensitive:
        _remember_stderr(args, p.stderr)
    if clean_stderr and p.stderr:
        failure(args, "command wrote to stderr", operation)
        return None, p.stdout if binary else p.stdout.decode("utf-8", "replace")
    if p.returncode != 0:
        failure(args, f"exit code {p.returncode}", operation)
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
    """The waits that used most of their timeout and details of every unknown poll."""
    if not os.path.exists(log_path):
        return "no waits\n"
    with open(log_path, encoding="utf-8") as f:
        waits = [json.loads(line) for line in f if line.strip()]
    for w in waits:
        w["used"] = w["elapsed_s"] / w["scaled_limit_s"] if w["scaled_limit_s"] else 1
    tight = sum(w["result"] == "ok" and w["used"] > 0.5 for w in waits)
    timed_out = sum(w["result"] == "timeout" for w in waits)
    lines = [
        f"{len(waits)} waits, {timed_out} timed out, {tight} used more than half of their timeout"
        f", {sum(w['unknown'] for w in waits)} unknown observations",
        "Most used (elapsed / timeout):",
    ]
    for w in sorted(waits, key=lambda w: -w["used"])[:10]:
        lines.append(f"  {w['used']:6.0%}  {w['elapsed_s']:7.1f} s / {w['scaled_limit_s']:5.0f} s  {w['result']:7}  {w['what']}")
    for key, title in (("unknown_observations", "Unknown observations:"),
                       ("changed_observations", "Changing snapshots:"),
                       ("observer_errors", "Observer errors:")):
        if not any(w.get(key) for w in waits):
            continue
        lines.append(title)
        for w in waits:
            for observation in w.get(key, []):
                lines.append(f"  {w['what']} (poll {observation['poll']}, epoch {observation['started_at_epoch_s']:.3f})")
                if observation["detail"]:
                    lines.append(f"    {observation['detail']}")
                for error in observation.get("failures", []):
                    lines.append(f"    {error['command']}: {error['reason']}")
                    if "stderr" in error:
                        lines.append(f"      stderr: {error['stderr']}")
    return "\n".join(lines) + "\n"
