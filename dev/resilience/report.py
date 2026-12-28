"""Deduplicate nightly Resilience and Exploratory failures and maintain the replay corpus."""

import argparse
import json
import os
from pathlib import Path
import re
import urllib.parse

import replay
import waits

MARKER = re.compile(r"<!-- resilience-signature:([0-9a-f]{24}) -->")
TITLE = re.compile(r"Resilience \(API (\d+), seed (\d+), ([a-z0-9 ]+)\)|Exploratory \(([a-z]+)\)(?: / Device scenario)?")
BOT = "github-actions[bot]"
CORPUS_LIMIT = 12


def trace_cost(entry):
    trace = entry["trace"]
    return (trace["until"], sum(map(len, trace["keep"])), not entry["minimal"], -len(entry.get("rejected", [])))


def merge_corpus(paths, fixed=()):
    """The saved cases and this run's, without the [fixed] signatures of the saved ones."""
    by_key = {}
    for path in paths:
        if not path.is_file():
            continue
        data = json.loads(path.read_text(encoding="utf-8"))
        for entry in data if isinstance(data, list) else [data]:
            api, key, trace = (entry[k] for k in ("api", "signature", "trace"))
            run_number = entry.get("run_number", 0)
            if (api not in (34, 36, 37) or not re.fullmatch(r"[0-9a-f]{24}", key)
                    or type(entry["minimal"]) is not bool
                    or type(run_number) is not int or run_number < 0
                    or not replay.valid_deletions(entry.get("rejected", []))
                    or not replay.valid_deletions(entry.get("deferred", []))):
                raise ValueError("invalid corpus key")
            if isinstance(data, list) and key in fixed:
                continue
            replay.plan_for(trace)
            prior = by_key.get((api, key))
            if prior is not None:
                previous_number = prior.get("run_number", 0)
                if prior.get("revision") != entry.get("revision"):
                    # An older scheduled run can finish or rerun after a newer revision.
                    if run_number < previous_number:
                        continue
                else:
                    if (trace_cost(prior), -previous_number) < (trace_cost(entry), -run_number):
                        entry = prior
                    newest = max(previous_number, run_number)
                    if newest != entry.get("run_number", 0):
                        entry = dict(entry, run_number=newest)
                del by_key[(api, key)]
            by_key[(api, key)] = entry
    return sorted(by_key.values(), key=lambda entry: entry.get("run_number", 0))[-CORPUS_LIMIT:]


def can_replace_corpus(path):
    lookup = os.environ.get("CORPUS_LOOKUP")
    restore = os.environ.get("CORPUS_RESTORE")
    matched = os.environ.get("CORPUS_MATCHED_KEY")
    return (lookup == "present" and restore == "success" and bool(matched) and path.is_file()
            or lookup == "empty" and restore == "skipped" and not matched and not path.exists())


def gh(method, path, body=None, *, pages=False):
    args = ["gh", "api", "--method", method, path]
    if pages:
        args += ["--paginate", "--slurp"]
    if body is not None:
        args += ["--input", "-"]
    status, out = waits.run(args, timeout=60, stdin=json.dumps(body).encode() if body is not None else None,
                            sensitive=True)
    if status != 0:
        raise RuntimeError(f"GitHub API {method} failed for {path}")
    return json.loads(out)


def collect_failures(root, jobs):
    # Jobs put their matrix identity in the filename so a single downloaded artifact
    # and a merged set of artifacts have the same layout.
    verdicts = {
        path.name.removesuffix(".verdict.json"): json.loads(path.read_text(encoding="utf-8"))
        for path in root.glob("*.verdict.json")
    }
    groups = {}
    for job in jobs:
        match = TITLE.fullmatch(job["name"])
        if job["conclusion"] not in ("failure", "timed_out") or (not match and job["name"] != "Plan the runs"):
            continue
        key = "-".join(filter(None, match.groups())) if match else ""
        verdict = verdicts.get(key, {})
        site = next((s["name"] for s in job.get("steps") or [] if s["conclusion"] in ("failure", "timed_out")),
                    "Resilience emulator job" if match and match[1] else job["name"])
        # One run of the Go tests or fuzz targets can find several defects.
        for finding in verdict.get("findings") or [verdict]:
            signature = finding.get("signature") or replay.signature("WORKFLOW", None, site, job["conclusion"])
            if not re.fullmatch(r"[0-9a-f]{24}", signature):
                raise ValueError("invalid failure signature")
            groups.setdefault(signature, []).append(
                (job, finding.get("kind", "WORKFLOW"), finding.get("invariant") or site, finding.get("replay")))
    return groups


