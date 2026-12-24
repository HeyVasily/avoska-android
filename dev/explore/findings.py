"""Findings of the exploratory Go runs, from their logs (docs/verification.md, "Exploratory checks").

  python3 dev/explore/findings.py race|fuzz LOG STATUS VERDICT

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


def races(log):
    found, known = {}, 0
    for report in re.findall(r"^WARNING: DATA RACE\n(.*?)^={10,}$", log, re.MULTILINE | re.DOTALL):
        pair = race_pair(report)
        if pair in KNOWN_RACES:
            known += 1
        else:
            found[pair] = finding("RACE", " and ".join(pair), "data race", RACE_REPLAY)
    if known:
        print(f"{known} known races inside Syncthing (dev/explore/findings.py)")
    tests = failed_tests(log)
    # The race detector fails the test it reports in; that race is judged above.
    failures = [finding("TEST", name, "failed under the race detector", RACE_REPLAY)
                for name, lines in tests if "race detected during execution of test" not in lines]
    return [*found.values(), *failures], bool(known or tests)


def fuzzing(log):
    found = []
    for name, lines in failed_tests(log):
        target = name.split("/")[0]
        message = next((line.strip() for line in lines.splitlines() if not re.match(r" *--- FAIL", line)), "failed")
        message = re.sub(r"^\w+\.go:\d+: ", "", message)
        saved = re.search(rf"testdata/fuzz/{target}/(\w+)", lines)
        case = f"{target}/{saved[1]}" if saved else name
        found.append(finding("FUZZ", target, message, f"go test -tags noassets ./bridge -run '{case}'"))
    return found, bool(found)


def main():
    kind, log, status, verdict = sys.argv[1], Path(sys.argv[2]).read_text(errors="replace"), int(sys.argv[3]), Path(sys.argv[4])
    found, explained = (races if kind == "race" else fuzzing)(log)
    if status != 0 and not explained:
        cause = next((line for line in log.splitlines() if line.startswith(("panic:", "fatal error:"))), "the run failed")
        found.append(finding("RUN", kind, cause, RACE_REPLAY if kind == "race" else "bash dev/fuzz-engine.sh"))
    for item in found:
        print(f"FINDING {item['kind']} {item['invariant']}: {item['message']}\n  replay: {item['replay']}")
    write_verdict(verdict, found)
    print(f"{len(found)} findings")
    return 1 if found else 0


if __name__ == "__main__":
    raise SystemExit(main())
