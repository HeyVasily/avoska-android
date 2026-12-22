#!/usr/bin/env bash
# Synchronisation rules for the end-to-end launcher and device runner (docs/verification.md, "Rules for the script").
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
#   #@diagnostics  collects diagnostics; may read logs and run the live logcat stream
#   #@after        an after-the-fact claim for `refute`; may read logs, never a wait
# A function carries at most one of these tags; tags count only in comments.
#
# Rules:
#   sleep           sleep only inside the wait primitive
#   log-text        `logcat`, `LOGCAT` and `crash-coverage` appear only in comments and inside
#                   #@diagnostics and #@after functions. At run time those functions start with
#                   `log_source`, and wait_until (dev/device-wait.sh) fails the run when a poll
#                   reached one, however it was called
#   log-source      every #@diagnostics and #@after function starts with `log_source`
#   after-wait      never wait on an after-the-fact claim, also when the predicate is quoted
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
import ast, collections, os, re, sys
from pathlib import Path

mode = sys.argv[1]
SCRIPT = "dev/e2e-emulator.sh"
BASELINE = "dev/lint-e2e-baseline.txt"
FIXTURES = "dev/testdata/lint-e2e"
RULES = ("sleep", "log-text", "log-source", "after-wait", "tag-conflict", "pipe-early-exit", "observer-call",
         "observer-not", "untagged-wait")
LOG_TEXT = re.compile(r"logcat|LOGCAT|crash-coverage")
TAGS = ("observer", "wait", "diagnostics", "after")
WAITS = ("wait_for", "wait_until")


def strip_comment(line, quote):
    """Return code and carry open quotes across physical lines."""
    prev = " "
    escaped = False
    for i, c in enumerate(line):
        if escaped:
            escaped = False
        elif c == "\\" and quote != "'":
            escaped = True
        elif quote:
            if c == quote:
                quote = None
        elif c in "'\"":
            quote = c
        elif c == "#" and (prev.isspace() or prev in ";&|(") and not line[:i].endswith("$"):
            return line[:i].rstrip(), quote
        prev = c
    return line.rstrip(), quote


def parse(path):
    """Logical code lines (first line number, text, enclosing functions), heredoc body lines (line
    number, text, enclosing functions) and function tags."""
    raw = open(path, encoding="utf-8").read().split("\n")
    tags = collections.defaultdict(set)
    lines = []
    bodies = []
    stack = []  # (name, indent)
    heredoc = None
    pending = None
    quote = None
    previous_comment = ""
    for no, text in enumerate(raw, 1):
        if heredoc:
            if text.strip() == heredoc:
                heredoc = None
            else:
                bodies.append((no, text, [n for n, _ in stack]))
            continue
        m = re.match(r"^(\s*)([A-Za-z_]\w*)\(\)\s*\{", text) if not quote else None
        code, quote = strip_comment(text, quote)
        comment = text[len(code):].lstrip()
        if m:
            name = m.group(2)
            here = set(re.findall(r"#@(\w+)", comment + " " + previous_comment))
            tags[name] |= here
        previous_comment = comment if not code and comment.startswith("#") else ""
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
    return lines, bodies, tags


# refute <message> <observer...> is a one-shot negative claim at a barrier: counted as a call.
REFUTE = r"\brefute\s+(?:\"(?:[^\"\\]|\\.)*\"|'[^']*'|\S+)\s+"
CMD_START = r"(?:^|[;&|({!]|\$\(|\bthen\b|\belse\b|\bdo\b|\bif\b|\bwhile\b|\buntil\b|\btime\b)\s*"


def predicate(rest):
    """The function a wait or refute asks, looking through `not` and quotes."""
    words = re.match(r"""["']?([A-Za-z_]\w*)["']?(?:\s+["']?([A-Za-z_]\w*)["']?)?""", rest)
    if not words:
        return None
    return words.group(2) or "" if words.group(1) == "not" else words.group(1)


