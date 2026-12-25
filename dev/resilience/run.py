"""Resilience run: one seed on one emulator. Started by dev/resilience.sh, which builds the app and
the peer; see docs/verification.md, "Resilience suite".

  python3 dev/resilience/run.py --seed N --rounds R --apk APK --viewer TEST_APK --peer PEER_BINARY --out DIR
  python3 dev/resilience/run.py --check SNAPSHOT.json   (the invariants on a saved snapshot)

A run pairs the debug app with a host peer, then plays R rounds: a burst of seeded steps while a
transfer is in flight, heal, converge with Sync, and a checkpoint of every invariant (oracle.py).
A failure prints the seed, the round, the invariant and the replay command.
"""

import argparse
from collections import Counter
import contextlib
import json
import os
from pathlib import Path
import random
import shlex
import sys
import time
import traceback
from urllib.parse import unquote

sys.dont_write_bytecode = True
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

import device  # noqa: E402
import oracle  # noqa: E402
import relay  # noqa: E402
import replay  # noqa: E402
import scale  # noqa: E402
import scenario  # noqa: E402
import waits  # noqa: E402
from device import PKG, adb, shell  # noqa: E402
from peer import SEND_KBPS, Peer, PeerExited, PortInUse  # noqa: E402

FOLDER = scenario.FOLDER_ID
CONVERGE_SYNCS = 8
FILLER = "/data/local/tmp/avoska-resilience-disk-fill"
DISK_HEADROOM = 8 * 1024 * 1024
# The peer's rate during the power states, so that one transfer outlasts them all.
POWER_SEND_KBPS = 256
# What round one injects beside its burst: the power states, the storage and network cases, and a
# network loss and a kill while a change from the phone is held in its switch, and a kill in a
# deletion that then goes out from a full phone.
FIRST_ROUND_FAULTS = ("reboot", "Doze", "Battery Saver", "restricted standby bucket", "full disk",
                      "mobile data only", "storage low", "network loss", "kill", "kill",
                      "deletion on a full phone")


class Failure(Exception):
    """A red run: `kind` is INVARIANT, STUCK or HARNESS."""

    def __init__(self, kind, invariant, message):
        super().__init__(message)
        self.kind = kind
        self.invariant = invariant


def planned_faults(burst, first):
    """The faults of a round, each as often as the plan has it."""
    names = {"kill": "kill", "wifi_off": "network loss"}
    return Counter([names[step["op"]] for step in burst if step["op"] in names] + list(FIRST_ROUND_FAULTS if first else ()))


