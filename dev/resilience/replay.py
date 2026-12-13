"""Portable replay plans and deletion minimization for a recorded failure."""

import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import time

import scenario
import waits


def signature(kind, invariant, site, message):
    # Keep the operation and the invariant, dropping runtime values and unstable diagnostics.
    primary = message.split("; last observation:", 1)[0].splitlines()[0] if message else ""
    primary = re.sub(r"0x[0-9a-f]+|[0-9a-f]{12,}|\d+(?:\.\d+)?", "#", primary, flags=re.I)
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
            op = burst[i]["op"]
            if op in ("wifi_off", "wifi_on"):
                if active == (op == "wifi_off"):
                    raise ValueError("Wi-Fi faults and restorations must alternate")
                active = op == "wifi_off"
        row["burst"] = [dict(burst[i], replay_index=i) for i in indices]
    plan["plan"] = plan["plan"][:until]
    return plan


def initial_trace(seed, rounds, until, attempted):
    generated = scenario.generate(seed, rounds)
    keep = [[i for i in range(len(r["burst"])) if (n, i) in attempted]
            for n, r in enumerate(generated["plan"][:until], 1)]
    return dict(seed=seed, rounds=rounds, until=until, version=scenario.VERSION, keep=keep)


def minimize(trace, evaluate, saved, rejected=None):
    """Chunk deletions followed by single deletions, with observed same-signature trials only.

    evaluate returns True for the original failure, False for a completed different result, or
    None for an incomplete trial. A budget exit leaves the last confirmed trace on disk.
    """
    granularity = 2
    if rejected is None:
        rejected = set()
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
            key = hashlib.sha256(json.dumps(candidate["keep"]).encode()).hexdigest()[:24]
            if key in rejected:
                continue
            try:
                plan_for(candidate)
            except ValueError:
                continue
            result = evaluate(candidate)
            if result is None:
                return
            if result:
                trace = candidate
                rejected.clear()
                saved(trace, False)
                granularity = max(2, granularity - 1)
                break
            rejected.add(key)
            saved(trace, False)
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


def recover_interrupted(output, api, revision, run_number):
    progress = output / "progress.json"
    verdict = output / "verdict.json"
    if not progress.is_file() or verdict.is_file():
        return
    attempt = json.loads(progress.read_text(encoding="utf-8"))
    trace, phase = attempt["trace"], attempt["phase"]
    plan_for(trace)
    message = f"The emulator workload was interrupted during {phase}"
    if attempt.get("wait"):
        message += f" with an outstanding wait: {attempt['wait']}"
    sig = attempt.get("signature") or signature("WORKFLOW", None, phase, message)
    evidence = carry_evidence(api, sig, trace, None, revision, run_number)
    atomic_json(output / "corpus-candidate.json", evidence)
    atomic_json(verdict, dict(result="fail", kind="WORKFLOW", invariant=None, signature=sig,
                              message=message, api=api, profile="rounds", seed=trace["seed"],
                              rounds=trace["rounds"], round=trace["until"], trace=trace, replay=attempt["replay"]))


def carry_evidence(api, signature, trace, prior, revision, run_number=0):
    """Reuse reduction evidence only at the same commit, signature and trace."""
    entry = dict(api=api, signature=signature, trace=trace, revision=revision, run_number=run_number,
                 rejected=[], minimal=False)
    if isinstance(prior, dict) and revision and prior.get("revision") == revision and prior.get("signature") == signature:
        if prior.get("trace") == trace:
            rejected = prior.get("rejected", [])
            minimal = prior.get("minimal", False)
            if (isinstance(rejected, list) and all(isinstance(item, str) and re.fullmatch(r"[0-9a-f]{24}", item)
                                                   for item in rejected) and type(minimal) is bool):
                entry.update(rejected=rejected, minimal=minimal)
    return entry


def trial_result(verdict, signature):
    """Treat a trial that stopped in setup or the harness as inconclusive."""
    result = verdict.get("result")
    if result == "pass":
        return False
    if result == "fail":
        if verdict.get("signature") == signature:
            return True
        if verdict.get("kind") in ("INVARIANT", "STUCK") and verdict.get("round", 0) > 0:
            return False
    return None


def shrink(entry, source, output, command, deadline):
    """Run each candidate on the clean-app entry point of an already booted CI emulator."""
    signature, trace = entry["signature"], entry["trace"]
    rejected = set(entry["rejected"])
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
        return trial_result(json.loads(result.read_text(encoding="utf-8")), signature)

    def saved(candidate, minimal):
        atomic_json(source / "corpus-candidate.json", dict(entry, trace=candidate, minimal=minimal,
                                                           rejected=sorted(rejected)))

    minimize(trace, evaluate, saved, rejected)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--source", type=Path, required=True)
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument("--output", type=Path)
    mode.add_argument("--recover-interrupted", type=int, choices=(34, 36, 37), metavar="API")
    parser.add_argument("--seconds", type=int, default=1260)
    parser.add_argument("command", nargs=argparse.REMAINDER)
    args = parser.parse_args()
    if args.recover_interrupted:
        recover_interrupted(args.source, args.recover_interrupted, os.environ.get("GITHUB_SHA"),
                            int(os.environ.get("GITHUB_RUN_NUMBER", "0")))
    else:
        candidate = args.source / "corpus-candidate.json"
        if candidate.is_file():
            entry = json.loads(candidate.read_text(encoding="utf-8"))
            if not entry["minimal"]:
                shrink(entry, args.source, args.output, args.command[1:], time.monotonic() + args.seconds)
