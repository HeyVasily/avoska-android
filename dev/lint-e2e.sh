#!/usr/bin/env bash
# Synchronisation rules for the end-to-end script (docs/verification.md, "Rules for the script").
#
# Usage: bash dev/lint-e2e.sh [--self-test | --write-baseline]
#   (no option)       checks dev/e2e-emulator.sh against dev/lint-e2e-baseline.txt
#   --self-test       every dev/testdata/lint-e2e/bad/<rule>[--case].e2e breaks <rule>, every
#                     good/*.e2e passes
#   --write-baseline  rewrites the baseline from the current violations
#
# Functions are tagged on their definition line or the comment line above it:
#   #@observer     returns 0 (true), 1 (false) or 2 or more (unknown); may be negated only with `not`
#   #@wait         the wait primitive, the only place that sleeps
#   #@diagnostics  collects diagnostics; may read `logcat -d` and run the live logcat stream
#   #@after        an after-the-fact claim for `refute`; may read `logcat -d`, never a wait
# A function carries at most one of these tags.
#
# Rules:
#   sleep           sleep only inside the wait primitive
#   logcat-d        read `logcat -d` only inside diagnostics or an after-the-fact claim
#   live-logcat     run a live logcat (`adb logcat`, `adb -s SERIAL logcat`, `adb shell logcat`) or
#                   read the stream file (LOGCAT, logcat-stream.txt) only inside diagnostics:
#                   logd's live readers can skip entries, so no check reads them
#   after-wait      never wait on an after-the-fact claim, also when the predicate is quoted
#   log-wait        an observer, and every function it calls, reads no log and calls no
#                   after-the-fact claim or diagnostics
#   tag-conflict    a function has at most one of the tags above
#   pipe-early-exit read adb or curl output whole before grep -q, grep -m or head
#   observer-call   call an observer only as the predicate of wait_for or wait_until, or inside
#                   another observer; a one-shot `refute` at a barrier counts as a call
#   observer-not    negate an observer with `not`, so unknown stays unknown
#   untagged-wait   tag every predicate of wait_for, wait_until and refute as an observer, also
#                   after `not`
#
# The baseline lists accepted violations as "rule<TAB>line". It may only shrink: a violation
# missing from it fails, and so does an entry that no longer occurs.
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"
python3 -I - "${1:-}" <<'PY'
import collections, os, re, sys

mode = sys.argv[1]
SCRIPT = "dev/e2e-emulator.sh"
BASELINE = "dev/lint-e2e-baseline.txt"
FIXTURES = "dev/testdata/lint-e2e"
RULES = ("sleep", "logcat-d", "live-logcat", "after-wait", "log-wait", "tag-conflict", "pipe-early-exit",
         "observer-call", "observer-not", "untagged-wait")
TAGS = ("observer", "wait", "diagnostics", "after")
WAITS = ("wait_for", "wait_until")


def strip_comment(line):
    """The line without its comment, quote-aware enough for this script."""
    quote = None
    prev = " "
    for i, c in enumerate(line):
        if quote:
            if c == quote and (quote == "'" or prev != "\\"):
                quote = None
        elif c in "'\"":
            quote = c
        elif c == "#" and (prev.isspace() or prev in ";&|(") and not line[:i].endswith("$"):
            return line[:i].rstrip()
        prev = c
    return line.rstrip()


