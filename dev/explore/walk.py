"""Opens every debug scene and walks the app at random on an emulator (docs/verification.md, "Exploratory checks").

  python3 -B -m dev.explore.walk --apk APK --screens APK [--scenes all|none|NAME,...] [--seed N [--episode N]] [--minutes N]

Both run on the demo engine. Every scene opens in light, turns dark while it is open and closes
with Back. An episode of the walk starts at a random scene and takes random actions. Each random
choice comes from the seed and the episode, so --seed and --episode repeat one.

After every action the screen must be readable, the app's process alive without a crash or an
"isn't responding" dialog, and something on the app's screen must react to a tap. At the end
Back must leave the app. Findings, with their actions and replay, are in .build/explore/.
"""

import argparse
from collections import Counter
import os
from pathlib import Path
import random
import re
import secrets
import shutil
import sys
import time
import traceback

from dev.e2e.device import DEV, PKG, Device, Failure, negate, waits
from dev.e2e.screen import ScreenReader
from dev.e2e.ui import UI
from dev.explore.findings import finding, write_verdict

HOOKS = DEV.parent / "app/src/debug/java/app/avoska/DebugHooks.kt"
OUT = DEV.parent / ".build/explore"
STEPS = 25
# Files, a screen of Settings, its dialog and the keyboard are four; a deep walk adds some.
BACKS = 15
MAX_FINDINGS = 5
ACTIONS = {"tap": 70, "back": 8, "swipe": 8, "type": 8, "home": 3, "kill": 60}
TEXTS = ("co", "a/b", "..", "Notes.pdf", "0", "x" * 80)
# The reset ends the demo: Android clears the app's data and stops it.
RESET_QUESTION, RESET_BUTTON = "Reset now?", "Reset"
# Back closes this question and keeps the edits, so only its answer leads out.
DISCARD_QUESTION = "Discard changes?"
LAUNCHERS = {"com.android.launcher3", "com.google.android.apps.nexuslauncher"}


class Broken(Exception):
    """The app broke an invariant."""

    def __init__(self, kind, message):
        super().__init__(message)
        self.kind = kind


class Interrupted(Exception):
    """Another app's dialog covers the screen, so this run says nothing about ours."""


def scene_names():
    block = re.search(r"val scenes = listOf\((.*?)\n    \)", HOOKS.read_text(), re.DOTALL)[1]
    names = re.findall(r'"([a-z0-9-]+)"', re.sub(r"//.*", "", block))
    if len(names) < 50 or len(names) != len(set(names)):
        raise Failure(f"read {len(names)} scenes from {HOOKS.name}")
    return names


def crash_message(dump):
    """What crashed and the app's first frame, without the values in the exception's message."""
    lines = [line.split(": ", 1)[-1].strip() for line in dump.splitlines()]
    cause = next((line for line in lines if re.match(r"[\w.$]+(?:Exception|Error)\b", line)), None)
    if cause is None:
        cause = next((line for line in lines if re.match(r"panic:|fatal error:|signal \d+", line)), "crash")
    frame = next((line for line in lines if re.match(r"at app\.avoska\.", line)), "")
    return " ".join(filter(None, [re.match(r"[\w.$]+|.*", cause)[0], re.sub(r"\(.*", "", frame)]))


