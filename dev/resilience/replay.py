"""Portable replay plans and deletion minimization for a recorded failure."""

import argparse
import hashlib
import json
from pathlib import Path
import re
import time

import scenario
import waits


def signature(kind, invariant, site, message):
    # Keep the operation and the invariant, dropping runtime values and unstable diagnostics.
    primary = message.split("; last observation:", 1)[0].splitlines()[0] if message else ""
    primary = re.sub(r"0x[0-9a-f]+|[0-9a-f]{12,}|\d+(?:\.\d+)?", "#", primary, flags=re.I)
    primary = re.sub(r"""(['"])(?:(?!\1).)*\1""", "<value>", primary)
    return hashlib.sha256(json.dumps([kind, invariant, site, primary]).encode()).hexdigest()[:24]


def plan_for(trace):
    seed, rounds, until = (trace[key] for key in ("seed", "rounds", "until"))
    if (trace["version"] != scenario.VERSION or type(seed) is not int or not 0 <= seed < 10**15
            or type(rounds) is not int or type(until) is not int or not 1 <= until <= rounds <= 30):
        raise ValueError("invalid replay seed, version or round bounds")
    plan = scenario.generate(seed, rounds)
    keep = trace["keep"]
    if not isinstance(keep, list) or len(keep) != until:
        raise ValueError("expected one replay list per round")
    for row, indices in zip(plan["plan"], keep):
        burst = row["burst"]
        if (not isinstance(indices, list) or any(type(i) is not int or not 0 <= i < len(burst) for i in indices)
                or indices != sorted(set(indices))):
            raise ValueError("replay operation indices must be unique, sorted and in range")
        active = False
        for i in indices:
            if burst[i]["op"] == "wifi_on" and not active:
                raise ValueError("Wi-Fi restoration has no corresponding fault")
            if burst[i]["op"] in ("wifi_off", "wifi_on"):
                active = burst[i]["op"] == "wifi_off"
        row["burst"] = [dict(burst[i], replay_index=i) for i in indices]
    plan["plan"] = plan["plan"][:until]
    return plan


def initial_trace(seed, rounds, until, attempted):
    generated = scenario.generate(seed, rounds)
    keep = [[i for i in range(len(r["burst"])) if (n, i) in attempted]
            for n, r in enumerate(generated["plan"][:until], 1)]
    return dict(seed=seed, rounds=rounds, until=until, version=scenario.VERSION, keep=keep)


def minimize(trace, evaluate, saved):
    """Chunk deletions followed by single deletions, with observed same-signature trials only.

    evaluate returns True for the original failure, False for a completed different result, or
    None for an incomplete trial. A budget exit leaves the last confirmed trace on disk.
    """
    granularity = 2
    tried = set()
    saved(trace, False)
    while True:
        operations = [(r, i) for r, group in enumerate(trace["keep"]) for i in group]
        if not operations:
            break
        chunk = (len(operations) + granularity - 1) // granularity
        for start in range(0, len(operations), chunk):
            removed = set(operations[start:start + chunk])
            candidate = dict(trace, keep=[[i for i in group if (r, i) not in removed]
                                          for r, group in enumerate(trace["keep"])])
            key = tuple(map(tuple, candidate["keep"]))
            if key in tried:
                continue
            tried.add(key)
            try:
                plan_for(candidate)
            except ValueError:
                continue
            result = evaluate(candidate)
            if result is None:
                return
            if result:
                trace = candidate
                saved(trace, False)
                granularity = max(2, granularity - 1)
                break
        else:
            if chunk == 1:
                break
            granularity = min(len(operations), granularity * 2)
            continue
    saved(trace, True)


def atomic_json(path, data):
    temporary = path.with_suffix(".tmp")
    temporary.write_text(json.dumps(data, ensure_ascii=False, indent=1) + "\n", encoding="utf-8")
    temporary.replace(path)


def shrink(verdict, source, output, command, deadline):
    """Run each candidate on the clean-app entry point of an already booted CI emulator."""
    signature = verdict["signature"]
    entry = dict(api=verdict["api"], signature=signature)
    trace = verdict.get("trace")
    if not trace:
        return
    plan_for(trace)
    output.mkdir(parents=True, exist_ok=True)
    number = 0

    def evaluate(candidate):
        nonlocal number
        left = deadline - time.monotonic()
        if left < 45:
            return None
        number += 1
        trial = output / f"trial-{number}"
        trial.mkdir()
        atomic_json(trial / "plan.json", candidate)
        # Terminate the whole trial, including its peer and logcat children.
        status, _ = waits.run(["timeout", "--kill-after=10", str(int(left - 30)), *command,
                               "--trace", str(trial / "plan.json"), "--out", str(trial)], timeout=left - 10)
        result = trial / "verdict.json"
        if status is None or not result.is_file():
            return None
        return json.loads(result.read_text(encoding="utf-8")).get("signature") == signature

    def saved(candidate, minimal):
        atomic_json(source / "corpus-candidate.json", dict(entry, trace=candidate, minimal=minimal))

    minimize(trace, evaluate, saved)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--source", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--seconds", type=int, default=1260)
    parser.add_argument("command", nargs=argparse.REMAINDER)
    args = parser.parse_args()
    verdict_path = args.source / "verdict.json"
    if verdict_path.is_file():
        value = json.loads(verdict_path.read_text(encoding="utf-8"))
        if value.get("result") == "fail" and value.get("signature"):
            shrink(value, args.source, args.output, args.command[1:], time.monotonic() + args.seconds)
