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
# A function carries at most one of these tags, and tags count only in comments.
# Commands are found at command positions: after assignment prefixes, `!`, `command` and
# `timeout`, as the operand of `not`, as the predicate of a wait or `refute`, and inside command
# substitutions. Other text in quotes is neither a call nor a log read.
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
            here = set(re.findall(r"#@(\w+)", text[len(strip_comment(text)):]))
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


# Words that run the next word as the command.
PREFIXES = ("!", "time", "command", "exec", "builtin", "then", "else", "do", "if", "while", "until", "elif")


def matching(code, i, open_, close):
    """Index of the bracket closing code[i] (an opening bracket), skipping quotes; len(code) if none."""
    depth, quote, j = 0, None, i
    while j < len(code):
        c = code[j]
        if quote:
            if c == "\\" and quote == '"':
                j += 1
            elif c == quote:
                quote = None
        elif c in "'\"":
            quote = c
        elif c == "\\":
            j += 1
        elif c == open_:
            depth += 1
        elif c == close:
            depth -= 1
            if depth == 0:
                return j
        j += 1
    return len(code)


def commands(code):
    """The simple commands on a line, each a list of words with quotes removed. Command
    substitutions, also inside double quotes, are commands of their own; text inside quotes is
    never a command."""
    out, words, cur, has = [], [], [], False

    def end_word():
        nonlocal cur, has
        if has:
            words.append("".join(cur))
        cur, has = [], False

    def end_command():
        nonlocal words
        end_word()
        if words:
            out.append(words)
        words = []

    def substitution(i):
        """At code[i] == '$': handles $( ), $(( )) and ${ }; returns the index after it."""
        if code.startswith("$((", i):
            j = matching(code, i + 1, "(", ")")
            cur.append(code[i:j + 1])
            return j + 1
        if code.startswith("$(", i):
            j = matching(code, i + 1, "(", ")")
            out.extend(commands(code[i + 2:j]))
            cur.append("$(...)")
            return j + 1
        if code.startswith("${", i):
            j = matching(code, i + 1, "{", "}")
            cur.append(code[i:j + 1])
            return j + 1
        cur.append("$")
        return i + 1

    i = 0
    while i < len(code):
        c = code[i]
        if c in " \t":
            end_word()
        elif c == "'":
            j = code.find("'", i + 1)
            j = len(code) if j < 0 else j
            cur.append(code[i + 1:j])
            has = True
            i = j
        elif c == '"':
            has = True
            i += 1
            while i < len(code) and code[i] != '"':
                if code[i] == "\\":
                    cur.append(code[i:i + 2])
                    i += 2
                elif code[i] == "$":
                    i = substitution(i)
                elif code[i] == "`":
                    j = code.find("`", i + 1)
                    j = len(code) if j < 0 else j
                    out.extend(commands(code[i + 1:j]))
                    i = j + 1
                else:
                    cur.append(code[i])
                    i += 1
        elif c == "$":
            has = True
            i = substitution(i)
            continue
        elif c == "`":
            j = code.find("`", i + 1)
            j = len(code) if j < 0 else j
            out.extend(commands(code[i + 1:j]))
            has = True
            i = j
        elif c == "\\":
            cur.append(code[i + 1:i + 2])
            has = True
            i += 1
        elif c == "&" and cur and cur[-1] in "<>":
            cur.append(c)
        elif c in ";&|()" or (c in "{}" and not has and (i + 1 == len(code) or code[i + 1] in " \t;")):
            end_command()
        elif c in "<>" and code.startswith("<<<", i):
            end_word()
            i += 3
            continue
        else:
            cur.append(c)
            has = True
        i += 1
    end_command()
    return out


def command_words(words):
    """The words from the command name on: assignment prefixes, redirections, `!`, `time`,
    `command` and `timeout` with its options are skipped."""
    i = 0
    while i < len(words):
        w = words[i]
        if re.match(r"^[A-Za-z_]\w*(\[[^]]*\])?\+?=", w) or w in PREFIXES:
            i += 1
        elif re.match(r"^\d*[<>]", w):
            i += 1 if re.search(r"[<>&]$", w) is None else 2
        elif w == "timeout":
            i += 1
            while i < len(words) and words[i].startswith("-"):
                i += 2 if words[i] in ("-k", "-s") else 1
            i += 1
        else:
            return words[i:]
    return []


def predicate_of(cmd):
    """The function a wait or refute asks, looking through `not`."""
    at = {"wait_for": 3, "wait_until": 3, "refute": 2}.get(cmd[0])
    if at is None or len(cmd) <= at:
        return None
    if cmd[at] == "not":
        return cmd[at + 1] if len(cmd) > at + 1 else ""
    return cmd[at]


def called(cmd):
    """Functions a command runs: its name, the operand of `not`, a wait's or refute's predicate."""
    names = [cmd[0]]
    if cmd[0] == "not" and len(cmd) > 1:
        names.append(cmd[1])
    pred = predicate_of(cmd)
    if pred:
        names.append(pred)
    return names


def log_read(cmd):
    """'dump', 'live' or None: what the command reads of the log."""
    if cmd[0] == "adb":
        args = " ".join(cmd[1:])
        m = re.search(r"\blogcat\b(.*)", args)
        if m:
            if re.search(r"(?:^|\s)-[A-Za-z]*d\b", m.group(1)):
                return "dump"
            if not re.search(r"(?:^|\s)-[A-Za-z]*c\b", m.group(1)):
                return "live"
    if cmd[0] not in ("echo", "printf", "log") and any(
            re.search(r"\$\{?LOGCAT\b(?!_)|logcat-stream\.txt", w) for w in cmd[1:]):
        return "live"
    return None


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
        in_observer = any(f in observers for f in funcs)
        for words in commands(body):
            negated = "!" in words[:1]
            cmd = command_words(words)
            if not cmd:
                continue
            if funcs:
                calls[funcs[-1]].update(called(cmd))
            read = log_read(cmd)
            if read and funcs:
                reads[funcs[-1]].add(read)
            if cmd[0] == "sleep" and not tagged("wait"):
                add("sleep")
            if read == "dump" and not (tagged("diagnostics") or tagged("after")):
                add("logcat-d")
            if read == "live" and not tagged("diagnostics"):
                add("live-logcat")
            if negated and cmd[0] in observers:
                add("observer-not")
            pred = predicate_of(cmd)
            if not (in_observer or tagged("wait")):
                if cmd[0] in observers or (cmd[0] == "refute" and pred in observers):
                    add("observer-call")
            if pred is None or tagged("wait"):
                continue
            waits = cmd[0] != "refute"
            if waits and pred in afters:
                add("after-wait")
            elif pred not in observers and (waits or pred not in afters):
                add("untagged-wait")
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

    # log-wait: what an observer reaches through its calls.
    for name in sorted(observers):
        seen, todo = set(), [name]
        while todo:
            f = todo.pop()
            if f in seen:
                continue
            seen.add(f)
            todo.extend(c for c in calls[f] if c in tags or c in calls)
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