class Explorer:
    def __init__(self, options):
        self.options = options
        self.device = Device(OUT)
        self.waits = waits.Waits(OUT / "waits.jsonl")
        self.screen = ScreenReader(self.device, self.log)
        self.ui = UI(self.device, self.wait, self.log, self.screen.read)
        self.found = []
        self.actions = Counter()
        self.trail = []

    def log(self, message):
        print(message, flush=True)
        with (OUT / "result.txt").open("a") as out:
            print(message, file=out)

    def wait(self, seconds, what, observer, *args):
        return self.waits.wait(seconds, what, lambda: observer(*args))

    def setup(self):
        device, wait = self.device, self.wait
        wait(600, "the emulator settles after boot", device.settled)
        wait(600, "System UI ready", device.system_ui_ready)
        wait(30, "a navigation bar sized for this display", device.navigation_bar_ready)
        device.adb("uninstall", PKG)
        device.require("install", "-t", self.options.apk, timeout=300)
        os.environ["SCREENS_APK"] = self.options.screens
        self.screen.start()
        wait(60, "the screen reader answers", self.ui.dump)
        for permission in ("CAMERA", "POST_NOTIFICATIONS"):
            device.shell("pm", "grant", PKG, f"android.permission.{permission}")

    # ---------------------------------------------------------------- the app's state

    def look(self):
        """Reads the screen and checks it; whether the app is on it."""
        ok, last = self.waits.until(60, "the screen can be read", self.ui.dump)
        self.check_process()
        if not ok:
            raise Broken("SCREEN", f"the screen cannot be read for 60 s; last observation: {last}")
        ours = self.ui.nodes[0].get("package") == PKG
        if ours and not self.targets(fenced=True):
            raise Broken("DEAD END", "nothing on the screen reacts to a tap")
        return ours

    def check_process(self):
        pid = self.device.read(f"pidof {PKG} || true")
        if pid is not None and pid != self.pid:
            raise Broken("CRASH", "the app's process ended on its own")

    def label(self, node):
        return next((text for child in node.iter("node") for text in (child.get("text"), child.get("content-desc")) if text), "")

    def targets(self, fenced=False):
        nodes = [node for node in self.ui.nodes if node.get("clickable") == "true" and node.get("enabled") == "true"
                 and node.get("bounds") != "[0,0][0,0]"]
        if not fenced and RESET_QUESTION in self.ui.texts:
            nodes = [node for node in nodes if self.label(node) != RESET_BUTTON]
        return nodes

    # ---------------------------------------------------------------- actions

    def open(self, scene, flags="0x10200000"):
        """Brings the app back as the launcher does. Only a new process gets the scene, which puts it
        on the demo engine; a second setup of the scene in the same process would fail."""
        new = not self.pid
        self.device.shell("am", "start", "-W", "-a", "android.intent.action.MAIN", "-c", "android.intent.category.LAUNCHER",
                          "-f", flags, "-n", f"{PKG}/.MainActivity", *(("--es", "scene", scene) if new else ()))
        if new:
            self.wait(60, "the app has a process", self.has_process)

    def has_process(self):
        self.pid = self.device.read(f"pidof {PKG} || true")
        return None if self.pid is None else bool(self.pid)

    def start(self, scene):
        self.trail = [f"open {scene}"]
        self.marker = f"explore-{secrets.token_hex(8)}"
        self.device.shell("am", "force-stop", PKG)
        self.pid = ""
        status, _ = waits.run(["python3", "-I", str(DEV / "crash-coverage.py"), "mark", self.marker], timeout=90)
        if status != 0:
            raise Failure("could not mark the crash buffer")
        # In a new task: another app's screen can lie on top of the old one.
        self.open(scene, "0x10008000")
        if not self.look():
            raise Broken("SCENE", "the scene is not on the screen")

    def act(self, rng, scene):
        targets = self.targets()
        fields = [node for node in targets if node.get("class") == "android.widget.EditText"]
        kinds = {kind: weight for kind, weight in ACTIONS.items()
                 if not (kind == "tap" and not targets or kind == "type" and not fields)}
        kind = rng.choices(list(kinds), list(kinds.values()))[0]
        self.actions[kind] += 1
        if kind in ("tap", "type"):
            node = rng.choice(fields if kind == "type" else targets)
            text = rng.choice(TEXTS) if kind == "type" else ""
            self.trail.append(f"{kind} {self.label(node)!r} {node.get('bounds')} {text}".rstrip())
            self.ui.tap_node(node)
            if text:
                self.look()
                self.ui.act("input", "text", text)
        elif kind == "swipe":
            up = rng.random() < 0.7
            self.trail.append("swipe up" if up else "swipe down")
            x, y = (int(v) // 2 for v in re.findall(r"\d+", self.ui.nodes[0].get("bounds"))[2:])
            low, high = y * 7 // 5, y * 3 // 5
            self.ui.act("input", "swipe", *map(str, (x, low, x, high, 300) if up else (x, high, x, low, 300)))
        elif kind == "back":
            self.trail.append("back")
            self.ui.key("BACK")
        else:
            self.trail.append("home, end of the process, return" if kind == "kill" else "home, return")
            self.ui.key("HOME")
            self.wait(20, "the app left the screen", negate(self.ui.avoska_on_top))
            self.check_process()
            if kind == "kill":
                self.device.app_read("kill", "-9", self.pid)
                self.wait(20, "the process ended", self.process_gone)
                self.pid = ""
            self.open(scene)

    def process_gone(self):
        """Activity Manager has dropped the process. `pidof` loses it earlier, and a start sent in
        between goes to the dead process and ends with the app's task removed."""
        dump = self.device.dump("dumpsys activity processes")
        return None if dump is None else f" {self.pid.strip()}:{PKG}/" not in dump

    def leave(self):
        """Back leads out of the app within BACKS presses."""
        for _ in range(BACKS):
            if not self.look():
                return
            if DISCARD_QUESTION in self.ui.texts:
                self.trail.append("discard")
                self.ui.tap("Discard")
            else:
                self.trail.append("back")
                self.ui.key("BACK")
        if self.look():
            raise Broken("BACK", "Back does not lead out of the app")

    def return_to_app(self, scene):
        """From another app's screen with Back, from the launcher as a user does."""
        for _ in range(3):
            if self.ui.nodes[0].get("package") in LAUNCHERS:
                break
            self.trail.append("back from another app")
            self.ui.key("BACK")
            if self.look():
                return
        self.trail.append("return")
        self.open(scene)
        if not self.look():
            raise Broken("SCENE", "the app does not come back to the screen")

    # ---------------------------------------------------------------- runs

    def visit(self, scene):
        self.device.shell("cmd", "uimode", "night", "no")
        self.start(scene)
        self.trail.append("dark theme")
        self.device.shell("cmd", "uimode", "night", "yes")
        if not self.look():
            raise Broken("SCENE", "the scene closed when the theme changed")
        self.leave()

    def episode(self, seed, number, scenes):
        rng = random.Random(f"{seed}:{number}")
        scene = rng.choice(scenes)
        self.start(scene)
        for _ in range(STEPS):
            self.act(rng, scene)
            if not self.look():
                self.return_to_app(scene)
        self.leave()

    def judge(self, name, replay, run, *args):
        """Runs one scene or episode and records what it broke. False: it was interrupted."""
        broken = None
        try:
            try:
                run(*args)
            except Failure as error:
                self.crashes()
                if "system dialog is showing" in str(error):
                    if PKG not in str(error):
                        raise Interrupted(str(error)) from error
                    raise Broken("ANR" if "Not Responding" in str(error) else "CRASH", str(error)) from error
                raise
            except waits.Timeout as error:
                self.crashes()
                raise Broken("STUCK", str(error)) from error
            except Broken:
                self.crashes()
                raise
            self.crashes()
        except Broken as error:
            broken = finding(error.kind, name, str(error), replay)
            self.found.append(broken)
        except Interrupted as error:
            self.log(f"INTERRUPTED {replay}: {error}")
            self.device.read("am broadcast -a android.intent.action.CLOSE_SYSTEM_DIALOGS")
            return False
        with (OUT / "trails.txt").open("a") as out:
            print(f"{'BROKEN' if broken else 'ok'} {replay}\n  " + "\n  ".join(self.trail), file=out)
        if broken:
            self.evidence(broken)
        return True

    def crashes(self):
        """Fails on a crash of the app since start()."""
        path = OUT / "crash.txt"
        path.write_text(self.device.require("logcat", "-d", "-b", "crash", "-v", "epoch").replace("\r", ""))
        status, out = waits.run(["python3", "-I", str(DEV / "crash-coverage.py"), "check", str(path), self.marker, PKG], timeout=30)
        if status == 1:
            raise Broken("CRASH", crash_message(path.read_text().rpartition(self.marker)[2]))
        if status != 0:
            raise Failure(f"crash buffer check failed: {out.strip()}")

    def evidence(self, broken):
        self.log(f"BROKEN {broken['kind']} in {broken['invariant']}: {broken['message']}\n  "
                 + "\n  ".join(self.trail) + f"\n  replay: {broken['replay']}")
        prefix = OUT / f"finding-{len(self.found)}"
        status, png = self.device.adb("exec-out", "screencap", "-p", binary=True)
        if status == 0:
            prefix.with_suffix(".png").write_bytes(png)
        for source, name in ((OUT / "ui.xml", ".xml"), (OUT / "crash.txt", "-crash.txt")):
            if source.exists():
                shutil.copy(source, f"{prefix}{name}")
        status, log = self.device.adb("logcat", "-d", "-t", "3000")
        if status == 0:
            Path(f"{prefix}-logcat.txt").write_text(log)

    def run(self):
        options, scenes = self.options, scene_names()
        chosen = {"all": scenes, "none": []}.get(options.scenes) if options.scenes in ("all", "none") else options.scenes.split(",")
        if not set(chosen) <= set(scenes):
            raise Failure(f"unknown scenes: {sorted(set(chosen) - set(scenes))}")
        self.setup()
        command = "bash dev/walk.sh"
        judged = 0
        start = time.monotonic()
        for scene in chosen:
            if len(self.found) < MAX_FINDINGS:
                judged += self.judge("scenes", f"{command} --scenes {scene} --minutes 0", self.visit, scene)
        self.log(f"scenes: {judged} of {len(chosen)} judged in {time.monotonic() - start:.0f} s")
        if judged < len(chosen) and not self.found:
            raise Failure("not every scene was judged")
        self.device.shell("cmd", "uimode", "night", "no")
        if options.minutes == 0:
            return
        seed = options.seed if options.seed is not None else secrets.randbelow(10**9)
        self.log(f"walk: seed {seed}, {STEPS} actions an episode")
        episodes = [options.episode] if options.episode is not None else range(1, 1000)
        judged, start = 0, time.monotonic()
        for number in episodes:
            if len(self.found) >= MAX_FINDINGS or time.monotonic() - start > options.minutes * 60:
                break
            judged += self.judge("walk", f"{command} --scenes none --seed {seed} --episode {number}", self.episode, seed, number, scenes)
        self.log(f"walk: {judged} episodes in {time.monotonic() - start:.0f} s, actions {dict(self.actions)}")
        if not judged and not self.found:
            raise Failure("no episode of the walk was judged")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--apk", required=True)
    parser.add_argument("--screens", required=True)
    parser.add_argument("--scenes", default="all")
    parser.add_argument("--seed", type=int)
    parser.add_argument("--episode", type=int)
    parser.add_argument("--minutes", type=float, default=10, help="how long new episodes start; 0 for no walk")
    options = parser.parse_args()
    if options.episode is not None and options.seed is None:
        parser.error("--episode needs --seed")
    if OUT.parent.is_symlink() or OUT.is_symlink():
        parser.error("refusing to clean a symlinked output path")
    shutil.rmtree(OUT, ignore_errors=True)
    OUT.mkdir(parents=True)
    explorer = Explorer(options)
    try:
        explorer.run()
    except (Failure, waits.Timeout) as error:
        explorer.found.append(finding("HARNESS", "walk", str(error), "bash dev/walk.sh"))
        explorer.log(f"FAILED: {error}")
    except Exception:
        explorer.found.append(finding("HARNESS", "walk", traceback.format_exc().strip().splitlines()[-1], "bash dev/walk.sh"))
        raise
    finally:
        explorer.screen.stop()
        write_verdict(OUT / "walk.verdict.json", explorer.found)
    explorer.log(f"EXPLORE {'FAILED' if explorer.found else 'PASSED'}: {len(explorer.found)} findings")
    return 1 if explorer.found else 0


if __name__ == "__main__":
    sys.exit(main())
