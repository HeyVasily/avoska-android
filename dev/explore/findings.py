"""Findings of the exploratory Go runs, from their logs (docs/verification.md, "Exploratory checks").

  python3 dev/explore/findings.py race LOG PASSES VERDICT
  python3 dev/explore/findings.py fuzz LOG STATUS VERDICT

Prints each finding with its replay, writes them to VERDICT for the nightly report
(dev/resilience/report.py) and exits with 1 when there is one.
"""

import json
from pathlib import Path
import re
import sys

sys.path.append(str(Path(__file__).resolve().parents[1] / "resilience"))
import replay  # noqa: E402

# Races inside the pinned Syncthing, by the two functions that touch the memory. Check them again
# when the pin moves.
KNOWN_RACES = {
    # Reads the number of discovery servers for a size hint just before it takes the lock.
    ("github.com/syncthing/syncthing/lib/discover.(*manager).ChildErrors",
     "github.com/syncthing/syncthing/lib/discover.(*manager).addLocked"),
    # A STUN query cut short by its context still stores its error, which nothing reads any more.
    ("github.com/syncthing/syncthing/lib/stun.(*Service).runStunForServer",
     "github.com/syncthing/syncthing/lib/stun.(*Service).runStunForServer.func1"),
}
RACED = "race detected during execution of test"
RACE_REPLAY = "bash dev/test-engine.sh --race"


def write_verdict(path, found):
    replay.atomic_json(path, {"result": "fail" if found else "pass", "findings": found})


def finding(kind, name, message, command):
    # What a random input or name puts between quotes would make each finding a new one.
    stable = re.sub(r'"(?:\\.|[^"\\])*"', '""', message)
    stable = re.sub(r'\["".*\]', "[]", stable)
    return {"kind": kind, "invariant": name, "message": message, "replay": command,
            "signature": replay.signature(kind, name, "", stable)}


def race_pair(report):
    """The functions of a race report's two accesses, without the runtime's frames above them."""
    pair = []
    for access in re.findall(r"^(?:Previous )?(?:atomic )?(?:read|write) at .*\n((?:  .*\n)*)", report, re.MULTILINE | re.IGNORECASE):
        frames = re.findall(r"^  (\S.*)\(\)$", access, re.MULTILINE)
        pair.append(next((name for name in frames if not name.startswith(("runtime.", "internal/"))), "unknown"))
    return tuple(sorted(pair[:2]))


def failed_tests(log):
    """The innermost failed tests with the lines each one logged."""
    parts = re.split(r"^ *--- FAIL: (\S+) .*\n", log, flags=re.MULTILINE)
    # A fuzz target names itself twice, and its last entry has the message.
    tests = {name: re.match(r"(?: +.*\n)*", rest)[0] for name, rest in zip(parts[1::2], parts[2::2])}
    return [(name, lines) for name, lines in tests.items() if not any(other.startswith(name + "/") for other in tests)]


def own_failures(log):
    """The failed tests with the lines each logged itself; for a parent also "", when a subtest failed."""
    tests, stack = {}, []
    for line in log.splitlines():
        indent = len(line) - len(line.lstrip(" "))
        head = re.match(r" *--- (?:FAIL|PASS|SKIP): (\S+)", line)
        while stack and (indent <= stack[-1][0] or not line.strip()):
            stack.pop()
        if head:
            if "--- FAIL" in line:
                if stack:
                    tests[stack[-1][1]].append("")
                tests.setdefault(head[1], [])
                stack.append((indent, head[1]))
        elif stack:
            tests[stack[-1][1]].append(line.strip())
    return tests


def races(log, passes):
    """The findings of the race job: its log has a "race pass N exited CODE" line after each pass."""
    found, known = {}, 0
    parts = re.split(r"^race pass \d+ exited (\d+)\n", log, flags=re.MULTILINE)
    runs = list(zip(parts[::2], map(int, parts[1::2])))
    if len(runs) != passes:
        found["passes"] = finding("RUN", "race", f"{len(runs)} of {passes} passes ran", RACE_REPLAY)
    for run, status in runs:
        reports = re.findall(r"^WARNING: DATA RACE\n(.*?)^={10,}$", run, re.MULTILINE | re.DOTALL)
        for pair in map(race_pair, reports):
            if pair in KNOWN_RACES:
                known += 1
            else:
                found[pair] = finding("RACE", " and ".join(pair), "data race", RACE_REPLAY)
        # The detector fails the test it reports in, with one line of its own. That race is judged
        # above; any other line is another cause. A test must therefore log nothing else when it
        # passes: t.Log looks like t.Error here.
        failures = own_failures(run)
        for name, lines in failures.items():
            raced = any(RACED in line for line in lines)
            others = [line for line in lines if line and RACED not in line]
            if others or not lines or (raced and not reports):
                found[name] = finding("TEST", name, "failed under the race detector", RACE_REPLAY)
        # Go's test binary ends with this word; a panic, a timeout or an exit from the code does not.
        ended = status in (0, 1) and re.search(r"^(PASS|FAIL)$", run, re.MULTILINE)
        if not ended or (status == 1 and not failures and not reports):
            cause = next((line for line in run.splitlines() if line.startswith(("panic:", "fatal error:"))), f"a pass ended with exit code {status}")
            found[cause] = finding("RUN", "race", cause, RACE_REPLAY)
    if known:
        print(f"{known} known races inside Syncthing (dev/explore/findings.py)")
    return list(found.values())


def fuzzing(log):
    found = []
    for name, lines in failed_tests(log):
        target = name.split("/")[0]
        message = next((line.strip() for line in lines.splitlines() if not re.match(r" *--- FAIL", line)), "failed")
        message = re.sub(r"^\w+\.go:\d+: ", "", message)
        saved = re.search(rf"testdata/fuzz/{target}/(\w+)", lines)
        case = f"{target}/{saved[1]}" if saved else name
        found.append(finding("FUZZ", target, message, f"go test -tags noassets ./bridge -run '{case}'"))
    return found


def main():
    kind, log, number, verdict = sys.argv[1], Path(sys.argv[2]).read_text(errors="replace"), int(sys.argv[3]), Path(sys.argv[4])
    if kind == "race":
        found = races(log, passes=number)
    else:
        found = fuzzing(log)
        if number != 0 and not found:
            cause = next((line for line in log.splitlines() if line.startswith(("panic:", "fatal error:"))), "the run failed")
            found.append(finding("RUN", kind, cause, "bash dev/fuzz-engine.sh"))
    for item in found:
        print(f"FINDING {item['kind']} {item['invariant']}: {item['message']}\n  replay: {item['replay']}")
    write_verdict(verdict, found)
    print(f"{len(found)} findings")
    return 1 if found else 0


if __name__ == "__main__":
    raise SystemExit(main())