class Run:
    def __init__(self, args):
        self.args = args
        self.out = args.out
        self.seed = args.seed
        self.scenario = replay.plan_for(args.trace) if args.trace else scenario.generate(self.seed, args.rounds)
        self.attempted = set()
        self.model = scenario.Model(self.seed)
        self.w = waits.Waits(os.path.join(self.out, "waits.jsonl"))
        self.probe = device.Probe()
        self.logcat = device.Logcat(os.path.join(self.out, "logcat-stream.txt"))
        self.peer = Peer(args.peer, os.path.join(self.out, "peer-run"), args.bind_ip, args.host_ip,
                         os.path.join(self.out, "peer.log"),
                         send_kbps=24 * 1024 if args.profile == "large" else SEND_KBPS)
        self.phone_id = None
        self.servers = None
        self.round = 0
        self.t0 = time.monotonic()
        self.disrupted = 0
        self.offline = False
        self.faults = {}
        self.api = None
        self.request_history_id = None
        self.standby_setup_failure = None
        self.progress = None

    # ------------------------------------------------------------------ output
    def log(self, text):
        print(text, flush=True)
        with open(os.path.join(self.out, "result.txt"), "a", encoding="utf-8") as f:
            f.write(text + "\n")

    def trace(self, **event):
        event = {"t": round(time.monotonic() - self.t0, 3), "round": self.round, **event}
        with open(os.path.join(self.out, "trace.jsonl"), "a", encoding="utf-8") as f:
            f.write(json.dumps(event, ensure_ascii=False) + "\n")

    def injected(self, fault, **evidence):
        """Counts a fault of this round, called only once the device or the peer showed that it happened."""
        self.faults.setdefault(self.round, Counter())[fault] += 1
        self.trace(op="fault", fault=fault, **evidence)

    def require_faults(self, burst):
        """A round that did not inject every planned fault proves nothing about them."""
        planned, done = planned_faults(burst, self.round == 1), self.faults.get(self.round, Counter())
        if planned != done:
            raise Failure("HARNESS", None, "the round did not inject its planned faults: "
                          f"planned {dict(planned)}, injected {dict(done)}")

    def replay(self):
        """The seed reproduces the plan and every file's bytes; which file a step aimed at "the
        file being downloaded" hits depends on the staging the phone shows, as the trace records."""
        api = f"E2E_API={self.api} " if self.api else ""
        options = f"--profile {self.args.profile} --seed {self.seed} --rounds {self.args.rounds}"
        if self.args.trace:
            options = "--trace replay-plan.json"
        if self.args.profile == "relay":
            return f"E2E_CONNECTED=1 bash dev/resilience.sh {options}"
        return f"{api}bash dev/resilience.sh {options}"

    def attempted_prefix(self):
        return replay.initial_trace(self.seed, self.args.rounds, self.round, self.attempted)

    def save_progress(self, phase):
        self.progress = {
            "trace": self.attempted_prefix(), "phase": phase, "replay": self.replay(),
        }
        replay.atomic_json(Path(self.out) / "progress.json", self.progress)

    def wait(self, limit, what, observer, kind="STUCK"):
        previous = self.progress
        if previous:
            self.progress = dict(previous, wait=what)
            replay.atomic_json(Path(self.out) / "progress.json", self.progress)
        try:
            last = self.w.wait(limit, what, observer)
        except waits.Timeout as e:
            raise Failure(kind, None, str(e)) from None
        if previous:
            self.progress = previous
            replay.atomic_json(Path(self.out) / "progress.json", self.progress)
        return last

    # ------------------------------------------------------------------ observations
    @staticmethod
    def equals(value, want):
        """An observer's answer: unknown (None) when the read failed, else whether it matches."""
        return None if value is None else value == want

    # ------------------------------------------------------------------ peer
    def scan(self):
        if not self.peer.scan(FOLDER):
            raise Failure("HARNESS", None, "the peer's scan failed")

    def expected_index(self):
        return {p: {"size": e["size"], "mtime": e["mtime"]} for p, e in self.model.files.items()}

    def setup_peer(self, fixture=None, file_count=None):
        try:
            self.peer.start(self.wait)
        except (PeerExited, PortInUse) as e:
            raise Failure("HARNESS", None, str(e)) from None
        self.peer.device_id = self.peer.rest("GET", "/rest/system/status")["myID"]
        self.peer.rest("PATCH", f"/rest/config/devices/{self.peer.device_id}", {"name": "Resilience computer"})
        if fixture is None:
            for f in self.scenario["initial"]:
                path = self.model.new_path(f)
                self.peer.write(path, *self.model.install(path, f["content"], f["size"]))
            target = None
        else:
            target = fixture(Path(self.peer.folder))
        self.peer.rest("PUT", f"/rest/config/folders/{FOLDER}", {
            "id": FOLDER, "label": scenario.FOLDER_LABEL, "path": self.peer.folder, "type": "sendreceive",
            "fsWatcherEnabled": False, "rescanIntervalS": 0,
        })
        if fixture is None:
            self.wait(60, "the peer indexed the initial folder",
                      lambda: self.equals(self.peer.index(FOLDER), self.expected_index()), "HARNESS")
        else:
            def indexed():
                status = self.peer.status(FOLDER)
                if status is None:
                    return None, "no folder status"
                return status.get("state") == "idle" and status.get("localFiles") == file_count, str(status)
            self.wait(300, f"the peer finished scanning all {file_count} files", indexed, "HARNESS")
        self.log(f"peer: device {self.peer.device_id}, {self.peer.address}, {file_count or len(self.model.files)} files")
        return target

    # ------------------------------------------------------------------ device
    def setting(self, namespace, key, value):
        shell(f"settings put {namespace} {key} {value}")
        got = (shell(f"settings get {namespace} {key}") or "").strip()
        if got != value:
            raise Failure("HARNESS", None, f"device setting {namespace} {key} reads {got!r} after setting {value!r}")

    def setup_device(self):
        def booted():
            out = shell("getprop sys.boot_completed")
            return self.equals(None if out is None else out.strip(), "1")
        self.wait(600, "the emulator has booted", booted, "HARNESS")
        for key in ("window_animation_scale", "transition_animation_scale", "animator_duration_scale"):
            self.setting("global", key, "0")
        self.setting("global", "stay_on_while_plugged_in", "7")
        if self.args.trace:
            shell("svc wifi enable")
            self.wait(30, "the replay starts with Wi-Fi enabled", lambda: device.wifi_on(), "HARNESS")
        shell("input keyevent KEYCODE_WAKEUP")
        shell("wm dismiss-keyguard")
        self.api = (shell("getprop ro.build.version.sdk") or "").strip() or None
        self.log(f"device: {(shell('getprop ro.build.fingerprint') or '').strip()}, API {self.api}, "
                 f"PAGE_SIZE {(shell('getconf PAGE_SIZE') or '').strip()}; replay: {self.replay()}")
        adb("uninstall", PKG)
        rc, out = adb("install", "-t", self.args.apk, timeout=300)
        if rc != 0:
            raise Failure("HARNESS", None, f"the debug APK did not install: {out.strip()[-300:]}")
        shell(f"pm grant {PKG} android.permission.POST_NOTIFICATIONS")
        self.prepare_logs()
        self.logcat.start()
        if self.servers:
            ok, detail = self.command("privateNetworkServers", discovery=self.servers.phone_discovery,
                                      relay=self.servers.phone_relay)
            if not ok:
                raise Failure("HARNESS", None, f"custom network servers: {detail}")
        self.open_app()
        self.wait(90, "the state probe shows Syncthing running",
                  self.probe.holds(lambda d: d["engine"]["running"] and d["engine"]["starts"] > 0))
        history = download_request_history(self.probe.last)
        if history is None:
            raise Failure("HARNESS", None, "the debug probe has no download request journal at launch")
        self.request_history_id = history["id"]

        def identified():
            self.phone_id, detail = device.phone_id()
            return (True if self.phone_id is not None else None), detail
        self.wait(30, "the phone's Syncthing REST API reports its device ID", identified, "HARNESS")
        self.log(f"phone: device {self.phone_id}")
        # Everything on any network: the API 34 image keeps cellular as its default network, since
        # it cannot validate its Wi-Fi, and the default levels would hold large files back there.
        ok, detail = self.command("syncLevels", changes="EVERYWHERE", large="EVERYWHERE")
        if not ok:
            raise Failure("HARNESS", None, f"syncLevels: {detail}")

    def prepare_logs(self):
        if adb("logcat", "-b", "crash", "-G", "1M")[0] != 0:
            raise Failure("HARNESS", None, "could not size the crash log buffer to 1M")
        if adb("logcat", "-b", "main,system,crash", "-c")[0] != 0:
            raise Failure("HARNESS", None, "could not clear the device log buffers before starting the app")
        self.crash_cursor = device.crash_log_cursor()
        if self.crash_cursor is None:
            raise Failure("HARNESS", None, "could not establish crash log coverage before starting the app")

    def open_app(self):
        """Starts the activity until it has focus. A start right after a kill can reach the dead
        task, which Android then removes, so a start that does not bring the app up is repeated."""
        for attempt in range(1, 4):
            shell(f"am start -W -n {PKG}/.MainActivity", timeout=60)
            ok, last = self.w.until(15, f"Avoska has focus (start {attempt})", device.app_on_top)
            if ok:
                return
        raise Failure("STUCK", None, f"Avoska did not get focus after 3 starts; last observation: {last}")

    def command(self, method, **extras):
        """Runs an engine command once it answers; returns its (ok, detail)."""
        answer = {}

        def observe():
            ok, detail = device.command(method, **extras)
            answer["v"] = (ok, detail)
            return (None if ok is None else True), detail
        self.wait(30, f"the engine answers {method}", observe, "HARNESS")
        return answer["v"]

    def pair(self):
        p = self.peer
        p.rest("PUT", f"/rest/config/devices/{self.phone_id}", {"deviceID": self.phone_id, "name": "Resilience phone", "addresses": ["dynamic"]})
        p.rest("PATCH", f"/rest/config/folders/{FOLDER}", {"devices": [{"deviceID": p.device_id}, {"deviceID": self.phone_id}]})
        ok, detail = self.command("addDevice", device=p.device_id)
        if not ok:
            raise Failure("HARNESS", None, f"addDevice: {detail}")
        self.wait(30, "the phone's config has the peer",
                  lambda: device.phone_rest("GET", f"/rest/config/devices/{p.device_id}")[0])
        if self.servers is None:
            ok, _ = device.phone_rest("PATCH", f"/rest/config/devices/{p.device_id}", json.dumps({"addresses": [p.address]}))
            if ok is not True:
                raise Failure("HARNESS", None, "could not set the peer's address on the phone")
        def connected():
            ok, detail = p.connected_since(self.phone_id, 0)
            if ok:
                return ok, detail
            # The phone's side, for a failure: its last dial of the peer and its view of the link.
            status, _ = device.phone_json("/rest/system/status")
            dial = (status or {}).get("lastDialStatus", {}).get(p.address)
            links, _ = device.phone_json("/rest/system/connections")
            link = (links or {}).get("connections", {}).get(p.device_id)
            return ok, f"{detail}; the phone's last dial of {p.address}: {dial}; the phone's link: {link}"
        self.wait(90, "the peer is connected to the phone", connected)

        def accepted():
            # After an unknown answer the accept may have happened: the folder's config says so,
            # and a second accept would find no offer.
            cfg, detail = device.phone_json(f"/rest/config/folders/{FOLDER}")
            if isinstance(cfg, dict) and cfg.get("id") == FOLDER:
                return True, "the phone has the folder"
            ok, detail = device.command("acceptFolder", folder=FOLDER, device=p.device_id)
            return ok, detail
        self.wait(60, "the folder offer is accepted", accepted)

        self.wait(60, "the phone's folder is receive-only, ignores * and runs", self.folder_ready)
        self.log("paired: folder accepted, receive-only, ignores *")

    # ------------------------------------------------------------------ waits on state
    def phone_has_index(self, file_count=None):
        """Waits until the phone has the peer's index up to the peer's current sequence."""
        seen = {}

        def idle():
            status = self.peer.status(FOLDER)
            if not isinstance(status, dict):
                return None, "no answer"
            seen["sequence"] = status.get("sequence")
            return status.get("state") == "idle" and isinstance(seen["sequence"], int), str(status)[:200]
        self.wait(60, "the peer's folder is idle", idle, "HARNESS")
        sequence = seen["sequence"]

        def known():
            s, detail = device.phone_json(f"/rest/db/status?folder={FOLDER}")
            if s is None:
                return None, detail
            got = s.get("remoteSequence", {}).get(self.peer.device_id, -1)
            count = s.get("globalFiles")
            return got >= sequence and file_count in (None, count), f"phone has sequence {got} of {sequence}, {count} files"
        self.wait(300 if file_count else 180, f"the phone has the peer's index up to sequence {sequence}", known)

    def active_paths(self):
        seen = {}

        def read():
            seen["parts"] = device.staged_parts()
            return (None if seen["parts"] is None else True), ""
        self.wait(30, "the phone's staging can be read", read, "HARNESS")
        return [p for p in self.model.live() if device.part_name(FOLDER, p) in seen["parts"]]

    # ------------------------------------------------------------------ steps
    def step(self, step):
        op = step["op"]
        record = {"op": op}
        if step.get("anchor"):
            record["anchor"] = True  # the round's guaranteed plain rename, or the select before it
        if op in ("modify", "rename", "delete", "deselect", "select", "reselect"):
            active = self.active_paths() if step.get("target") == "active" else []
            path = self.model.resolve(step, active)
            record["path"] = path
            if step.get("target") == "active":
                record["active"] = active
            if path is None:
                record["skipped"] = "no candidate"
                self.trace(**record)
                return
        if op == "create":
            path = self.model.new_path(step)
            self.peer.write(path, *self.model.install(path, step["content"], step["size"]))
            self.scan()
            record.update(path=path, size=step["size"])
            if step.get("select"):
                record["select"] = self.select(path, True)
        elif op == "modify":
            # A DUE name whose copy the phone shows has moved with its selection: the edit keeps it.
            moved = self.model.carry.get(path) == scenario.DUE and self.model.holds(path, self.copy_sha(path))
            self.peer.write(path, *self.model.install(path, step["content"], step["size"], moved=moved))
            self.scan()
            record["size"] = step["size"]
            if moved:
                record["moved"] = True
        elif op == "rename":
            new = self.model.new_path(step, path)
            # Read just before the rename and not stored: a settled copy must be there, and a held
            # copy with its catalogue row is a move source the app's next folder read sees.
            copy = self.model.holds(path, self.copy_sha(path))
            if self.model.must_hold(path) and not copy:
                raise Failure("INVARIANT", "complete", f"{path!r}, settled at the last checkpoint and untouched since, "
                              "lost its copy before the peer renamed it")
            held = copy and self.catalogued(path)
            self.peer.rename(path, new)
            record.update(to=new, held=held, carry=self.model.rename(path, new, held))
            self.scan()
        elif op == "delete":
            self.peer.delete(path)
            self.model.delete(path)
            self.scan()
        elif op in ("select", "reselect"):
            record["ok"] = self.select(path, True)
        elif op == "deselect":
            listed = self.phone_lists_peer_index() if path in self.model.renamed else "listed"
            if listed == "listed":
                record["ok"] = self.select(path, False)
            else:
                # The phone has not listed the rename: the deselect waits for the next one.
                record["skipped"] = listed
        elif op in ("phone_new", "phone_rename", "phone_delete"):
            # The model is the user's intent: the checkpoint after the changes are sent checks it.
            path = step["path"]
            if op == "phone_new":
                method, extras = "addFile", {"size": step["size"], "seed": step["seed"]}
            elif op == "phone_rename":
                method, extras = "renameFile", {"to": step["to"]}
            else:
                method, extras = "deleteEverywhere", {}
            ok, detail = self.command(method, folder=FOLDER, path=path, **extras)
            if not ok:
                raise Failure("INVARIANT", "phone-changes", f"the app refused {method} of {path!r}: {detail}")
            if op == "phone_new":
                self.model.phone_new(path, scenario.phone_bytes(step["seed"], step["size"]))
            elif op == "phone_rename":
                self.model.phone_rename(path, step["to"])
            else:
                self.model.delete(path)
            record.update(path=path, **{k: step[k] for k in ("to", "size") if k in step})
        elif op in ("sync", "stop", "resume"):
            record["ok"], record["detail"] = self.command(op)
        elif op == "kill":
            record.update(self.kill())
        elif op == "wifi_off":
            self.lose_network()
        elif op == "wifi_on":
            self.network_back()
        elif op == "download_now":
            path = step["path"]
            menu = f"More actions for {path}"
            label, (x, y) = self.ui_position(menu, "Dismiss")
            self.device_command(f"input tap {x} {y}")
            if label == "Dismiss":
                self.tap_text(menu)
            self.tap_text("Download now", limit=90)
            self.wait(90, f"Download now stages {path!r} as a single-file transfer",
                      lambda: self.part_in_flight(path, "SINGLE_DOWNLOAD"))
            self.model.select(path)
            record.update(path=path, result="SINGLE_DOWNLOAD")
        self.trace(**record)

    def select(self, path, keep):
        method = "select" if keep else "deselect"
        ok, detail = self.command(method, folder=FOLDER, path=path)
        if not ok:
            raise Failure("INVARIANT", "selection", f"the app refused to {method} {path!r}: {detail}")
        if keep:
            self.model.select(path)
        else:
            self.model.deselect(path)
        return True

    def phone_lists_peer_index(self):
        """Whether the phone's index has reached the peer's current sequence, with a bounded
        retry: "listed", "delayed" (it reads, but behind) or "unavailable" (no read succeeded)."""
        seen = {}

        def sequence():
            status = self.peer.status(FOLDER)
            seen["sequence"] = status.get("sequence") if isinstance(status, dict) else None
            return (None if not isinstance(seen["sequence"], int) else True), str(status)[:200]
        self.wait(30, "the peer's folder sequence can be read", sequence, "HARNESS")

        reads = []

        def listed():
            s, detail = device.phone_json(f"/rest/db/status?folder={FOLDER}")
            if s is None:
                return None, detail
            reads.append(True)
            got = s.get("remoteSequence", {}).get(self.peer.device_id, -1)
            return got >= seen["sequence"], f"phone has sequence {got} of {seen['sequence']}"
        ok, _ = self.w.until(20, f"the phone lists the peer's index up to sequence {seen['sequence']}", listed)
        return "listed" if ok else "delayed" if reads else "unavailable"

    def catalogued(self, path):
        """Whether the catalogue has a settled row for `path` (no pending move), or a download added one since its last whole write."""
        seen = {}

        def read():
            # The added rows first: a whole write between the two reads takes them over.
            added, ok = device.read_json("files/catalogue-added.jsonl")
            seen["added"] = added if isinstance(added, str) else ""
            seen["v"], whole = device.read_json("files/catalogue.json")
            return (True if ok and whole else None), ""
        self.wait(30, "the app's catalogue can be read", read, "HARNESS")
        catalogue = seen["v"] if isinstance(seen["v"], dict) else {}
        rows = list(catalogue.get("folders", {}).get(FOLDER, []))
        try:
            added = [json.loads(line) for line in seen["added"].splitlines() if line.endswith("}")]
        except ValueError:
            added = []
        # As the app does: rows that follow another state of the catalogue do not count.
        if added and added[0].get("id") == catalogue.get("id", ""):
            rows += added[1:]
        return any(isinstance(r, dict) and r.get("name") == path and "from" not in r for r in rows)

    def copy_sha(self, path):
        """The digest of the phone's copy of `path` now ("" when there is none)."""
        seen = {}

        def read():
            seen["v"] = device.copy_sha(FOLDER, path)
            return (None if seen["v"] is None else True), ""
        self.wait(30, f"the phone's copy of {path!r} can be read", read, "HARNESS")
        return seen["v"]

    def app_pid(self):
        """The app's process IDs, once they can be read ("" when it has none)."""
        seen = {}

        def read():
            seen["v"] = device.pid()
            return (None if seen["v"] is None else True), ""
        self.wait(20, "the app's process can be read", read, "HARNESS")
        return seen["v"]

    def kill(self):
        if not self.app_pid():
            self.open_app()
        before = self.app_pid()
        if not before:
            raise Failure("STUCK", None, "the app has no process after it was opened")
        boot = self.probe.last["boot"] if self.probe.last else None
        # The new connection must start after the kill: Syncthing reports whole seconds.
        self.disrupted = int(time.time()) + 1
        self.wait(3, "the clock reaches the next second", lambda: time.time() >= self.disrupted, "HARNESS")
        shell(f"run-as {PKG} kill -9 {before}")
        def gone():
            now = device.pid()
            return (None if now is None else not set(before.split()) & set(now.split())), f"pids {now!r}"
        self.wait(20, f"process {before} is gone", gone, "HARNESS")
        replacement_boot = None

        def replacement_visible(snapshot):
            nonlocal replacement_boot
            current = snapshot["boot"]
            if replacement_boot is not None and current != replacement_boot:
                raise Failure("STUCK", None, f"replacement boot {replacement_boot!r} changed to {current!r} "
                              f"before visibility after killing boot {boot!r}")
            if current == boot:
                return False
            replacement_boot = current
            return snapshot["session"]["visible"]

        visible = self.probe.holds(replacement_visible)

        def relaunch():
            answer, detail = visible()
            if answer is not True and shell(f"am start -W -n {PKG}/.MainActivity") is None:
                return None, "the activity launch command did not answer"
            return answer, detail

        self.wait(30, "the new process's engine sees the app visible", relaunch)
        self.injected("kill", pid=before)
        return {"pid": before}

    def lose_network(self):
        """Wi-Fi and mobile data go off: with one of them left, the link to the peer can stay up."""
        self.device_command("svc wifi disable && svc data disable")
        self.offline = True
        self.wait(30, "the phone has no network", lambda: self.equals(device.default_transport(), "none"), "HARNESS")
        self.injected("network loss", default_network="none")

    def network_back(self):
        self.device_command("svc wifi enable && svc data enable")
        self.wait(60, "the phone has a network again",
                  lambda: None if (now := device.default_transport()) is None else (now != "none", now), "HARNESS")
        self.offline = False
        # The phone could not close its connections, and the peer refuses new ones while it holds them.
        self.disrupted = int(time.time()) + 1
        self.wait(3, "the clock reaches the next second", lambda: time.time() >= self.disrupted, "HARNESS")
        if not self.peer.drop_connections(self.phone_id, self.wait):
            raise Failure("HARNESS", None, "the peer did not close its connections from before the network loss")

    def device_command(self, command, timeout=60):
        if shell(command, timeout=timeout) is None:
            raise Failure("HARNESS", None, f"device command failed: {command}")

    def configure_app_standby(self):
        resource = "android:bool/config_enableAutoPowerModes"
        lookup = f"cmd overlay lookup --user 0 android {resource}"
        if device.field(lookup, r"^(true|false)$") != "true":
            raise Failure("HARNESS", None, "the booted image does not enable the framework power-modes resource")
        self.setting("global", "adaptive_battery_management_enabled", "1")
        self.setting("global", "app_standby_enabled", "1")
        self.trace(op="standby_configuration", power_modes="true")
        self.wait(15, "Android's App Standby service is enabled on the new boot",
                  lambda: self.equals(device.field("dumpsys usagestats is-app-standby-enabled", r"^(true|false)$"),
                                      "true"), "HARNESS")

    def reboot(self):
        """Check storage before any app component can replay journals or repair it."""
        old_boot = device.boot_id()
        if old_boot is None:
            raise Failure("HARNESS", None, "could not read the kernel boot ID before reboot")
        crashes = self.wait_for_crashes("before reboot")
        with open(os.path.join(self.out, "crash-before-reboot.txt"), "w", encoding="utf-8") as f:
            f.write("\n".join(crashes))
        reject_violations([("crash", line) for line in crashes])
        self.logcat.stop()
        self.disrupted = int(time.time()) + 1
        if adb("reboot", timeout=30)[0] != 0:
            raise Failure("HARNESS", None, "adb reboot did not succeed")
        boot = {}

        def unlocked_after_reboot():
            boot["id"] = device.boot_id()
            if boot["id"] is None:
                return None, "no boot ID"
            if boot["id"] == old_boot:
                return False, "still on the old boot"
            completed = device.field("getprop sys.boot_completed", r"^([01])$", timeout=5)
            unlocked = device.field("am get-started-user-state 0", r"^(RUNNING_[A-Z_]+)$", timeout=5)
            if completed is None or unlocked is None:
                return None, "could not read Android boot and user state"
            return completed == "1" and unlocked == "RUNNING_UNLOCKED", f"boot completed={completed}, user={unlocked}"

        self.wait(300, "a new kernel boot has completed with user 0 unlocked", unlocked_after_reboot, "HARNESS")
        if not self.peer.drop_connections(self.phone_id, self.wait):
            raise Failure("HARNESS", None, "the peer did not close its connections to the rebooted phone")
        if adb("logcat", "-b", "crash", "-G", "1M")[0] != 0:
            raise Failure("HARNESS", None, "could not size the new crash log buffer to 1M")
        # A new logd may reuse the old PID. Validate coverage from zero on this boot. Do not clear it.
        self.wait(30, "logd on the new boot can be read", self.begin_boot_crash_coverage, "HARNESS")
        self.logcat.start()
        old_probe = self.probe.last["boot"]
        disk = {}

        def read_dead():
            # WorkManager's boot receiver may start the app, and its process may be gone again. The
            # app records the boot before it opens its storage, so one check after the reads covers
            # every process of this boot; once it did, no later read can show the state before repair.
            snap = self.disk_snapshot()
            opened = device.storage_opened()
            if snap is None or opened is None:
                return None, "could not complete the dead-process snapshot"
            if opened:
                raise Failure("STUCK", None, "the app opened its storage on this boot before the reboot snapshot ended")
            disk.update(snap)
            return True, "no app code opened storage before or during the disk reads"

        self.wait(60, "the dead-process library and metadata after reboot", read_dead, "HARNESS")
        disk.update(interrupted_required=[self.model.anchor], requested_renames=[], crashes=self.wait_for_crashes("after reboot"))
        with open(os.path.join(self.out, "checkpoint-reboot.json"), "w", encoding="utf-8") as f:
            json.dump(disk, f, indent=1, ensure_ascii=False)
        reject_violations(oracle.check(disk))
        self.injected("reboot", before=old_boot, after=boot["id"], snapshot="checkpoint-reboot.json")
        self.device_command("input keyevent KEYCODE_WAKEUP && wm dismiss-keyguard")
        self.open_app()
        self.wait(90, "the app starts a new visible engine session after reboot",
                  self.probe.holds(lambda d: d["boot"] != old_probe and d["session"]["visible"] and d["engine"]["running"]))
        self.heal()

    def begin_boot_crash_coverage(self):
        cursor = device.crash_log_cursor()
        if cursor is None:
            return None, "could not read logd on the new boot"
        self.crash_cursor = device.CrashLogCursor(cursor.pid, 0, 0)
        return True, ""

    def wait_for_crashes(self, when):
        crashes = None

        def read():
            nonlocal crashes
            crashes = self.read_crashes()
            return True if crashes is not None else None
        self.wait(30, f"the crash buffer can be verified {when}", read, "HARNESS")
        return crashes

    def power_state(self, name, apply, undo, read, on, off):
        """Holds a power state until the running transfer has worked under it, or Android stopped its job for it."""
        def observed(wanted):
            got = read()
            return self.equals(got, wanted), f"read {got!r}"

        self.wait(15, f"a transfer runs before {name}", self.probe.holds(lambda d: d["transfer"]["phase"] == "RUNNING"), "HARNESS")
        boot, stops = self.probe.last["boot"], self.probe.last["job"]["stops"]
        try:
            self.device_command(apply)
            self.wait(30, f"{name} is applied", lambda: observed(on), "HARNESS")
            self.wait(10, "the state probe answers", self.probe.holds(lambda d: True), "HARNESS")
            checks = self.probe.last["transfer"]["checks"]
            self.wait(30, f"the transfer checks its connection three times in {name}, or Android stops its job",
                      self.probe.holds(lambda d: d["boot"] == boot and (
                          d["transfer"]["checks"] >= checks + 3 or d["job"]["stops"] > stops)))
            stopped = self.probe.last["job"]["stops"] > stops
            detail = self.wait(10, f"{name} still holds", lambda: observed(on), "HARNESS")
            self.injected(name, held=detail, job="stopped" if stopped else "running")
        finally:
            self.device_command(undo)
            self.wait(30, f"{name} is cleared", lambda: observed(off), "HARNESS")

    def power_faults(self):
        # DeviceIdleController stores this override in memory. Apply it on the boot being tested.
        deep_enabled = "cmd deviceidle enabled deep"
        initial = device.field(deep_enabled, r"^([01])$")
        self.device_command("cmd deviceidle enable deep")
        observed = self.wait(15, "deep idle is enabled on the new boot",
                             lambda: self.equals(device.field(deep_enabled, r"^([01])$"), "1"), "HARNESS")
        self.trace(op="deep_idle_enabled", before=initial, after=observed)
        self.device_command("dumpsys battery unplug")
        self.peer_rate(POWER_SEND_KBPS)
        try:
            self.power_state("Doze", "cmd deviceidle force-idle deep", "cmd deviceidle unforce",
                             device.jobs_idle, "true", "false")
            self.power_state("Battery Saver", "cmd power set-mode 1", "cmd power set-mode 0",
                             lambda: device.field("settings get global low_power", r"^([01])$"), "1", "0")
            try:
                self.configure_app_standby()
            except Failure as e:
                # The bucket was never changed. Collect the independent cases, then fail the run.
                self.standby_setup_failure = e
                self.trace(op="standby_configuration_failed", failure=str(e))
                return
            self.device_command("input keyevent KEYCODE_HOME")
            self.wait(15, "Avoska is in the background for restricted standby", device.app_left)
            self.power_state("restricted standby bucket", f"am set-standby-bucket {PKG} restricted",
                             f"am set-standby-bucket {PKG} active",
                             lambda: device.field(f"am get-standby-bucket {PKG}", r"^(\d+)$"), "45", "10")
        finally:
            self.device_command("dumpsys battery reset")
            self.peer_rate(self.peer.send_kbps)
        self.open_app()

    def peer_rate(self, kbps):
        if self.peer.rest("PATCH", "/rest/config/options", {"maxSendKbps": kbps}) is None:
            raise Failure("HARNESS", None, f"the peer did not take the rate of {kbps} KiB/s")

    @contextlib.contextmanager
    def disk_filled(self, size):
        """Leaves less than `size` bytes free on the phone; yields the free bytes before and after."""
        tmp_dev = device.field("stat -c '%d' /data/local/tmp", r"^(\d+)$")
        app_dev = device.field(device.app_shell("stat -c '%d' files"), r"^(\d+)$")
        free = device.free_bytes()
        if tmp_dev is None or tmp_dev != app_dev or free is None or free < size + DISK_HEADROOM:
            raise Failure("HARNESS", None, f"need adequate space on the shared data filesystem: "
                          f"scratch device {tmp_dev}, library device {app_dev}, available {free}")
        self.device_command(f"test ! -e {FILLER}")
        try:
            self.device_command(f"fallocate -l {free - DISK_HEADROOM} {FILLER}", timeout=90)
            remaining = device.free_bytes()
            if remaining is None or remaining >= size:
                raise Failure("HARNESS", None, f"fallocate left {remaining} bytes for a {size}-byte file")
            yield free, remaining
        finally:
            self.device_command("rm -f -- /data/local/tmp/avoska-resilience-disk-fill")
            self.device_command("cmd devicestoragemonitor reset -f")
        restored = device.free_bytes()
        if restored is None or restored < size:
            raise Failure("HARNESS", None, f"only {restored} bytes free after removing the filler")

    def full_disk(self, path):
        with self.disk_filled(self.model.files[path]["size"]) as (free, remaining):
            ok, detail = self.command("sync")
            self.wait(30, "the app reports out of space",
                      self.probe.holds(lambda d: d["transfer"]["phase"] == "IDLE" and
                                       d["transfer"]["failure"] == "OUT_OF_SPACE"))
            self.injected("full disk", path=path, available_before=free, available_after=remaining, accepted=ok, result=detail)
            # Keep the filesystem full until the old connection can no longer publish.
            self.device_command("input keyevent KEYCODE_HOME")
            self.wait(15, "Avoska is in the background before the network change", device.app_left)
            self.wait(30, "Syncthing stops before storage is freed",
                      self.probe.holds(lambda d: not d["engine"]["running"]))
            self.require_absent(path, "on the old network before storage was freed")
        if not self.model.holds(self.model.anchor, self.copy_sha(self.model.anchor)):
            raise Failure("INVARIANT", "complete", "the anchor was lost during the full-disk fault")
        self.require_absent(path, "after releasing the full-disk filler")

    def require_absent(self, path, when):
        if self.copy_sha(path):
            raise Failure("INVARIANT", "copies", f"{path!r} was already published {when}")

    def mobile_only(self, path):
        data = device.mobile_data()
        wifi = device.wifi_on()
        if data is None or wifi is None:
            raise Failure("HARNESS", None, "could not read the initial mobile data and Wi-Fi settings")
        self.wait(30, "Syncthing is stopped before switching to mobile data",
                  self.probe.holds(lambda d: not d["engine"]["running"]))
        self.require_absent(path, "before the cellular session")
        boot = self.probe.last["boot"]
        published = self.probe.last["downloads"]["published"]
        try:
            self.device_command("svc wifi disable && svc data enable")
            self.wait(30, "Wi-Fi is disabled", lambda: self.equals(device.wifi_on(), False), "HARNESS")
            self.wait(60, "the default network uses only cellular transport",
                      lambda: self.equals(device.default_transport(), "CELLULAR"), "HARNESS")
            self.disrupted = int(time.time()) + 1
            self.wait(3, "the clock reaches the next second", lambda: time.time() >= self.disrupted, "HARNESS")
            self.open_app()
            self.wait(120, "a fresh connection over cellular reaches the peer",
                      lambda: self.peer.connected_since(self.phone_id, self.disrupted))
            self.converge()
            self.wait(15, f"the cellular session records publication of {path!r}",
                      self.probe.holds(lambda d: d["boot"] == boot and d["downloads"]["published"] > published
                                       and d["downloads"]["last"] == path))
            if not self.model.holds(path, self.copy_sha(path)):
                raise Failure("INVARIANT", "complete", f"Sync on cellular did not publish {path!r}")
            self.wait(15, "the default network is still cellular after Sync",
                      lambda: self.equals(device.default_transport(), "CELLULAR"), "HARNESS")
            self.injected("mobile data only", path=path, transport="CELLULAR")
        finally:
            self.device_command(f"svc data {'enable' if data == '1' else 'disable'} && "
                                f"svc wifi {'enable' if wifi else 'disable'}")
            self.wait(30, "the original mobile data setting is restored", lambda: self.equals(device.mobile_data(), data), "HARNESS")
            self.wait(30, "the original Wi-Fi setting is restored", lambda: self.equals(device.wifi_on(), wifi), "HARNESS")
        self.heal()

    def storage_and_mobile_faults(self):
        step = self.scenario["storage"]
        self.step(step)
        path = self.model.new_path(step)
        self.phone_has_index()
        self.full_disk(path)
        try:
            self.device_command("cmd devicestoragemonitor force-low -f")
            self.wait(30, "JobScheduler receives the storage-low signal",
                      lambda: self.equals(device.storage_not_low(), "false"), "HARNESS")
            self.mobile_only(path)
            self.wait(15, "JobScheduler still sees storage low after the manual Sync",
                      lambda: self.equals(device.storage_not_low(), "false"), "HARNESS")
        finally:
            self.device_command("cmd devicestoragemonitor reset -f")
            self.wait(30, "JobScheduler receives the storage-ok signal",
                      lambda: self.equals(device.storage_not_low(), "true"), "HARNESS")
        self.injected("storage low", manual_sync=path)
        self.checkpoint(label="storage-mobile")

    def ui_position(self, *labels, limit=25):
        positions = {}

        def find():
            found = device.ui_positions(labels)
            if found is None:
                return None, "no accessibility tree"
            positions.update(found)
            return bool(positions), str(list(positions))
        self.wait(limit, f"a visible and enabled {', '.join(repr(label) for label in labels)}", find)
        return next((label, positions[label]) for label in labels if label in positions)

    def tap_text(self, label, limit=25):
        _, (x, y) = self.ui_position(label, limit=limit)
        self.device_command(f"input tap {x} {y}")

    def part_in_flight(self, path, kind, *, nonempty=True):
        snapshot = self.probe.read()
        parts = device.staged_parts(nonempty=nonempty)
        if snapshot is None or parts is None:
            return None, "no probe or staging read"
        transfer = snapshot["transfer"]
        staged = device.part_name(FOLDER, path) in parts
        return transfer["phase"] == "RUNNING" and transfer["kind"] == kind and staged, f"{transfer}, target staged={staged}"

    def wait_for_copy(self, path):
        def read():
            digest = device.copy_sha(FOLDER, path)
            if digest is None:
                return None, "could not read the file"
            if digest and not self.model.holds(path, digest):
                raise Failure("INVARIANT", "copies", f"{path!r} was published with SHA-256 {digest}")
            return bool(digest), f"SHA-256 {digest}" if digest else "not published yet"
        self.wait(180, f"{path!r} is published with the peer's bytes", read)

    def viewer_unopened(self):
        def read():
            events = device.viewer_events()
            if events:
                raise Failure("INVARIANT", None, f"the viewer opened before it should have: {events}")
            return True if events is not None else None
        self.wait(15, "the viewer has no handoff yet", read, "HARNESS")

    def tap_opening_row(self, path):
        # Both action fixtures sort first by name. Settings can leave the top rows scrolled
        # underneath the toolbar on the small guest, so reveal the start of the list if needed.
        def tap_when_visible():
            # The tab row is the lowest part of the Files toolbar: rows count from its bottom edge.
            edges = device.ui_positions((path, "All files", "Pause"), edges=True)
            if edges is None:
                return None, "no accessibility tree"
            if "All files" not in edges or "Pause" not in edges:
                return False, "the Files toolbar or running Sync bar is missing"
            tab = edges["All files"]
            x, top = (tab[0] + tab[2]) // 2, tab[3]
            bottom = (edges["Pause"][1] + edges["Pause"][3]) // 2
            margin = (bottom - top) // 4
            row = edges.get(path)
            row = row and ((row[0] + row[2]) // 2, (row[1] + row[3]) // 2)
            if row and top + margin // 4 < row[1] < bottom:
                self.device_command(f"input tap {row[0]} {row[1]}")
                return True
            if margin > 0:
                self.device_command(f"input swipe {x} {top + margin} {x} {bottom - margin} 300")
            return False, "scrolling the first files below the toolbar"

        self.wait(25, f"the downloading row {path!r} is visible and tapped", tap_when_visible)

    def open_downloading(self, path):
        # Freeze the indexed peer before starting this new file. The phone can open the part
        # and queue its block requests, but publication cannot race the pending-open checks.
        with self.peer.suspended(self.wait):
            self.sync_accepted()
            self.wait(90, f"Sync opens staging for {path!r}", lambda: self.part_in_flight(path, "SYNC", nonempty=False))
            self.require_absent(path, "before the pending-open tap")
            self.tap_opening_row(path)
            pending = "Downloading… opens when ready"
            label, (x, y) = self.ui_position(pending, "Download now")
            if label == "Download now":
                self.device_command(f"input tap {x} {y}")
                self.ui_position(pending)
            self.viewer_unopened()
            self.require_absent(path, "while the open was pending")
            self.trace(op="open_downloading", path=path, pending=True)

        def read_viewer():
            events = device.viewer_events()
            if events is None:
                return None, "the viewer's report is unreadable"
            if any(event.get("event") == "error" for event in events) or len(events) > 2:
                raise Failure("INVARIANT", None, f"the viewer reported an error or duplicate handoff: {events}")
            if len(events) < 2:
                return False, str(events)
            opened, read = events
            expected = self.model.files[path]
            uri = opened.get("uri") or ""
            if (opened.get("event") != "opened" or not uri.startswith(f"content://{PKG}.files/")
                    or not unquote(uri).endswith("/" + path)
                    or read != {"event": "read", "bytes": expected["size"], "sha256": expected["sha256"]}):
                raise Failure("INVARIANT", None, f"the viewer received the wrong URI or bytes for {path!r}: {events}")
            return True, json.dumps(events, ensure_ascii=False)
        report = self.wait(180, "the separate viewer reads the granted content URI to EOF", read_viewer)
        self.trace(op="viewer", path=path, report=report)
        self.device_command("input keyevent KEYCODE_BACK")
        self.wait(30, "Back from the viewer returns to Avoska", device.app_on_top)
        self.wait_for_copy(path)
        return read_viewer

    @staticmethod
    def invitation_dismissed():
        positions = device.ui_positions(("Dismiss",))
        return None if positions is None else not positions

    def assert_held(self, path):
        boot, starts = self.probe.last["boot"], self.probe.last["job"]["starts"]
        self.wait(15, "no Sync job starts while automatic runs are held",
                  self.probe.holds(lambda d: d["boot"] == boot and d["job"]["starts"] == starts))
        self.require_absent(path, "while automatic runs were held")

    def app_actions(self):
        adb("uninstall", device.VIEWER_PKG)
        rc, out = adb("install", "-t", self.args.viewer, timeout=300)
        if rc != 0:
            raise Failure("HARNESS", None, f"the viewer APK did not install: {out.strip()[-300:]}")
        self.device_command(device.app_shell("touch files/debug-resilience-viewer"))
        self.step(self.scenario["download"])
        download = self.model.new_path(self.scenario["download"])
        self.phone_has_index()
        # An app opened without a network, as after a kill in a network loss, starts with the files on the device.
        self.tap_text("All files")
        # The peer invitation banner can cover the first rows on the 320 x 640 ATD image.
        menu = f"More actions for {download}"
        label, (x, y) = self.ui_position("Dismiss", menu)
        if label == "Dismiss":
            self.device_command(f"input tap {x} {y}")
            self.wait(25, "the peer invitation is dismissed", self.invitation_dismissed)
        self.command("automaticSync", enabled="false")
        opening = self.model.new_path(self.scenario["opening"])
        try:
            self.step({"op": "download_now", "path": download})
            self.wait_for_copy(download)
            self.wait(30, "the single-file transfer ends", self.probe.holds(lambda d: d["transfer"]["phase"] == "IDLE"))
            self.step(self.scenario["opening"])
            self.phone_has_index()
            self.assert_held(opening)
            self.viewer_unopened()
        finally:
            self.command("automaticSync", enabled="true")
        read_viewer = self.open_downloading(opening)
        self.heal()
        self.converge()
        self.checkpoint(label="app-actions")
        self.wait(15, "the viewer still has exactly one handoff", read_viewer)
        self.device_command(device.app_shell("rm -f -- /data/user/0/app.avoska/files/debug-resilience-viewer"))

    def queued_changes(self):
        """The entries of the app's queue of changes from the phone, or None when unreadable."""
        queue, read = device.read_json("files/changes.json")
        if not read:
            return None
        return [] if queue is None else queue.get("changes", []) if isinstance(queue, dict) else None

    @staticmethod
    def folder_ready():
        """The phone's folder as the app keeps it outside a change: receive-only, ignoring *, running."""
        cfg, detail = device.phone_json(f"/rest/config/folders/{FOLDER}")
        ignores, _ = device.phone_json(f"/rest/db/ignores?folder={FOLDER}")
        if cfg is None or ignores is None:
            return None, detail
        return cfg.get("type") == "receiveonly" and cfg.get("paused") is False and ignores.get("ignore") == ["*"], str(cfg)[:200]

    def switching(self):
        """Whether a change runs in Syncthing now: its journal is in the engine home."""
        journal, read = device.read_json("files/syncthing/phone-change.json")
        return (journal is not None if read else None), f"journal {'unreadable' if not read else 'present' if journal is not None else 'absent'}"

    def change_hold(self, stage):
        """Holds every later change from the phone after `stage` of the switch; "" holds none and
        lets a held one go on. The hold lives in the app process, so a kill drops it."""
        ok, detail = self.command("holdChanges", stage=stage) if stage else self.command("releaseChanges")
        if not ok:
            raise Failure("HARNESS", None, f"the change hold {stage!r} was refused: {detail}")
        self.trace(op="change_hold", stage=stage)

    def switch_held(self, fault, folder_type="sendonly", moved=None):
        """Waits until a change from the phone stands in its switch (journal present, the folder
        `folder_type`, and the file `moved` out of the library), held there by the change hold. The
        app sends queued changes by itself; a Sync is asked for only after 30 seconds without a switch."""
        asked = time.monotonic()

        def observe():
            nonlocal asked
            on, detail = self.switching()
            if on:
                cfg, why = device.phone_json(f"/rest/config/folders/{FOLDER}")
                if not isinstance(cfg, dict):
                    return None, f"{detail}, folder config unread ({why})"
                place = "folder" if moved is None else self.place_of(moved)
                if place is None:
                    return None, f"{detail}, place of {moved!r} unread"
                return cfg.get("type") == folder_type and place == "folder", f"{detail}, folder {cfg.get('type')}, file in {place}"
            if on is False and time.monotonic() - asked >= 30:
                asked = time.monotonic()
                snapshot = self.probe.read()
                method = "resume" if snapshot and snapshot["transfer"]["phase"] == "PAUSED" else "sync"
                ok, why = device.command(method)
                detail += f", {method} {'started' if ok else f'refused ({why})'}"
            return on, detail
        last = self.wait(120, f"a change from the phone is held in its switch ({fault} next)", observe, "HARNESS")
        self.trace(op="phone_change_fault", fault=fault, held=last[:200])

    def network_loss_during_switch(self):
        """The network goes away during a held switch: the run loses the computer and cancels the change."""
        self.step({"op": "wifi_off"})

        def ended():
            on, detail = self.switching()
            return (None if on is None else not on), detail
        self.wait(120, "the switch ends without a network", ended)
        self.step({"op": "wifi_on"})

    @staticmethod
    def place_of(path):
        """Where the phone has the file `path`: "library", "folder" (Syncthing's), "both" or "none"; None when unread."""
        name = device.folder_dir_name(FOLDER)
        library, folder = (shlex.quote(f"files/{root}/{name}/{path}") for root in ("library", "folders"))
        return device.field(device.app_shell(
            f"if [ -e {library} ]; then if [ -e {folder} ]; then echo both; else echo library; fi; "
            f"elif [ -e {folder} ]; then echo folder; else echo none; fi"), r"^(both|library|folder|none)$")

    def phone_delete_when_full(self, path):
        """A deletion moves its file into Syncthing's folder, so it needs no room. The app is killed
        while the file is there, then starts on a phone with less room than the file: the file is in
        the library again, and the computer loses it only through the deletion sent after that."""
        size = self.model.files[path]["size"]
        # Held after "adopt": the file is in the folder, and nothing was announced.
        self.change_hold("adopt")
        try:
            self.step({"op": "phone_delete", "path": path})
            self.switch_held("kill of a deletion", "receiveonly", path)
            self.kill()
        except BaseException:
            device.command("releaseChanges")
            raise
        # Without a network the app cannot send the deletion again before the file is looked for.
        self.device_command("svc wifi disable && svc data disable")
        self.offline = True
        self.wait(30, "the phone has no network", lambda: self.equals(device.default_transport(), "none"), "HARNESS")

        def deleted():
            queue = self.queued_changes()
            if queue is None:
                return None, "queue unreadable"
            return queue == [], f"queue {queue}"
        with self.disk_filled(size) as (free, remaining):
            self.open_app()

            def back():
                place = self.place_of(path)
                # Android can have started the app, which then sent the deletion, before the network went.
                if place == "none":
                    return deleted()
                return (None if place is None else place == "library"), f"{path!r} in {place}"
            self.wait(60, "the file of the deletion is in the library again", back, "INVARIANT")
            self.heal()
            self.wait(240, "the full phone sends the deletion", deleted, "INVARIANT")
            self.injected("deletion on a full phone", path=path, size=size, available_before=free, available_after=remaining)
        self.converge()
        if self.place_of(path) != "none":
            raise Failure("INVARIANT", "phone-changes", f"{path!r} is deleted everywhere and still in {self.place_of(path)}")
        self.checkpoint(label="phone-delete-when-full")

    def phone_changes(self):
        """Changes from the phone (docs/decisions.md, "Changes from the phone"): a new file, a
        rename and a delete of files on the phone. The change hold stops each change in its
        switch, where the network goes away and later the app is killed. Afterwards the peer holds exactly
        the model: the phone's changes, and nothing the user did not delete is lost."""
        case = self.scenario["phone"]
        settled = sorted(p for p in self.model.settled if p in self.model.files and p != self.model.anchor)
        if len(settled) < 2:
            raise Failure("HARNESS", None, f"changes from the phone need two settled files, not {len(settled)}")
        deleted = settled[min(int(case["delete"] * len(settled)), len(settled) - 1)]
        renamed = next(p for p in settled if p != deleted)
        new_name = self.model.new_path({"name_id": case["rename_id"], "move": True}, renamed)
        added = self.model.new_path(case["new"])
        # The app sends a queued change at once: the hold comes first, so the change waits.
        self.change_hold("switch")
        try:
            self.step({"op": "phone_new", "path": added, "size": case["new"]["size"], "seed": f"{self.seed}:{case['new']['content']}"})
            self.step({"op": "phone_rename", "path": renamed, "to": new_name})
            self.step({"op": "phone_delete", "path": deleted})

            def queued():
                queue = self.queued_changes()
                if queue is None:
                    return None, "queue unreadable"
                return bool(queue) and all(c.get("state") == "queued" for c in queue), f"queue {queue}"
            self.wait(60, "the added file is copied and every change is queued", queued)
            self.switch_held("network loss")
            self.network_loss_during_switch()
            # The hold still stands in this process: the change, sent again, waits in its switch.
            self.switch_held("kill")
            self.kill()
        except BaseException:
            # The run ends with this failure: lift the hold if the app still answers.
            device.command("releaseChanges")
            raise
        # The replacement process holds nothing: this makes sure no change waits for a resume.
        self.change_hold("")
        self.heal()
        for attempt in range(1, CONVERGE_SYNCS + 1):
            self.converge()
            queue = self.queued_changes()
            if queue == []:
                break
            self.trace(op="phone_changes_wait", attempt=attempt, queue=queue)
        else:
            raise Failure("STUCK", "phone-changes", f"changes from the phone still queued after {CONVERGE_SYNCS} Syncs: {queue}")

        def restored():
            on, detail = self.switching()
            if on is not False:
                return (None if on is None else False), detail
            return self.folder_ready()
        self.wait(30, "no switch is left: no journal, the folder receive-only and ignoring *", restored, "INVARIANT")
        self.trace(op="phone_changes", added=added, renamed=[renamed, new_name], deleted=deleted)
        self.checkpoint(label="phone-changes")

    # ------------------------------------------------------------------ round
    def kickoff(self, steps):
        self.step(steps[0])
        if self.round == 1:
            self.converge()
            if not self.model.holds(self.model.anchor, self.copy_sha(self.model.anchor)):
                raise Failure("INVARIANT", "complete", "the anchor was not published before the reboot fault")
        for step in steps[1:-1]:
            self.step(step)
        self.phone_has_index()
        self.sync_accepted()
        self.wait(120, "a download is in flight (transfer RUNNING, a part with bytes)", self.in_flight)
        self.trace(op="gate", active=self.active_paths())
        if self.round == 1:
            self.reboot()
            self.sync_accepted()
            self.wait(120, "a download is in flight again after reboot", self.in_flight)
            self.power_faults()
            self.command("stop")
            self.wait(60, "the transfer is idle after the power faults",
                      self.probe.holds(lambda d: d["transfer"]["phase"] == "IDLE"))
            rearm = self.scenario["rearm"]
            self.step(rearm)
            path = self.model.new_path(rearm)
            self.phone_has_index()
            self.sync_accepted()
            self.wait(120, "a fresh transfer is in flight immediately before the seeded burst",
                      lambda: self.part_in_flight(path, "SYNC"))
            self.trace(op="burst_gate", path=path)

    def sync_accepted(self):
        def observe():
            ok, detail = device.command("sync")
            return ok, detail
        self.wait(60, "Sync starts", observe)
        self.trace(op="sync", ok=True)

    def in_flight(self):
        snapshot = self.probe.read()
        if snapshot is None:
            return None, "no probe"
        parts = device.staged_parts()
        if parts is None:
            return None, "staging could not be read"
        return snapshot["transfer"]["phase"] == "RUNNING" and bool(parts), f"{snapshot['transfer']}, parts {parts}"

    def heal(self, reconnect_limit=120):
        if self.offline:
            self.network_back()
        if device.app_on_top()[0] is not True:
            self.open_app()
        # Connected again, by a connection set up after the last kill or reopen.
        self.wait(reconnect_limit, "the peer is connected to the phone",
                  lambda: self.peer.connected_since(self.phone_id, self.disrupted))
        self.trace(op="heal")

    def converge(self):
        self.phone_has_index()
        for attempt in range(1, CONVERGE_SYNCS + 1):
            last = self.wait(600, "the transfer has ended or paused",
                             self.probe.holds(lambda d: d["transfer"]["phase"] in ("IDLE", "PAUSED")))
            if self.probe.last["transfer"]["phase"] == "PAUSED":
                self.command("stop")
                self.wait(60, "the paused transfer is stopped", self.probe.holds(lambda d: d["transfer"]["phase"] == "IDLE"))
            boot, ends = self.probe.last["boot"], self.probe.last["job"]["ends"]
            self.sync_accepted()
            self.wait(600, "the converging Sync job ends",
                      self.probe.holds(lambda d: d["boot"] != boot or d["job"]["ends"] > ends))
            result = self.probe.last["job"]["result"]
            self.trace(op="converge", attempt=attempt, result=result, last=last[:200])
            if self.probe.last["boot"] == boot and result == "Finished(files=0)":
                return attempt
        raise Failure("STUCK", "idle", f"{CONVERGE_SYNCS} Syncs did not converge; the last ended with {result}")

    def requested_renames(self, probe):
        """Plain-rename destinations requested for download. The scenario gives each a fresh name."""
        if not self.model.moves:
            return []
        history = download_request_history(probe)
        if history is None or history["id"] != self.request_history_id:
            raise Failure("HARNESS", None, "the debug probe lost download request journal coverage")
        return sorted(set(history["names"]) & self.model.moves.keys())

    def read_crashes(self):
        before = device.crash_log_cursor()
        if before is None:
            return None
        crashes = device.crashes()
        if crashes is None or crashes:
            return crashes
        after = device.crash_log_cursor()
        if after is None:
            return None
        previous = self.crash_cursor
        if (previous.pid != before.pid or before.pid != after.pid
                or not previous.written <= before.written <= after.written
                or not previous.discarded <= before.discarded <= after.discarded <= previous.written):
            raise Failure("HARNESS", None, "the crash buffer lost coverage since the last verified read")
        # The dump covers through the earlier count. Later records can be read by the next dump.
        self.crash_cursor = before
        return crashes

    def disk_snapshot(self):
        files = device.inventory(FOLDER)
        catalogue, read1 = device.read_json("files/catalogue.json")
        selection, read2 = device.read_json("files/selection.json")
        index = self.peer.index(FOLDER)
        if files is None or index is None or not (read1 and read2):
            return None
        m = self.model
        return {
            "model": {"files": {p: {"size": e["size"], "sha256": e["sha256"], "mtime": e["mtime"]} for p, e in m.files.items()},
                      "deleted": sorted(m.deleted), "history": m.history, "expected": m.expected_map(),
                      "moves": dict(m.moves), "old_rules": sorted(m.old_rules)},
            "peer_index": index,
            "library": {k: files[k] for k in ("files", "staging", "other")},
            "app_files": files["app_files"],
            "catalogue": catalogue, "selection": selection,
        }

    def snapshot(self, ended=False):
        before = device.probe_snapshot(device.PROBE_STATE)
        disk = self.disk_snapshot()
        jobs = device.app_jobs()
        probe = device.probe_snapshot(device.PROBE_STATE)
        if None in (before, probe, disk, jobs):
            return None, ""
        changes = [f"{field} {before[field]} -> {probe[field]}" for field in ("boot", "seq")
                   if before[field] != probe[field]]
        if changes:
            return None, f"adb shell {device.PROBE_STATE}: " + ", ".join(changes)
        return dict(disk, probe=probe, active_jobs=jobs, session_ended=ended), ""

    def checkpoint(self, ended=False, label=None):
        """Waits until the phone is quiet (the idle invariant: transfer idle, no hold, nothing to
        fetch, no app job running or pending) on a consistent snapshot, then checks every invariant
        on that one snapshot. A violation fails at once: a later update must not erase it."""
        observed = snap = None

        def quiet():
            nonlocal observed, snap
            if snap is None:
                candidate, change = self.snapshot(ended)
                if change:
                    return waits.CHANGED, change
                if candidate is None:
                    return None, "could not read the checkpoint snapshot"
                observed = candidate
                observed.update(requested_renames=None if self.model.moves else [], crashes=None)
                violations = oracle.check(observed, require_evidence=False)
                busy = [message for invariant, message in violations if invariant == "idle"]
                if busy:
                    return False, "; ".join(busy)[:600]
                snap = observed
                reject_violations(violations)
                snap["requested_renames"] = self.requested_renames(snap["probe"])
                reject_violations(oracle.check(snap, require_evidence=False))
            # Retry a missing crash read against the pinned quiet snapshot within its deadline.
            crashes = self.read_crashes()
            if crashes is None:
                return None, "could not verify the device crash buffer"
            snap["crashes"] = crashes
            reject_violations(oracle.check(snap))
            return True, ""
        when = "after the session" if ended else "during the session"
        try:
            ok, last = self.w.until(90, f"round {self.round}: the phone is quiet {when}", quiet)
        finally:
            if observed is not None:
                suffix = "-ended" if ended else f"-{label}" if label else ""
                name = f"checkpoint-round{self.round}{suffix}.json"
                with open(os.path.join(self.out, name), "w", encoding="utf-8") as f:
                    json.dump(observed, f, indent=1, ensure_ascii=False)
        if not ok:
            kind = "HARNESS" if last.startswith("unknown") or observed is None else "STUCK"
            raise Failure(kind, None, f"could not verify the checkpoint within the wait's time: {last}")
        # Every invariant held: each carried name becomes what the phone shows, and selected names are settled.
        decided = self.model.settle(set(snap["library"]["files"]))
        if decided:
            self.trace(op="settle", ended=ended, selected=decided)

    def end_session(self):
        """Home: Syncthing stops and its final reconciliation runs; then the app opens again."""
        snapshot = self.probe.read() or self.probe.last
        boot, stops = snapshot["boot"], snapshot["engine"]["stops"]
        shell("input keyevent KEYCODE_HOME")
        self.wait(15, "Avoska has left the screen", device.app_left)
        self.wait(30, "Syncthing stopped after Home",
                  self.probe.holds(lambda d: d["boot"] == boot and d["engine"]["stops"] > stops and not d["engine"]["running"]))
        self.checkpoint(ended=True)
        self.disrupted = int(time.time()) + 1
        self.wait(3, "the clock reaches the next second", lambda: time.time() >= self.disrupted, "HARNESS")
        self.open_app()
        self.wait(120, "the peer has a new connection to the phone",
                  lambda: self.peer.connected_since(self.phone_id, self.disrupted))

    def relay_pair_state(self, connected):
        phone, detail = device.phone_json("/rest/system/connections")
        computer = self.peer.rest("GET", "/rest/system/connections", expected=dict)
        if phone is None or computer is None:
            return None, detail
        pair = [source.get("connections", {}).get(remote) for source, remote in
                ((phone, self.peer.device_id), (computer, self.phone_id))]
        if any(not isinstance(link, dict) or type(link.get("connected")) is not bool for link in pair):
            return None, "a peer omitted its connection state"
        for link in pair:
            if link.get("connected") and not relay.all_relay(link):
                raise Failure("INVARIANT", None, "the private-network pair used a transport other than the relay")
        return all(bool(link.get("connected")) == connected for link in pair), str(pair)[:500]

    def play_relay(self):
        started = time.monotonic()
        servers = self.servers = relay.Servers(self.out, self.args.host_ip, self.wait)
        servers.start_relay()
        servers.start_discovery()
        self.peer.listen, self.peer.address = servers.host_relay, servers.phone_relay
        self.setup_peer()

        def registered():
            status = servers.relay_status()
            if status is None:
                return None, "no relay status"
            return status["numConnections"] > 0, str(status["numConnections"])

        self.wait(90, "the computer registers on the private relay", registered)
        if not servers.announce(self.peer):
            raise Failure("HARNESS", None, "the computer's TLS announcement to private discovery was refused")
        self.wait(30, "private discovery returns only the guest-reachable relay for the computer",
                  lambda: self.equals(servers.addresses(self.peer.device_id), [servers.phone_relay]), "HARNESS")
        options = self.peer.rest("GET", "/rest/config/options", expected=dict)
        if (not options or options.get("listenAddresses") != [servers.host_relay] or
                options.get("globalAnnounceEnabled") or options.get("localAnnounceEnabled")):
            raise Failure("HARNESS", None, "the computer did not start in the relay-only configuration")

        event_path = "/rest/events?events=DeviceConnected&since=0&timeout=0"

        def subscription_ready():
            return True if self.peer.rest("GET", event_path, expected=list) is not None else None
        # Syncthing creates a filtered event subscription on its first read.
        self.wait(30, "the computer is recording connection events before pairing", subscription_ready, "HARNESS")
        self.setup_device()
        options_path = "/rest/config/options"
        # An immediate retry can occur while the relay is down. Bound the next attempt as well.
        ok, detail = device.phone_rest("PATCH", options_path, json.dumps({"relayReconnectIntervalM": 1}))
        if not ok:
            raise Failure("HARNESS", None, f"could not configure the phone's relay retry interval: {detail}")
        self.wait(30, "the phone reports a one-minute relay retry interval",
                  lambda: self.equals((device.phone_json(options_path)[0] or {}).get("relayReconnectIntervalM"), 1),
                  "HARNESS")
        self.pair()

        def discovered():
            cache, detail = device.phone_json("/rest/system/discovery")
            config, _ = device.phone_json(f"/rest/config/devices/{self.peer.device_id}")
            options, _ = device.phone_json("/rest/config/options")
            if None in (config, cache, options):
                return None, detail
            addresses = cache.get(self.peer.device_id, {}).get("addresses")
            return (config.get("addresses") == ["dynamic"] and addresses == [servers.phone_relay] and
                    options.get("globalAnnounceServers") == [servers.phone_discovery] and
                    servers.phone_relay in options.get("listenAddresses", [])), str(addresses)
        self.wait(60, "the phone discovers its dynamic peer through the configured private discovery service", discovered)
        self.wait(120, "both Syncthing endpoints use only relay connections", lambda: self.relay_pair_state(True))
        self.trace(op="private_discovery", addresses=[servers.phone_relay])
        path = self.model.new_path(self.scenario["initial"][0])
        self.phone_has_index()
        self.select(path, True)
        self.sync_accepted()
        self.wait(90, "Sync stages the file through the relay", lambda: self.part_in_flight(path, "SYNC"))

        def proxied():
            status = servers.relay_status()
            if status is None:
                return None, "no relay status"
            return status["numProxies"] > 0 and status["bytesProxied"] > 0, str(status["bytesProxied"])
        self.wait(20, "the private relay records proxied data", proxied)

        servers.stop_relay(reserve=True)
        self.wait(60, "both peers lose their connection when the relay stops", lambda: self.relay_pair_state(False))
        if self.copy_sha(path):
            raise Failure("INVARIANT", "copies", "the file was published before the relay interruption was verified")
        if servers.addresses(self.peer.device_id) != [servers.phone_relay]:
            raise Failure("HARNESS", None, "the private discovery record did not survive the relay outage")
        self.trace(op="relay_off", published=False)
        self.disrupted = int(time.time()) + 1
        self.wait(3, "the clock reaches the next second", lambda: time.time() >= self.disrupted, "HARNESS")
        servers.start_relay()
        self.wait(120, "the computer registers on the restarted relay", registered)
        self.heal(reconnect_limit=180)
        self.wait(90, "the restored connection is relayed on both sides", lambda: self.relay_pair_state(True))
        self.converge()
        self.wait_for_copy(path)
        self.checkpoint(label="relay")
        links = []

        def relayed_events():
            events = self.peer.rest("GET", event_path, expected=list)
            if events is None:
                return None, "no connection journal"
            links[:] = [event["data"].get("type", "") for event in events if event["data"].get("id") == self.phone_id]
            if any(not link.startswith("relay-") for link in links):
                raise Failure("INVARIANT", None, f"the computer reported a non-relay connection: {links}")
            return len(links) >= 2, str(links)
        self.wait(30, "the computer recorded both relay connections", relayed_events)
        self.trace(op="relay_recovered", connection_types=links, path=path)
        total = time.monotonic() - started
        self.log(f"SCALE relay outage and recovery took {total:.0f} s")
        return [round(total, 1)]

    def play_scale(self):
        def fail(message, evidence):
            raise Failure("INVARIANT", None, f"{message}: {evidence}")

        start = time.monotonic()
        profile = self.args.profile
        self.setup_device()
        if profile == "large":
            self.wait(30, "the guest has space for the large download and staging metadata",
                      lambda: (n >= scale.GAP + 512 * 1024**2 if (n := device.free_bytes()) is not None else None, n),
                      "HARNESS")
            (target, offsets) = self.setup_peer(scale.large_fixture, 1)
            count = 1
        elif profile == "api37":
            target = self.setup_peer(scale.api37_fixture, 1)
            count = 1
        else:
            count = scale.INDEX_COUNT
            target = self.setup_peer(scale.index_fixture, count)
        self.pair()
        self.phone_has_index(file_count=count)
        self.select(target.name, True)
        if profile == "api37":
            scale.api37_permission(self, fail)
        self.sync_accepted()
        reused = scale.resume(self, FOLDER, target, fail) if profile == "large" else 0
        scale.publication(self, FOLDER, target, reused, fail)
        self.log(f"SCALE {profile} transfer and verification took {time.monotonic() - start:.0f} s")
        if profile == "large":
            start_vlc = time.monotonic()
            scale.playback(self, target, offsets, fail)
            self.log(f"SCALE VLC open and seek took {time.monotonic() - start_vlc:.0f} s")
        return [round(time.monotonic() - start, 1)]

    def play(self):
        if self.args.profile == "relay":
            return self.play_relay()
        if self.args.profile != "rounds":
            return self.play_scale()
        self.log(f"resilience: seed {self.seed}, {len(self.scenario['plan'])} rounds")
        with open(os.path.join(self.out, "scenario.json"), "w", encoding="utf-8") as f:
            json.dump(self.scenario, f, indent=1, ensure_ascii=False)
        self.setup_peer()
        self.setup_device()
        self.pair()
        timings = []
        for i, rnd in enumerate(self.scenario["plan"], 1):
            self.round = i
            t = time.monotonic()
            self.save_progress("kickoff")
            self.kickoff(rnd["kickoff"])
            for index, step in enumerate(rnd["burst"]):
                self.attempted.add((i, step.get("replay_index", index)))
                self.save_progress(step["op"])
                self.step(step)
            t_burst = time.monotonic()
            self.save_progress("heal")
            self.heal()
            self.save_progress("converge")
            syncs = self.converge()
            t_converge = time.monotonic()
            self.save_progress("checkpoint")
            self.checkpoint()
            t_check = time.monotonic()
            if i == 1:
                self.save_progress("storage and mobile faults")
                self.storage_and_mobile_faults()
                self.save_progress("app actions")
                self.app_actions()
                self.save_progress("deletion on a full phone")
                self.phone_delete_when_full(self.model.new_path(self.scenario["storage"]))
                self.save_progress("phone changes")
                self.phone_changes()
            t_cases = time.monotonic()
            self.save_progress("session end")
            self.end_session()
            done = time.monotonic()
            if self.standby_setup_failure is not None:
                raise self.standby_setup_failure
            self.require_faults(rnd["burst"])
            timings.append(round(done - t, 1))
            self.log(f"ROUND {i} ok in {done - t:.0f} s (kick-off and burst {t_burst - t:.0f} s, heal and converge "
                     f"{t_converge - t_burst:.0f} s with {syncs} Syncs, checkpoint {t_check - t_converge:.0f} s, "
                     f"fixed storage and app cases {t_cases - t_check:.0f} s, "
                     f"session end, checkpoint and reopen {done - t_cases:.0f} s); "
                     f"{len(self.model.files)} files, {len(self.model.selected_paths())} selected; "
                     f"faults: {', '.join(f'{n} x {name}' for name, n in self.faults.get(i, {}).items()) or 'none'}")
        return timings


def download_request_history(probe):
    downloads = probe.get("downloads")
    history = downloads.get("history") if isinstance(downloads, dict) else None
    if isinstance(history, dict) and isinstance(history.get("id"), str) and history["id"]:
        names = history.get("names")
        if isinstance(names, list) and all(isinstance(name, str) for name in names):
            return history
    return None


def reject_violations(violations):
    if violations:
        raise Failure("INVARIANT", violations[0][0], "\n".join(f"  {i}: {m}" for i, m in violations))


def save_diagnostics(out):
    for name, args in (("logcat.txt", ["logcat", "-d"]), ("crash.txt", ["logcat", "-d", "-b", "crash"]),
                       ("overlays.txt", ["shell", "cmd", "overlay", "list", "--user", "0", "android"]),
                       ("ui.xml", ["shell", "cat", "/data/local/tmp/avoska-resilience-ui.xml"]),
                       ("jobscheduler.txt", ["shell", "dumpsys", "jobscheduler", PKG]),
                       ("activities.txt", ["shell", "dumpsys", "activity", "activities"])):
        rc, text = adb(*args, timeout=60)
        if rc == 0:
            with open(os.path.join(out, name), "w", encoding="utf-8") as f:
                f.write(text)
    rc, png = adb("exec-out", "screencap", "-p", timeout=60, binary=True)
    if rc == 0:
        with open(os.path.join(out, "final.png"), "wb") as f:
            f.write(png)


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--profile", choices=("rounds", "index", "large", "api37", "relay"), default="rounds")
    parser.add_argument("--trace", type=Path, help="replay a minimized trace JSON file")
    parser.add_argument("--vlc", default=os.environ.get("E2E_VLC_APK"))
    parser.add_argument("--seed", type=int)
    parser.add_argument("--rounds", type=int, default=3, help="rounds per run, at least 1")
    parser.add_argument("--apk")
    parser.add_argument("--viewer")
    parser.add_argument("--peer")
    parser.add_argument("--out", default=".build/resilience")
    parser.add_argument("--host-ip", default="10.0.2.2")
    parser.add_argument("--bind-ip", default="127.0.0.1")
    parser.add_argument("--check", metavar="SNAPSHOT", help="check the invariants on a saved snapshot")
    args = parser.parse_args()
    if args.check:
        with open(args.check, encoding="utf-8") as f:
            violations = oracle.check(json.load(f))
        for invariant, message in violations:
            print(f"INVARIANT {invariant}: {message}")
        print("every invariant holds" if not violations else f"{len(violations)} violations")
        return 1 if violations else 0
    if args.profile == "large" and not args.vlc:
        parser.error("--vlc or E2E_VLC_APK is required for the large profile")
    if args.trace:
        if args.profile != "rounds":
            parser.error("--trace requires the rounds profile")
        try:
            trace = replay.load_trace(args.trace)
        except (OSError, ValueError, TypeError, KeyError) as e:
            parser.error(f"invalid replay trace: {e}")
        args.seed, args.rounds, args.trace = trace["seed"], trace["rounds"], trace
    if not 1 <= args.rounds <= 30:
        parser.error("--rounds must be between 1 and 30")
    if not (args.apk and args.viewer and args.peer):
        parser.error("--apk, --viewer and --peer are required for a run")
    if args.seed is None:
        args.seed = random.SystemRandom().randrange(1, 10**9)
    os.makedirs(args.out, exist_ok=True)
    if args.trace:
        replay.atomic_json(Path(args.out) / "replay-plan.json", args.trace)
    run = Run(args)
    verdict = {"seed": args.seed, "rounds": args.rounds, "profile": args.profile, "replay": run.replay()}
    code = 0
    try:
        verdict["round_seconds"] = run.play()
        crashes = run.read_crashes()
        if crashes is None:
            raise Failure("HARNESS", None, "could not verify the device crash buffer at the end of the run")
        if crashes:
            raise Failure("INVARIANT", "crash", "\n".join(crashes))
        verdict["result"] = "pass"
        workload = f"{len(verdict['round_seconds'])} rounds" if args.profile == "rounds" else args.profile
        run.log(f"RESILIENCE PASSED: seed {args.seed}, {workload}")
    except Exception as e:  # noqa: BLE001 - every error is a red run with the seed and replay
        site = traceback.extract_tb(e.__traceback__)[-1].name
        problem = str(e)
        if not isinstance(e, Failure):
            problem = f"{type(e).__name__}: {problem}"
            e = Failure("HARNESS", None, traceback.format_exc())
        signature = replay.signature(e.kind, e.invariant, site, problem)
        code = 1
        verdict.update(result="fail", kind=e.kind, invariant=e.invariant, round=run.round, message=str(e), signature=signature)
        if args.profile == "rounds" and run.round:
            verdict["trace"] = run.attempted_prefix()
        run.log(f"RESILIENCE FAILED: seed {args.seed}, round {run.round}, {e.kind}"
                f"{' ' + e.invariant + ' (' + oracle.INVARIANTS.get(e.invariant, '') + ')' if e.invariant else ''}\n{e}\n"
                f"replay: {run.replay()}")
    finally:
        verdict["replay"] = run.replay()  # with the API the run observed
        verdict["faults"] = dict(sum(run.faults.values(), Counter()))
        verdict["api"] = int(run.api) if run.api and run.api.isdecimal() else None
        replay.atomic_json(Path(args.out) / "verdict.json", verdict)
        if verdict.get("trace") and verdict["api"] in (34, 36, 37):
            prior = args.trace.get("reduction") if args.trace else None
            evidence = replay.carry_evidence(verdict["api"], verdict["signature"], verdict["trace"],
                                             prior, os.environ.get("GITHUB_SHA"),
                                             int(os.environ.get("GITHUB_RUN_NUMBER", "0")))
            replay.atomic_json(Path(args.out) / "corpus-candidate.json", evidence)
        run.trace(op="end", result=verdict.get("result", "error"))
        try:
            save_diagnostics(args.out)
        finally:
            run.logcat.stop()
            run.peer.stop()
            if run.servers:
                run.servers.stop()
        with open(os.path.join(args.out, "waits-summary.txt"), "w", encoding="utf-8") as f:
            f.write(waits.summary(os.path.join(args.out, "waits.jsonl")))
    return code


if __name__ == "__main__":
    sys.exit(main())