def check(path):
    lines, bodies, tags = parse(path)
    observers = {n for n, t in tags.items() if "observer" in t}
    afters = {n for n, t in tags.items() if "after" in t}
    log_functions = {n for n, t in tags.items() if t & {"diagnostics", "after"}}
    found = []
    for name in sorted(tags):
        both = [t for t in TAGS if t in tags[name]]
        if len(both) > 1:
            found.append(("tag-conflict", 0, f"{name} is tagged " + " and ".join("#@" + t for t in both)))
    for no, text, funcs in bodies:
        if LOG_TEXT.search(text) and not any(f in log_functions for f in funcs):
            found.append(("log-text", no, text.strip()))
    first = {}
    for no, code, funcs in lines:
        def tagged(tag):
            return any(tag in tags.get(f, ()) for f in funcs)

        def add(rule):
            found.append((rule, no, code.strip()))

        if not code.strip():
            continue
        defining = re.match(r"^\s*([A-Za-z_]\w*)\(\)\s*\{?", code)
        body = code[defining.end():] if defining else code
        if funcs and body.strip() and funcs[-1] not in first:
            first[funcs[-1]] = (no, body.strip())
        if re.search(CMD_START + r"sleep\b", code) and not tagged("wait"):
            add("sleep")
        if LOG_TEXT.search(code) and not any(f in log_functions for f in funcs):
            add("log-text")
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

    for name in sorted(log_functions):
        no, text = first.get(name, (0, ""))
        if not re.match(r"log_source\s*(?:$|;)", text):
            found.append(("log-source", no, f"{name} starts with: {text}"))
    return found


PY_RULES = ("py-sleep", "py-command", "py-log")
DIAGNOSTICS = {"start_log_record", "log_texts", "verify_crash_buffer", "collect_diagnostics"}


def check_python(path):
    results = []

    class Lint(ast.NodeVisitor):
        function = ""

        def add(self, rule, node, message):
            results.append((rule, node.lineno, message))

        def visit_FunctionDef(self, node):
            previous = self.function
            self.function = node.name
            if node.name in DIAGNOSTICS:
                first = node.body[0]
                if not isinstance(first, ast.Expr) or ast.unparse(first.value) != "self.log_access()":
                    self.add("py-log", node, "diagnostics must start with the runtime log guard")
            self.generic_visit(node)
            self.function = previous

        def visit_Import(self, node):
            if any(name.name == "subprocess" for name in node.names):
                self.add("py-command", node, "use the bounded waits command wrapper")

        def visit_ImportFrom(self, node):
            if node.module == "subprocess":
                self.add("py-command", node, "use the bounded waits command wrapper")
            if node.module == "time" and any(name.name == "sleep" for name in node.names):
                self.add("py-sleep", node, "sleep only in the wait primitive")

        def visit_Call(self, node):
            name = ast.unparse(node.func)
            if name in {"time.sleep", "sleep", "asyncio.sleep"}:
                self.add("py-sleep", node, "sleep only in the wait primitive")
            if name == "waits.run" and not any(arg.arg == "timeout" for arg in node.keywords):
                self.add("py-command", node, "set a timeout for each command")
            if name == "waits.start" and self.function != "start_log_record":
                self.add("py-command", node, "long-lived processes run in the launcher or diagnostics")
            self.generic_visit(node)

        def visit_Constant(self, node):
            if isinstance(node.value, str) and LOG_TEXT.search(node.value) and self.function not in DIAGNOSTICS:
                self.add("py-log", node, "log reads belong in guarded diagnostics")

    Lint().visit(ast.parse(Path(path).read_text(), filename=str(path)))
    return results


status = 0
if mode == "--self-test":
    for kind in ("bad", "good"):
        files = sorted(os.listdir(os.path.join(FIXTURES, kind)))
        if not files:
            print(f"no {kind} fixtures"); status = 1
        for f in files:
            path = os.path.join(FIXTURES, kind, f)
            issues = check_python(path) if path.endswith(".py") else check(path)
            rules = {r for r, _, _ in issues}
            if kind == "bad":
                rule = os.path.splitext(f)[0].split("--")[0]
                if rule not in (*RULES, *PY_RULES):
                    print(f"{path}: not named after a rule"); status = 1
                elif rule not in rules:
                    print(f"{path}: expected a {rule} violation, found {sorted(rules) or 'none'}"); status = 1
            elif rules:
                for rule, no, text in issues:
                    print(f"{path}:{no}: unexpected {rule}: {text}")
                status = 1
    print("lint-e2e self-test " + ("failed" if status else "passed"))
    sys.exit(status)

for path in sorted(Path("dev/e2e").glob("*.py")):
    if path.name.startswith("test_"):
        continue
    for rule, no, text in check_python(path):
        print(f"{path}:{no}: {rule}: {text}")
        status = 1

found = check(SCRIPT)
current = collections.Counter(f"{r}\t{t}" for r, _, t in found)
if mode == "--write-baseline":
    with open(BASELINE, "w", encoding="utf-8") as out:
        out.write("# Accepted violations of dev/lint-e2e.sh: rule<TAB>line. It may only shrink.\n")
        for key in sorted(current.elements()):
            out.write(key + "\n")
    print(f"{sum(current.values())} violations written to {BASELINE}")
    sys.exit(status)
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