def parse(path):
    """Logical code lines (first line number, text, enclosing functions) and function tags."""
    raw = open(path, encoding="utf-8").read().split("\n")
    tags = collections.defaultdict(set)
    lines = []
    stack = []  # (name, indent)
    heredoc = None
    pending = None
    for no, text in enumerate(raw, 1):
        if heredoc:
            if text.strip() == heredoc:
                heredoc = None
            continue
        m = re.match(r"^(\s*)([A-Za-z_]\w*)\(\)\s*\{", text)
        if m:
            name = m.group(2)
            here = set(re.findall(r"#@(\w+)", text))
            if no >= 2:
                above = raw[no - 2].strip()
                if above.startswith("#"):
                    here |= set(re.findall(r"#@(\w+)", above))
            tags[name] |= here
        code = strip_comment(text)
        h = re.search(r"<<-?\s*['\"]?(\w+)['\"]?", code)
        if h and not re.search(r"<<<", code):
            heredoc = h.group(1)
        if pending:
            pending = (pending[0], pending[1] + " " + code.strip(), pending[2])
        else:
            pending = (no, code, [n for n, _ in stack])
        if m and not code.rstrip().endswith("}"):
            stack.append((m.group(2), m.group(1)))
            pending = (pending[0], pending[1], pending[2] + [m.group(2)])
        elif m:
            pending = (pending[0], pending[1], pending[2] + [m.group(2)])
        if stack and re.match(r"^" + re.escape(stack[-1][1]) + r"\}\s*$", text):
            stack.pop()
        if re.search(r"(\||\\|&&|\|\|)\s*$", code) and not heredoc:
            if code.endswith("\\"):
                pending = (pending[0], pending[1][:-1], pending[2])
            continue
        lines.append(pending)
        pending = None
    if pending:
        lines.append(pending)
    return lines, tags


# refute <message> <observer...> is a one-shot negative claim at a barrier: counted as a call.
REFUTE = r"\brefute\s+(?:\"(?:[^\"\\]|\\.)*\"|'[^']*'|\S+)\s+"
CMD_START = r"(?:^|[;&|({!]|\$\(|\bthen\b|\belse\b|\bdo\b|\bif\b|\bwhile\b|\buntil\b|\btime\b)\s*"


def log_reads(code):
    """('dump' | 'live') for each log read on the line: logcat -d, a live logcat, the stream file."""
    reads = []
    for seg in re.split(r"\|\||&&|(?<!\|)\|(?!\|)|;", code):
        m = re.search(r"\badb\b.*?\blogcat\b(.*)", seg)
        if m:
            flags = m.group(1)
            if re.search(r"(?:^|\s)-[A-Za-z]*d\b", flags):
                reads.append("dump")
            elif not re.search(r"(?:^|\s)-[A-Za-z]*c\b", flags):
                reads.append("live")
        # The definition of the stream's path is not a read.
        if re.search(r"\$\{?LOGCAT\b(?!_)|logcat-stream\.txt", seg) and not re.match(r"\s*LOGCAT=", seg):
            reads.append("live")
    return reads


def predicate(rest):
    """The function a wait or refute asks, looking through `not` and quotes."""
    words = re.match(r"""["']?([A-Za-z_]\w*)["']?(?:\s+["']?([A-Za-z_]\w*)["']?)?""", rest)
    if not words:
        return None
    return words.group(2) or "" if words.group(1) == "not" else words.group(1)