def known_issues(repo, request=gh):
    """The reporter's issues by signature."""
    found = {}
    pages = request("GET", f"repos/{repo}/issues?state=all&creator={urllib.parse.quote(BOT, safe='')}&per_page=100", pages=True)
    for issue in (item for page in pages for item in page):
        if "pull_request" in issue or issue["user"]["login"] != BOT:
            continue
        match = MARKER.search(issue["body"] or "")
        if match:
            if match[1] in found:
                raise RuntimeError(f"multiple issues for signature {match[1]}")
            found[match[1]] = issue
    return found


def publish(repo, run_id, groups, found, *, dry_run, request=gh, workflow="Resilience"):
    endpoint = f"repos/{repo}/issues"
    run_marker = f"<!-- resilience-run:{run_id} -->"
    changes = []
    for signature, failures in sorted(groups.items()):
        marker = f"<!-- resilience-signature:{signature} -->"
        details = "\n".join(f"- {job['name']} — {kind}, {invariant}. [Job log]({job['html_url']})"
                            + (f"\n  Replay: `{command}`" if command else "")
                            for job, kind, invariant, command in failures)
        body = f"{marker}\n{run_marker}\n\nNightly {workflow} failure\n\n{details}"
        issue = found.get(signature)
        if dry_run:
            changes.append(dict(action="would-report", signature=signature, occurrences=len(failures), body=body))
        elif issue is None:
            result = request("POST", endpoint, dict(title=f"{workflow} failure {signature}", body=body))
            changes.append(dict(action="opened", signature=signature, url=result["html_url"]))
        elif run_marker not in issue["body"]:
            comments = f"{endpoint}/{issue['number']}/comments"
            if not any(c["user"]["login"] == BOT and run_marker in (c["body"] or "")
                       for page in request("GET", comments + "?per_page=100", pages=True) for c in page):
                result = request("POST", comments, dict(body=body))
                changes.append(dict(action="commented", signature=signature, url=result["html_url"]))
    return changes


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--artifacts", type=Path, required=True)
    parser.add_argument("--corpus", type=Path, help="the saved Resilience cases to update")
    parser.add_argument("--workflow", default="Resilience")
    parser.add_argument("--default-branch", required=True)
    parser.add_argument("--dry-run", action="store_true")
    parser.add_argument("--fixture", type=Path, help="job list for dry-run validation")
    args = parser.parse_args()
    if not args.dry_run and (
        args.fixture or os.environ.get("GITHUB_EVENT_NAME") != "schedule"
        or os.environ.get("GITHUB_REF") != f"refs/heads/{args.default_branch}"
    ):
        parser.error("issue writes require a scheduled run on the default branch")
    repo, run_id = os.environ["GITHUB_REPOSITORY"], os.environ["GITHUB_RUN_ID"]
    if not re.fullmatch(r"[\w.-]+/[\w.-]+", repo) or not run_id.isdecimal():
        parser.error("invalid GitHub repository or run ID")
    jobs = (json.loads(args.fixture.read_text(encoding="utf-8")) if args.fixture else
            [job for page in gh("GET", f"repos/{repo}/actions/runs/{run_id}/jobs?per_page=100", pages=True)
             for job in page["jobs"]])
    groups = collect_failures(args.artifacts, jobs)
    found = {} if args.dry_run or not (groups or args.corpus) else known_issues(repo, gh)
    if not args.dry_run and args.corpus and can_replace_corpus(args.corpus):
        paths = sorted(args.artifacts.glob("*.corpus.json"))
        args.corpus.parent.mkdir(parents=True, exist_ok=True)
        # Closing the issue of a signature says that its cause is fixed: its saved cases end with it.
        fixed = {signature for signature, issue in found.items() if issue["state"] == "closed"}
        replay.atomic_json(args.corpus, merge_corpus([args.corpus, *paths], fixed))
        with Path(os.environ["GITHUB_OUTPUT"]).open("a", encoding="utf-8") as outputs:
            outputs.write("corpus-ready=true\n")
    changes = publish(repo, run_id, groups, found, dry_run=args.dry_run, workflow=args.workflow)
    print(json.dumps(changes, indent=1))


if __name__ == "__main__":
    main()