def check(path):
    lines, tags = parse(path)
    observers = {n for n, t in tags.items() if "observer" in t}
    afters = {n for n, t in tags.items() if "after" in t}
    diagnostics = {n for n, t in tags.items() if "diagnostics" in t}
    found = []
    for name in sorted(tags):
        both = [t for t in TAGS if t in tags[name]]
        if len(both) > 1:
            found.append(("tag-conflict", 0, f"{name} is tagged " + " and ".join("#@" + t for t in both)))
    calls = collections.defaultdict(set)
    reads = collections.defaultdict(set)
    for no, code, funcs in lines:
        def tagged(tag):
            return any(tag in tags.get(f, ()) for f in funcs)

        def add(rule):
            found.append((rule, no, code.strip()))

        if not code.strip():
            continue
        defining = re.match(r"^\s*([A-Za-z_]\w*)\(\)", code)
        body = code[defining.end():] if defining else code
        if funcs:
            for name in tags:
                if re.search(CMD_START + r"""["']?""" + re.escape(name) + r"""["']?(?=\s|$|;|\))""", body):
                    calls[funcs[-1]].add(name)
        line_reads = log_reads(code)
        if funcs:
            reads[funcs[-1]].update(line_reads)
        if re.search(CMD_START + r"sleep\b", code) and not tagged("wait"):
            add("sleep")
        if "dump" in line_reads and not (tagged("diagnostics") or tagged("after")):
            add("logcat-d")
        if "live" in line_reads and not tagged("diagnostics"):
            add("live-logcat")
        segments = re.split(r"(?<!\|)\|(?!\|)", code)
        for i, seg in enumerate(segments[:-1]):
            if re.search(r"(?:^|[\s($`{])(adb|curl)\s", seg.split("&&")[-1].split(";")[-1]):
                for later in segments[i + 1:]:
                    if re.match(r"\s*(head\b|grep\b[^|]*\s(-[A-Za-z]*[qm]|--quiet|--max-count))", later):
                        add("pipe-early-exit")
                        break
                else:
                    continue
                break
        in_observer = any(f in observers for f in funcs)
        for name in observers:
            if re.search(r"!\s*" + re.escape(name) + r"\b", code):
                add("observer-not")
            if in_observer or tagged("wait"):
                continue
            if re.search(CMD_START + re.escape(name) + r"(?=\s|$|;|\))", body) or re.search(
                    REFUTE + r"""["']?""" + re.escape(name) + r"\b", body):
                add("observer-call")

        preds = []
        for m in re.finditer(r"\b(?:" + "|".join(WAITS) + r")\s+\S+\s+", code):
            rest = code[m.end():]
            q = re.match(r"\"(?:[^\"\\]|\\.)*\"\s+|'[^']*'\s+|\S+\s+", rest)
            preds.append((predicate(rest[q.end():] if q else ""), True))
        for m in re.finditer(REFUTE, code):
            preds.append((predicate(code[m.end():]), False))
        for pred, waits in preds:
            if pred is None or tagged("wait"):
                continue
            if waits and pred in afters:
                add("after-wait")
            elif pred not in observers and (waits or pred not in afters):
                add("untagged-wait")

    # log-wait: what an observer reaches through its calls.
    for name in sorted(observers):
        seen, todo = set(), [name]
        while todo:
            f = todo.pop()
            if f in seen:
                continue
            seen.add(f)
            todo.extend(calls[f])
        bad = sorted(f for f in seen if reads[f] or (f != name and f in afters | diagnostics))
        if bad:
            found.append(("log-wait", 0, f"observer {name} reaches logs or after-the-fact claims through "
                          + ", ".join(bad)))
    return found


def report(found):
    for rule, no, text in found:
        print(f"{SCRIPT if not mode == '--self-test' else ''}:{no}: {rule}: {text}")


status = 0
if mode == "--self-test":
    for kind in ("bad", "good"):
        files = sorted(os.listdir(os.path.join(FIXTURES, kind)))
        if not files:
            print(f"no {kind} fixtures"); status = 1
        for f in files:
            path = os.path.join(FIXTURES, kind, f)
            rules = {r for r, _, _ in check(path)}
            if kind == "bad":
                rule = os.path.splitext(f)[0].split("--")[0]
                if rule not in RULES:
                    print(f"{path}: not named after a rule"); status = 1
                elif rule not in rules:
                    print(f"{path}: expected a {rule} violation, found {sorted(rules) or 'none'}"); status = 1
            elif rules:
                for rule, no, text in check(path):
                    print(f"{path}:{no}: unexpected {rule}: {text}")
                status = 1
    print("lint-e2e self-test " + ("failed" if status else "passed"))
    sys.exit(status)

found = check(SCRIPT)
current = collections.Counter(f"{r}\t{t}" for r, _, t in found)
if mode == "--write-baseline":
    with open(BASELINE, "w", encoding="utf-8") as out:
        out.write("# Accepted violations of dev/lint-e2e.sh: rule<TAB>line. It may only shrink.\n")
        for key in sorted(current.elements()):
            out.write(key + "\n")
    print(f"{sum(current.values())} violations written to {BASELINE}")
    sys.exit(0)
baseline = collections.Counter(
    l.rstrip("\n") for l in open(BASELINE, encoding="utf-8") if l.strip() and not l.startswith("#"))
new = current - baseline
stale = baseline - current
for rule, no, text in found:
    key = f"{rule}\t{text}"
    if new[key] > 0:
        new[key] -= 1
        print(f"{SCRIPT}:{no}: {rule}: {text}")
        status = 1
for key in sorted(stale.elements()):
    print(f"{BASELINE}: fixed, remove this entry: {key}")
    status = 1
print(f"lint-e2e: {sum(current.values())} accepted violations in {BASELINE}" if not status else
      "lint-e2e failed: fix the new violations; remove fixed entries from the baseline")
sys.exit(status)
PY
