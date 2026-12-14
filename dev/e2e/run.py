"""Device phase of the emulator end-to-end harness."""

import http.client
import json
import os
from pathlib import Path
import random
import re
import secrets
import shlex
import urllib.parse

from dev.e2e.device import DEV, PKG, Device, Failure, evaluate, negate, waits
from dev.e2e.ui import UI
from dev.resilience.peer import http_request

FOLDER = "e2e-media"
LABEL = "Test media"
TIMEOUT_FILE = "a [b] {c} #d !e.txt"
SERIES_FILES = ("Series/Episode 01.mkv", "Series/Episode 02.mkv")
STOP_REASON_TIMEOUT = 3
STOP_REASON_CONSTRAINT_CHARGING = 6
STOP_REASON_CONSTRAINT_CONNECTIVITY = 7
BACKGROUND_FILE = "Big video.mkv"
BACKGROUND_BYTES = 67108864
ANNOUNCEMENT = "/data/local/tmp/avoska-announcement.bin"
ANNOUNCEMENTS = 3
MULTICAST_LOCK = "Avoska local discovery"
# The Files banner; the status line also carries when the folder was synced.
OFFLINE_BANNER = "Offline mode is on. The list is from the last connection."


def direct_local(connection):
    """A connection whose every link is direct and marked local by Syncthing."""
    links = [connection["primary"], *connection.get("secondary", [])] if connection["connected"] else []
    return bool(links) and all(link["isLocal"] and not link["type"].startswith("relay-") for link in links)


def counter_since(snapshot, before, group, counter):
    baseline = before[group][counter] if snapshot["boot"] == before["boot"] else 0
    return snapshot[group][counter] - baseline


def background_sync_restarted(snapshot, before):
    return (counter_since(snapshot, before, "job", "starts") > 0
            and snapshot["transfer"]["phase"] == "RUNNING" and not snapshot["session"]["visible"])


def sync_published_with_reuse(snapshot, before, name):
    downloads = snapshot["downloads"]
    return (counter_since(snapshot, before, "downloads", "published") == 1
            and downloads["last"] == name and downloads["reused"] > 0)


def background_transfer_finished(snapshot, before, file_verified):
    restarted = snapshot["boot"] != before["boot"]
    result = snapshot["job"]["result"]
    published_here = (result == "Finished(files=1)" and counter_since(snapshot, before, "downloads", "published") > 0
                      and snapshot["downloads"]["last"] == "Big video.mkv")
    # The file was absent before scheduling. Its verified bytes survive loss of the original probe.
    published_before_restart = (restarted and result == "Finished(files=0)"
                                and snapshot["downloads"]["published"] == 0)
    return (counter_since(snapshot, before, "engine", "stops") > 0 and not snapshot["engine"]["running"]
            and counter_since(snapshot, before, "job", "ends") > 0 and file_verified
            and (published_here or published_before_restart)
            and not snapshot["session"]["visible"] and snapshot["session"]["holds"] == 0)


class Scenario:
    def __init__(self, out):
        self.out = out
        self.device = Device(out)
        self.waits = waits.Waits(out / "waits.jsonl")
        self.ui = UI(self.device, self.wait, self.log)
        self.peer_id = os.environ["PEER_ID"]
        self.peer_dir = Path(os.environ["PEER_DIR"])
        self.phone_id = ""
        self.log_process = None
        self.log_output = None
        self.startup_ready = False
        self.lane = os.environ.get("E2E_LANE", "normal")
        seed = os.environ.get("E2E_DELAY_SEED")
        self.delay_seed = int(seed) if seed else None
        self.random = random.Random(self.delay_seed) if self.delay_seed is not None else None

    def log(self, message):
        print(message, flush=True)
        with (self.out / "result.txt").open("a") as result:
            print(message, file=result)

    def check(self, message):
        self.log(f"CHECK ok: {message}")

    def wait(self, seconds, description, observer, *args):
        last = self.waits.wait(seconds, description, lambda: observer(*args))
        if self.random is not None and not waits.observing():
            milliseconds = self.random.randrange(1, 251)
            with (self.out / "pacing.jsonl").open("a") as out:
                print(json.dumps({"after": description, "delay_ms": milliseconds}), file=out)
            waits.delay_between_actions(milliseconds / 1000)
        return last

    def cursor(self):
        self.wait(20, "the state probe answers", self.device.probe_holds, lambda snapshot: True)
        return self.device.snapshot

    def expect(self, message, predicate):
        if not predicate(self.device.snapshot):
            raise Failure(f"{message} (probe: {self.device.snapshot})")

    def peer(self, method, path, body=None):
        address = os.environ["PEER_GUI"]
        command = [method, f"http://{address}{path}"]
        budget = waits.budget(30)
        if budget is None:
            return None
        headers = {"X-API-Key": os.environ["PEER_KEY"], "Content-Type": "application/json"}
        data = json.dumps(body).encode() if body is not None else None
        try:
            status, raw = http_request(address, method, path, headers, data, budget)
            if 200 <= status < 300:
                return json.loads(raw) if raw else {}
            waits.failure(command, f"HTTP {status}")
        except (OSError, http.client.HTTPException, ValueError) as error:
            waits.failure(command, type(error).__name__)
        return None

    def peer_connections(self):
        """Every connection the peer accepted or made since the first call; Syncthing buffers 1000 events."""
        return self.peer("GET", "/rest/events?events=DeviceConnected&since=0&timeout=0")

    def announce_peer(self):
        """
        The peer's local discovery announcement, with its direct and relay addresses, reaches the
        phone's discovery port a few times. The emulator's network does not pass the host's
        broadcasts, so the packet the peer test binary wrote is sent inside the device.
        """
        addresses = os.environ["PEER_ANNOUNCED"].split()
        self.device.require("push", os.environ["PEER_ANNOUNCEMENT"], ANNOUNCEMENT)
        send = (f"for i in $(seq {ANNOUNCEMENTS}); do timeout 1 nc -u 127.0.0.1 21027 < {ANNOUNCEMENT}; "
                f"sleep 1; done; rm {ANNOUNCEMENT}")
        self.device.require("shell", send)
        self.wait(20, "the peer's announced addresses in the phone's discovery cache", self.device.phone_holds,
                  "/rest/system/discovery", lambda d: d.get(self.peer_id, {}).get("addresses") == addresses)
        self.check(f"the phone's local discovery holds the peer's announcement: {', '.join(addresses)}")

    def peer_address_local(self):
        """
        Syncthing marks a connection local when the peer's address is on a subnet of the phone.
        The emulator's host alias 10.0.2.2 is; a routed host address (broker mode, or another
        E2E_HOST_IP) is listed in the phone's alwaysLocalNets instead.
        """
        host = os.environ["PEER_BEP"].rsplit(":", 1)[0]
        if os.environ["PEER_ON_LINK"] == "1":
            self.check(f"the peer's address {host} is on the emulator's own network")
            return
        ok, _ = self.device.phone("PATCH", "/rest/config/options", {"alwaysLocalNets": [f"{host}/32"]})
        if ok is not True:
            raise Failure("could not list the peer's address as local")
        self.check(f"the peer's routed address {host} is listed in the phone's alwaysLocalNets")

    def verify_direct_history(self):
        events = self.peer_connections()
        if events is None:
            raise Failure("could not read the peer's connection history")
        links = [event["data"] for event in events if event["data"].get("id") == self.phone_id]
        (self.out / "peer-connections.json").write_text(json.dumps(links, indent=1) + "\n")
        relayed = [link for link in links if link.get("type", "").startswith("relay-")]
        if not links or relayed:
            raise Failure(f"the phone connected through a relay or never connected: {links}")
        types = sorted({link["type"] for link in links})
        self.check(f"all {len(links)} connections of the phone since pairing were direct ({', '.join(types)})")

    def multicast_lock_held(self):
        dump = self.device.dump("dumpsys wifi")
        if dump is None:
            return None
        _, header, locks = dump.partition("Multicast Locks held:")
        return None if not header else MULTICAST_LOCK in locks.split("\n\n", 1)[0]

    def peer_command(self, method, path, body=None):
        if self.peer(method, path, body) is None:
            raise Failure(f"peer did not complete {method} {path}")

    def peer_connected(self):
        return evaluate(self.peer("GET", "/rest/system/connections"),
                        lambda data: data["connections"].get(self.phone_id, {}).get("connected", False))

    def wait_disconnected(self):
        self.wait(30, "the peer has disconnected the phone", negate(self.peer_connected))

    def peer_paused(self):
        return evaluate(self.peer("GET", f"/rest/config/devices/{self.phone_id}"), lambda d: d["paused"])

    def pause_peer(self):
        self.peer_command("PATCH", f"/rest/config/devices/{self.phone_id}", {"paused": True})
        self.wait(20, "the phone is marked paused on the peer", self.peer_paused)
        self.wait_disconnected()
        self.set_peer_gate("disconnect")

    def set_peer_gate(self, command):
        status, _ = waits.run(["python3", "-I", str(DEV / "e2e/peer_gate.py"), "set",
                               os.environ["GATE_PORT"], str(command)], timeout=5)
        if status != 0:
            raise Failure(f"peer gate command failed: {command}")

    def hold_transfer(self, allowance=4194304):
        self.set_peer_gate(allowance)

    def open_peer_gate(self):
        self.set_peer_gate("open")
        self.peer_command("PATCH", f"/rest/config/devices/{self.phone_id}", {"paused": False})
        self.wait(20, "the phone is marked unpaused on the peer", negate(self.peer_paused))

    def uidt_running(self):
        dump = self.device.dump(f"dumpsys jobscheduler {PKG}")
        if dump is None:
            return None
        (self.out / "jobscheduler.txt").write_text(dump)
        _, header, active = dump.partition("Active jobs:")
        if not header:
            return None
        active = re.split(r"User-initiated jobs:|Pending jobs:|Recently completed jobs:", active)[0]
        return bool(re.search(r"app\.avoska.*SyncJobService", active))

    def time_out_transfer_job(self):
        out = self.device.read(f"cmd jobscheduler timeout -u 0 {PKG} 71")
        if not out:
            return None
        with (self.out / "jobscheduler-timeout.txt").open("a") as result:
            print(out, file=result)
        return "No matching executing jobs" not in out

    def running_notification_matches(self, pattern):
        return self.notification_matches("710", pattern)

    def notification_matches(self, note_id, pattern):
        keys = self.device.read("cmd notification list")
        if keys is None:
            return None
        key = next((key for key in keys.splitlines() if key.split("|")[1:3] == [PKG, note_id]), None)
        if key is None:
            return False
        note = self.device.read(f"cmd notification get {shlex.quote(key)}")
        if not note:
            return None
        (self.out / f"notification-{note_id}.txt").write_text(note)
        return bool(re.search(pattern, note))

    def battery(self, charging):
        """
        Plugs in a charging battery, or unplugs it, and waits until JobScheduler sees it. Android
        counts a plugged battery as charging once its level rises or reaches 90 %: plugged in at
        50 % it stays "not charging", so the level stays at 95 %.
        """
        if charging:
            for key, value in (("level", "95"), ("ac", "1"), ("status", "2")):
                self.device.shell("dumpsys", "battery", "set", key, value)
        else:
            self.device.shell("dumpsys", "battery", "unplug")
            self.device.shell("dumpsys", "battery", "set", "status", "3")
        state = "charging" if charging else "not charging"
        self.wait(30, f"JobScheduler considers the battery {state}", self.jobs_see_charging, charging)

    def jobs_see_charging(self, charging):
        dump = self.device.dump("dumpsys jobscheduler")
        match = re.search(r"^\s*Considered charging: (true|false)$", dump or "", re.MULTILINE)
        return None if match is None else (match.group(1) == "true") == charging

    def kill_app_process(self):
        """
        Ends the app process the way a low-memory kill does. `am kill` is recorded as a request
        of the user, which WorkManager takes for a force stop and answers by rescheduling all
        work, cancelling the job of a worker that has just started.
        """
        pid = self.device.read(f"pidof {PKG}")
        if not pid or not pid.strip().isdigit():
            return None
        return self.device.app_read("kill", "-9", pid.strip()) is not None

    def app_process_gone(self):
        answer = self.device.completed(f"pidof {PKG}")
        if answer is None:
            return None
        status, raw = answer
        return status != 0 and not raw.strip()

    def app_jobs(self):
        """The system's state of the app's jobs, kept for a failed wait."""
        dump = self.device.dump(f"dumpsys jobscheduler {PKG}")
        if dump is not None:
            (self.out / "jobscheduler.txt").write_text(dump)
        return dump

    def second_try_started(self):
        """
        Ends the 15-minute delay of the work that starts an interrupted run once more. Android puts
        the job of a killed process back, but can look at it only hours later, with its next event.
        """
        dump = self.app_jobs()
        if dump is None:
            return None
        for job in re.split(r"^  JOB ", dump, flags=re.MULTILINE)[1:]:
            name = re.match(r"(\S+):u0a\d+/(\d+):", job)
            if name and re.search(r"^\s*Minimum latency: \+1[45]m", job, re.MULTILINE):
                namespace, number = name.groups()
                out = self.device.read(f"cmd jobscheduler run -f -u 0 -n {namespace} {PKG} {number}")
                return None if out is None else "Running job" in out
        return False

    def app_process_replaced(self, killed):
        """Reads only the process list: a question to the app itself would start its process."""
        answer = self.device.completed(f"pidof {PKG}")
        if answer is None or self.app_jobs() is None:
            return None
        status, raw = answer
        return status == 0 and raw.decode().strip() not in ("", killed)

    def peer_sequence(self, name):
        info = self.peer("GET", f"/rest/db/file?folder={FOLDER}&file={urllib.parse.quote(name)}")
        sequence = None if info is None else info.get("global", {}).get("sequence")
        return sequence if type(sequence) is int else None

    def edit_on_peer(self, name, size):
        """New bytes for a file on the peer, indexed there before the phone hears of them."""
        seen = {}

        def indexed():
            seen["sequence"] = self.peer_sequence(name)
            return None if seen["sequence"] is None else True

        self.wait(20, f"the peer's index entry of {name}", indexed)
        before = seen["sequence"]
        (self.peer_dir / name).write_bytes(os.urandom(size))
        self.peer_command("POST", f"/rest/db/scan?folder={FOLDER}")
        self.wait(60, f"the peer indexed the edited {name}",
                  lambda: (lambda now: None if now is None else now > before)(self.peer_sequence(name)))

    def paused_for_network(self):
        def paused():
            reasons = {"Sync is set to Wi-Fi only", "No network connection"}
            return self.ui.named("Sync paused") is not None and any(
                reasons.intersection(text.splitlines()) for text in self.ui.texts
            )

        return self.ui.query(paused)

    def wifi_on(self):
        out = self.device.read("settings get global wifi_on")
        return {"0": False, "1": True, "2": True, "3": True}.get(out)

    def wifi_associated(self):
        out = self.device.read("cmd wifi status")
        if out is None or not out.startswith(("Wifi is enabled", "Wifi is disabled")):
            return None
        return any(line.startswith("Wifi is connected to ") for line in out.splitlines())

    def prepare_wifi(self):
        self.device.shell("svc", "wifi", "enable")
        self.wait(30, "Wi-Fi is on for the transfer fixture", self.wifi_on)
        if self.wifi_associated() is not True:
            self.device.shell("cmd", "wifi", "connect-network", "AndroidWifi", "open")
        self.wait(60, "the emulator associates with Wi-Fi before pairing", self.wifi_associated)
        self.device.shell("svc", "data", "disable")

    def automatic_sync(self, enabled):
        """Allows or holds automatic runs; the Sync button cases hold them so a selection waits for Sync."""
        state = "allowed" if enabled else "held"
        value = str(enabled).lower()
        self.wait(20, f"automatic sync {state}", lambda: self.device.command("automaticSync", enabled=value))

    def synced_shown(self):
        return self.ui.query(lambda: any("Synced just now" in text for text in self.ui.texts))

    def select_and_sync(self, name):
        self.wait(25, "the previous transfer has left the Sync bar", self.ui.has, "Sync")
        self.ui.tap_switch(name)
        self.wait(25, f"Sync enabled for {name}", self.ui.enabled, "Sync")
        self.ui.tap("Sync")
        self.wait(30, f"UIDT starts for {name}", self.uidt_running)

    def matches_peer_file(self, name):
        return self.device.matches_peer_file(self.peer_dir, name)

    def removal_settled(self):
        files = self.device.library_files()
        catalogue = self.device.app_read("cat", "files/catalogue.json")
        selection = self.device.app_read("cat", "files/selection.json")
        for name, value in (("library.txt", files), ("catalogue.json", catalogue), ("selection.json", selection)):
            if value is not None:
                (self.out / f"removal-{name}").write_text(value)
        if None in (files, catalogue, selection):
            return None
        if files:
            return False
        answers = (evaluate(catalogue, lambda d: d["folders"] == {}),
                   evaluate(selection, lambda d: d.get("removing", {}) == {}))
        return None if None in answers else all(answers)

    def deselect_with_dialog(self, name):
        self.ui.tap_switch(name)
        self.wait(15, f"remove confirmation for {name}", self.ui.has, "Remove from device?")

    def setting(self, namespace, key, value, optional=False):
        self.device.shell("settings", "put", namespace, key, value)
        observed = self.device.read(f"settings get {namespace} {key}")
        if observed == value:
            self.log(f"device: {namespace} {key} = {value}")
        elif optional and observed is not None:
            self.log(f"device: {namespace} {key} reads {observed!r} after setting {value!r}")
        else:
            raise Failure(f"device setting {namespace} {key} reads {observed!r} after setting {value!r}")

    def observe_text(self, command, predicate):
        out = self.device.read(command)
        return None if out is None else predicate(out)

    def night_mode(self, mode):
        self.ui.act("cmd", "uimode", "night", mode)
        self.wait(10, f"night mode is {mode}", self.observe_text, "cmd uimode night",
                  lambda out: f"Night mode: {mode}" in out)
        self.wait(20, f"the UI is idle in night mode {mode}", self.ui.dump)

    def device_setup(self):
        self.wait(600, "System UI ready", self.device.system_ui_ready)
        self.startup_ready = True
        for key in ("window_animation_scale", "transition_animation_scale", "animator_duration_scale"):
            self.setting("global", key, "0")
        self.setting("global", "stay_on_while_plugged_in", "7")
        self.setting("secure", "immersive_mode_confirmations", "confirmed")
        self.setting("global", "sysui_demo_allowed", "1")
        self.setting("global", "wifi_wakeup_enabled", "0")
        self.ui.key("WAKEUP")
        self.wait(20, "the screen is on", self.observe_text, "dumpsys power",
                  lambda out: "mWakefulness=Awake" in out)
        self.ui.act("wm", "dismiss-keyguard")
        self.ui.act("cmd", "uimode", "night", "no")
        self.wait(10, "night mode is off", self.observe_text, "cmd uimode night",
                  lambda out: "Night mode: no" in out)
        self.prepare_wifi()

    def screenshot(self, name):
        for theme, mode in (("light", "no"), ("dark", "yes")):
            self.night_mode(mode)
            if self.device.capture(self.out / "screens" / f"real-{name}-{theme}.png") is None:
                raise Failure(f"could not capture {name} in {theme} mode")
        self.night_mode("no")

    def transfer_screenshot(self, name):
        if self.device.capture(self.out.parent / "screenshots" / f"{name}.png") is None:
            raise Failure(f"could not capture {name}")

    def device_millis(self):
        ns = self.device.read("date +%s%N")
        if ns is None or re.fullmatch(r"[0-9]{19}", ns) is None:
            raise Failure("could not read the device clock")
        return int(ns) // 1_000_000

    def stop_within(self, start, what):
        elapsed = self.device.snapshot["engine"]["stoppedAt"] - start
        self.log(f"Syncthing stopped {elapsed} ms after {what} (limit 5000 ms, device clock)")
        if not 0 <= elapsed <= 5000:
            raise Failure(f"Syncthing took {elapsed} ms to stop after {what}")

    def log_access(self):
        if waits.observing():
            raise Failure("a wait reached a diagnostic log")

    def start_log_record(self):
        self.log_access()
        self.device.require("logcat", "-c")
        self.log_output = (self.out / "logcat-stream.txt").open("wb")
        self.log_process = waits.start(["adb", "logcat", "-b", "main,system,crash", "-D", "-v", "epoch"],
                                       self.log_output)
        self.marker = f"crash-interval-{secrets.token_hex(8)}"
        status, _ = waits.run(["python3", "-I", str(DEV / "crash-coverage.py"), "mark", self.marker], timeout=30)
        if status != 0:
            raise Failure("could not mark the crash buffer")

    def verify_crash_buffer(self):
        self.log_access()
        path = self.out / "crash.txt"
        path.write_text(self.device.require("logcat", "-d", "-b", "crash", "-v", "epoch").replace("\r", ""))
        status, result = waits.run(
            ["python3", "-I", str(DEV / "crash-coverage.py"), "check", str(path), self.marker, PKG], timeout=30
        )
        if status != 0:
            raise Failure(f"crash buffer check failed (status {status}): {result.strip()}")

    def collect_diagnostics(self, success):
        self.log_access()
        if self.startup_ready:
            try:
                captured = self.device.capture(self.out / ("final.png" if success else "failure.png"))
                if success and captured is None:
                    raise Failure("could not capture final.png with System UI ready and the screen clear")
            except Failure as error:
                self.log(f"CHECK FAILED: {error}")
                success = False
        rc, result = self.device.adb("logcat", "-d")
        if rc == 0:
            (self.out / "logcat.txt").write_text(result)
        waits.stop(self.log_process)
        if self.log_output is not None:
            self.log_output.close()
        return success

    def wait_probe(self, seconds, description, predicate):
        self.wait(seconds, description, self.device.probe_holds, predicate)

    def transfer_cases(self):
        ui, device = self.ui, self.device
        self.wait(25, "Sync available for Notes.pdf", ui.enabled, "Sync")
        before = self.cursor()
        self.automatic_sync(True)
        self.wait(90, "Notes.pdf downloads by itself", self.matches_peer_file, "Notes.pdf")
        self.wait(25, "the automatic sync has ended", ui.has, "Sync")
        self.wait(20, "the folder header says it was synced just now", self.synced_shown)
        self.cursor()
        self.expect("the automatic sync publishes exactly Notes.pdf without a Sync job",
                    lambda d: d["downloads"]["published"] == before["downloads"]["published"] + 1
                    and d["downloads"]["last"] == "Notes.pdf" and d["job"]["starts"] == before["job"]["starts"])
        self.check("a selected file downloads by itself byte-for-byte, only that file, and the folder shows Synced just now")
        self.automatic_sync(False)

        self.wait(20, "Big video.mkv is absent before background Sync", negate(self.device.library_has), "Big video.mkv")
        before = self.cursor()
        self.hold_transfer()
        self.select_and_sync("Big video.mkv")
        self.wait(25, "the running job has staged bytes", device.has_part)
        self.wait(10, "the Sync job holds the multicast lock for local discovery", self.multicast_lock_held)
        self.check("the running Sync job holds the multicast lock for local discovery")
        self.transfer_screenshot("sync-running")
        self.pause_peer()
        ui.go_home()
        self.wait(10, "UIDT job stays running at Home", self.uidt_running)
        ui.open_shade()
        self.wait(20, "running notification", self.running_notification_matches, r"android\.title=.*Syncing · [0-9]+%")
        self.transfer_screenshot("notification")
        ui.close_shade()
        # The CI transport collector observes this marker independently of the waits.
        if os.environ.get("AVOSKA_ADB_TRANSPORT_IMAGE"):
            device.adb("shell", "log -t AvoskaE2E 'before the background completion'", timeout=2)
        self.open_peer_gate()
        self.wait(130, "background download publishes Big video.mkv", self.matches_peer_file, "Big video.mkv")
        self.wait_probe(30, "the background job publishes Big video.mkv and its session stops",
                        lambda d: background_transfer_finished(d, before, file_verified=True))
        self.check("UIDT remains active at Home and publishes the file byte-for-byte")
        self.wait_disconnected()
        ui.open_app()
        self.wait(45, "peer has a new connection after background completion", self.peer_connected)

        before = self.cursor()
        self.hold_transfer()
        self.select_and_sync("Big resume.mkv")
        self.wait(25, "resume fixture stages its first blocks", device.has_part)
        self.pause_peer()
        self.wait(15, "waiting notification after pausing the peer",
                  self.running_notification_matches, r"android\.text=.*Waiting for a device")
        ui.go_home()
        ui.open_shade()
        self.wait(15, "notification Stop action", ui.has, "Stop")
        stops = self.cursor()["engine"]["stops"]
        ui.tap("Stop")
        ui.close_shade()
        self.wait_probe(25, "Stop closes Syncthing in the background", lambda d: d["engine"]["stops"] > stops)
        self.wait(10, "the partial download remains after Stop", device.has_part)
        self.wait_probe(20, "the job ended by Stop with nothing published and Syncthing stopped",
                        lambda d: d["job"]["ends"] > before["job"]["ends"] and d["job"]["result"] == "Stopped"
                        and d["downloads"]["published"] == before["downloads"]["published"] and not d["engine"]["running"])
        self.open_peer_gate()
        self.check("Stop ends UIDT and Syncthing and preserves a partial file")

        self.wait_disconnected()
        ui.open_app()
        self.wait(45, "peer has a new connection for resume", self.peer_connected)
        self.wait(25, "Sync resumes the pending file", ui.enabled, "Sync")
        before_start = self.cursor()
        self.hold_transfer(0)
        ui.tap("Sync")
        self.wait(25, "UIDT resumes the pending file", self.uidt_running)
        self.wait_probe(25, "the resume job has started", lambda d: counter_since(d, before_start, "job", "starts") == 1)
        self.pause_peer()
        device.shell("svc", "wifi", "disable")
        self.wait(15, "Wi-Fi is off", negate(self.wifi_on))
        self.wait(35, "network pause in the app", self.paused_for_network)
        self.wait(15, "Change action in the Sync bar", ui.enabled, "Change")
        self.transfer_screenshot("sync-paused")
        ui.tap("Change")
        self.wait(15, "Change opens Sync network", ui.has, "Sync network")
        ui.key("BACK")
        self.wait(15, "the paused Sync bar returns", self.paused_for_network)
        ui.open_shade()
        ui.expand_notification("Waiting for an allowed network")
        self.wait(15, "Stop in the waiting notification", ui.has, "Stop")
        self.transfer_screenshot("notification-paused")
        ui.close_shade()
        ui.go_home()
        self.wait_probe(15, "Avoska is in the background", lambda d: not d["session"]["visible"])
        before_retry = self.cursor()
        device.shell("svc", "wifi", "enable")
        self.wait(15, "Wi-Fi is on", self.wifi_on)
        self.wait(120, "JobScheduler runs Sync again when Wi-Fi returns", self.uidt_running)
        self.wait_probe(20, "Sync restarted in the background without user action",
                        lambda d: background_sync_restarted(d, before_retry))
        self.open_peer_gate()
        self.wait(120, "Wi-Fi returns and the peer has a new phone connection", self.peer_connected)
        self.wait(130, "resumed download matches the peer", self.matches_peer_file, "Big resume.mkv")
        self.wait_probe(20, "the engine published the resumed download reusing staged blocks",
                        lambda d: sync_published_with_reuse(d, before_retry, "Big resume.mkv"))
        self.check("Sync resumes in the background when Wi-Fi returns and completes using staged blocks")

        ui.open_app()
        self.system_timeout()
        self.update_and_delete()
        self.background_cases()
        self.restricted_background_case()

    def system_timeout(self):
        ui = self.ui
        self.wait(25, "the resumed transfer has ended", ui.has, "Sync")
        ui.tap_switch(TIMEOUT_FILE)
        self.wait(20, "Sync available for the failure fixture", ui.enabled, "Sync")
        before = self.cursor()
        # The zero-byte allowance holds the transfer while the connection stays established.
        self.hold_transfer(0)
        ui.tap("Sync")
        self.wait(20, "UIDT starts for failure fixture", self.uidt_running)
        self.wait_probe(20, "the connected failure fixture is running",
                        lambda d: d["job"]["starts"] > before["job"]["starts"] and d["transfer"]["phase"] == "RUNNING")
        self.wait(20, "the failure fixture still has a peer connection", self.peer_connected)
        self.wait(20, "the system times out the executing transfer job", self.time_out_transfer_job)
        self.wait_probe(25, "the timeout ends the job with the system failure result",
                        lambda d: d["job"]["stops"] == before["job"]["stops"] + 1
                        and d["job"]["stopReason"] == STOP_REASON_TIMEOUT
                        and d["job"]["ends"] == before["job"]["ends"] + 1
                        and d["job"]["result"] == "Failed(reason=OTHER)")
        self.wait(30, "failure in Sync bar", ui.has, "Sync failed")
        self.transfer_screenshot("sync-failed")
        ui.open_shade()
        self.wait(15, "failure notification", ui.has, "Sync failed")
        self.transfer_screenshot("notification-failed")
        ui.close_shade()
        self.check("system timeout reports the expected stop reason and failure in the bar and notification")
        ui.tap_switch(TIMEOUT_FILE)
        self.wait(15, "the timeout fixture switch turns off", negate(ui.checked), TIMEOUT_FILE)
        self.set_peer_gate("open")

    def update_and_delete(self):
        ui, device = self.ui, self.device
        self.automatic_sync(True)
        (self.peer_dir / "Notes.pdf").write_bytes(os.urandom(230000))
        self.peer_command("POST", f"/rest/db/scan?folder={FOLDER}")
        self.wait(90, "WorkManager replaces edited Notes.pdf without Sync", self.matches_peer_file, "Notes.pdf")
        self.wait(25, "the automatic update has ended", ui.has, "Sync")
        self.check("a selected file is updated by WorkManager without pressing Sync")
        self.automatic_sync(False)
        (self.peer_dir / "Notes.pdf").rename(self.peer_dir.parent / "deleted-notes.pdf")
        self.peer_command("POST", f"/rest/db/scan?folder={FOLDER}")
        self.wait(45, "phone receives an explicit tombstone", device.phone_holds,
                  f"/rest/db/file?folder={FOLDER}&file=Notes.pdf", lambda d: d["global"].get("deleted", False))
        self.wait(45, "tombstoned file disappears from the list", negate(ui.has), "Notes.pdf")
        self.wait(10, "the tombstoned copy stays while the session runs", device.library_has, "Notes.pdf")
        stops = self.cursor()["engine"]["stops"]
        ui.go_home()
        self.wait_probe(30, "the browsing session stops after the deletion", lambda d: d["engine"]["stops"] > stops)
        self.wait(10, "the tombstoned copy is cleaned up", negate(device.library_has), "Notes.pdf")
        self.check("a tombstoned copy is cleaned up when browsing ends")
        self.wait_disconnected()
        ui.open_app()
        self.wait(45, "peer has a new connection after the delete", self.peer_connected)

    def background_cases(self):
        """
        A background period runs in a process the user did not start: an edited file arrives, and
        a run stopped mid-file by unplugging or by leaving the allowed network resumes from its part.
        """
        ui, device = self.ui, self.device
        name = BACKGROUND_FILE
        self.wait(25, "the previous transfer has left the Sync bar", ui.has, "Sync")
        self.wait(10, f"{name} is on the device", device.library_has, name)
        stops = self.cursor()["engine"]["stops"]
        ui.go_home()
        self.wait_probe(30, "Syncthing stopped after Home", lambda d: d["engine"]["stops"] > stops)
        self.wait_disconnected()
        self.battery(charging=False)
        self.edit_on_peer(name, BACKGROUND_BYTES)
        self.hold_transfer()
        before = self.cursor()
        # What the periodic worker does when its 6 hours are due: WorkManager does not run a
        # periodic worker before its time, so the period is started through its debug command.
        self.wait(20, "a due background period starts a run that waits for charging",
                  lambda: device.command("backgroundPeriod", tier="PERIODIC"))
        self.wait(20, "the app process is killed", self.kill_app_process)
        self.wait(20, "the app process is gone", self.app_process_gone)
        self.battery(charging=True)
        self.wait(180, "charging starts the app process for the run", negate(self.app_process_gone))
        self.wait_probe(60, "the run works in the new process with Avoska closed",
                        lambda d: d["boot"] != before["boot"] and d["worker"]["starts"] == 1
                        and d["worker"]["tier"] == "PERIODIC" and not d["session"]["visible"])
        self.wait(150, "the background run stages the edited file", device.has_part, (FOLDER, name))
        self.wait(30, "the background notification shows files and sizes",
                  self.notification_matches, "711", r"android\.text=.*0 of 1 file · ")
        self.check("a background period fetches an edited file in a process it started, with files and sizes shown")

        before_kill = self.cursor()
        killed = (device.read(f"pidof {PKG}") or "").strip()
        self.wait(20, "the app process is killed in the middle of the file", self.kill_app_process)
        self.wait_disconnected()
        self.hold_transfer()
        self.wait(30, "the second try of the interrupted run is due", self.second_try_started)
        self.wait(60, "the app process is back with nobody asking for it", self.app_process_replaced, killed)
        self.wait(10, "the part remains after the kill", device.has_part, (FOLDER, name))
        self.wait_probe(120, "the interrupted run works again in the new process",
                        lambda d: d["boot"] != before_kill["boot"] and d["worker"]["starts"] == 1
                        and d["worker"]["tier"] == "PERIODIC" and d["transfer"]["phase"] == "RUNNING"
                        and not d["session"]["visible"])
        self.wait(60, "the run has a connection after the kill", self.peer_connected)
        self.check("a run whose process is killed mid-file starts again by itself and keeps its part")

        self.battery(charging=False)
        self.wait_probe(60, "unplugging stops the run and its session",
                        lambda d: d["worker"]["stops"] == 1 and d["worker"]["stopReason"] == STOP_REASON_CONSTRAINT_CHARGING
                        and d["session"]["holds"] == 0 and not d["engine"]["running"])
        self.wait(10, "the part remains after the stop", device.has_part, (FOLDER, name))
        self.check("unplugging stops a periodic run and keeps its part")

        self.wait_disconnected()
        self.hold_transfer()
        stopped = self.cursor()
        self.battery(charging=True)
        self.wait_probe(180, "charging again starts the run again",
                        lambda d: counter_since(d, stopped, "worker", "starts") == 1
                        and d["transfer"]["phase"] == "RUNNING" and d["transfer"]["kind"] == "UPDATE")
        self.wait(60, "the run has a connection again", self.peer_connected)
        device.shell("svc", "wifi", "disable")
        self.wait(15, "Wi-Fi is off", negate(self.wifi_on))
        # WorkManager stops the run for its network, unless the run paused for it first.
        self.wait_probe(60, "leaving the allowed network ends the run and its session",
                        lambda d: (counter_since(d, stopped, "worker", "stops") == 1
                                   and d["worker"]["stopReason"] == STOP_REASON_CONSTRAINT_CONNECTIVITY
                                   or counter_since(d, stopped, "worker", "ends") == 1
                                   and d["worker"]["result"] == "Paused(reason=NETWORK)")
                        and d["session"]["holds"] == 0 and not d["engine"]["running"])
        self.check("leaving the allowed network ends a periodic run")

        # The phone's close cannot leave it without Wi-Fi, so the peer would hold the connection
        # until its ping timeout; the gate drops it instead.
        self.set_peer_gate("disconnect")
        self.wait_disconnected()
        self.open_peer_gate()
        device.shell("svc", "wifi", "enable")
        self.wait(15, "Wi-Fi is on", self.wifi_on)
        self.wait(240, "the edited file arrives in the background", self.matches_peer_file, name)
        self.wait_probe(60, "the run published the edited file reusing its part and ended",
                        lambda d: sync_published_with_reuse(d, before, name)
                        and d["worker"]["result"] == "Finished(files=1)" and not d["session"]["visible"])
        self.check("the periodic run resumes from its part when charging and Wi-Fi return, with Avoska closed")
        self.battery(charging=True)
        device.shell("dumpsys", "battery", "reset")
        self.wait_disconnected()
        ui.open_app()
        self.wait(45, "peer has a new connection after the background runs", self.peer_connected)
        self.automatic_sync(False)

    def restricted_background_case(self):
        """With background use restricted, leaving the app says that an update waits; Sync now syncs."""
        ui, device = self.ui, self.device
        name = BACKGROUND_FILE
        self.wait(25, "the previous transfer has left the Sync bar", ui.has, "Sync")
        self.edit_on_peer(name, 1048576)
        self.wait_probe(60, f"the phone lists the new {name} as waiting",
                        lambda d: d["reconcile"]["auto"].get(FOLDER, 0) >= 1)
        device.shell("cmd", "appops", "set", PKG, "RUN_ANY_IN_BACKGROUND", "ignore")
        try:
            ui.go_home()
            ui.open_shade()
            ui.expand_notification("Update waiting")
            self.wait(15, "Sync now in the notice", ui.has, "Sync now")
            before = self.cursor()
            ui.tap("Sync now")
            self.wait(20, "Sync now opens Avoska", ui.avoska_on_top)
            self.wait_probe(30, "Sync now starts a Sync", lambda d: counter_since(d, before, "job", "starts") == 1)
            self.wait(120, f"the new {name} arrives", self.matches_peer_file, name)
            self.wait_probe(30, "the Sync ends", lambda d: counter_since(d, before, "job", "ends") == 1)
        finally:
            device.shell("cmd", "appops", "set", PKG, "RUN_ANY_IN_BACKGROUND", "allow")
        self.check("restricted background: leaving the app notes the waiting update, and Sync now downloads it")

    def series_has_part(self, *, with_bytes=True):
        present = [self.device.has_part((FOLDER, name), with_bytes=with_bytes) for name in SERIES_FILES]
        return True if True in present else (None if None in present else False)

    def deselect_in_flight(self):
        ui, device = self.ui, self.device
        ui.tap_switch("Series")
        self.wait(15, "the fresh Series fixture is selected", ui.checked, "Series")
        self.wait(25, "Sync available for Series", ui.enabled, "Sync")
        before = self.cursor()
        self.wait(15, "the Series fixture has no previous parts", negate(lambda: self.series_has_part(with_bytes=False)))
        self.hold_transfer()
        ui.tap("Sync")
        self.wait(25, "UIDT starts for Series", self.uidt_running)
        self.wait(25, "the active Series job stages a fresh episode", self.series_has_part)
        self.pause_peer()
        ui.tap_switch("Series")
        self.wait(15, "the Series switch turns off", negate(ui.checked), "Series")
        self.wait(20, "the part of the deselected folder is gone while the peer is paused",
                  negate(lambda: self.series_has_part(with_bytes=False)))
        self.wait(30, "the Sync job ends after the deselect", negate(self.uidt_running))
        self.wait_probe(20, "the app reports the end of the Series job", lambda d: d["job"]["ends"] > before["job"]["ends"])
        self.expect("deselecting during Sync finishes with zero publications",
                    lambda d: d["job"]["result"] == "Finished(files=0)"
                    and d["downloads"]["published"] == before["downloads"]["published"])
        self.wait(20, "the Sync bar returns to idle", ui.has, "Sync")
        for name in ("Episode 01.mkv", "Episode 02.mkv"):
            self.wait(10, f"no copy of {name} remains", negate(device.library_has), name)
        self.wait(20, "the peer is still paused after the job finishes", self.peer_paused)
        self.check("deselecting a folder mid-Sync removes its parts and finishes while the peer is paused")
        self.open_peer_gate()
        self.wait(45, "the peer reconnects after deselect", self.peer_connected)

    def deselect_cases(self):
        ui, device = self.ui, self.device
        self.deselect_in_flight()
        self.deselect_with_dialog("Big video.mkv")
        self.transfer_screenshot("deselect-confirm")
        ui.tap("Remove")
        self.wait(20, "Big video.mkv removed", negate(device.library_has), "Big video.mkv")
        self.transfer_screenshot("deselect-done")
        self.deselect_with_dialog("Big resume.mkv")
        ui.tap("Remove")
        self.wait(20, "Big resume.mkv removed", negate(device.library_has), "Big resume.mkv")
        self.wait(20, "an empty library, catalogue and removal journal", self.removal_settled)
        self.check("deselecting on-device files asks first and empties the library, catalogue and journal")

    def sizes_case(self):
        ui = self.ui
        sizes = os.environ["E2E_SIZES"].split()
        self.wait(25, "the previous transfer has left the Sync bar", ui.has, "Sync")
        ui.tap_switch("Sizes")
        self.wait(25, "Sync enabled for Sizes", ui.enabled, "Sync")
        before = self.cursor()
        ui.tap("Sync")
        self.wait_probe(30, "the Sync job for Sizes starts", lambda d: d["job"]["starts"] > before["job"]["starts"])
        for size in sizes:
            self.wait(60, f"Sizes/{size}.bin matches the peer", self.matches_peer_file, f"Sizes/{size}.bin")
        self.wait_probe(30, "the Sync job for Sizes ends", lambda d: d["job"]["ends"] > before["job"]["ends"])
        self.expect("the Sync of Sizes finished with every file",
                    lambda d: d["job"]["result"] == f"Finished(files={len(sizes)})")
        self.check(f"files of {' '.join(sizes)} bytes arrive with the peer's SHA-256")
        self.deselect_with_dialog("Sizes")
        ui.tap("Remove")
        self.wait(20, "an empty library, catalogue and removal journal after Sizes", self.removal_settled)
        self.check("deselecting Sizes removes its files")

    def file_names(self):
        names = {path.split("/", 1)[0] for path in os.environ["E2E_PEER_NAMES"].splitlines()
                 if path != "Big resume.mkv"}

        def listed():
            (self.out / "files-texts.txt").write_text("\n".join(self.ui.texts) + "\n")
            return names <= set(self.ui.texts)
        return self.ui.query(listed)

    def series_listed(self):
        return self.ui.query(lambda: {"Episode 01.mkv", "Episode 02.mkv"} <= set(self.ui.texts))

    def verify_engine_mapping(self):
        pid = self.device.snapshot["pid"]
        if type(pid) is not int or pid <= 0:
            raise Failure(f"invalid app process ID {pid!r}")
        maps = self.device.app_read("cat", f"/proc/{pid}/maps")
        if maps is None:
            raise Failure("could not read the app memory mappings")
        (self.out / "maps.txt").write_text(maps)
        start, end = map(int, os.environ["GOJNI_RANGE"].split(":"))
        for line in maps.splitlines():
            fields = line.split()
            if len(fields) >= 6 and fields[5].endswith("/base.apk") and start <= int(fields[2], 16) < end:
                self.log(f"maps: {line.strip()}")
                self.check(f"libgojni.so mapped in the app process from base.apk (pid {pid})")
                return
        raise Failure(f"libgojni.so (base.apk bytes {start}:{end}) is not mapped in the app process")

    def pair(self, playback):
        ui, device = self.ui, self.device
        ui.open_app()
        self.wait_probe(60, "Syncthing started in the app", lambda d: d["engine"]["running"] and d["engine"]["deviceId"])
        self.phone_id = device.snapshot["engine"]["deviceId"]
        self.check(f"Syncthing started in-process, phone device ID {self.phone_id}")
        self.verify_engine_mapping()

        if self.peer_connections() is None:
            raise Failure("could not start recording the peer's connections")
        self.peer_command("PUT", f"/rest/config/devices/{self.phone_id}",
                          {"deviceID": self.phone_id, "name": "e2e phone", "addresses": ["dynamic"]})
        devices = [{"deviceID": device_id} for device_id in (self.peer_id, self.phone_id)]
        self.peer_command("PATCH", f"/rest/config/folders/{FOLDER}", {"devices": devices})
        self.check(f"peer shares {LABEL!r} with the phone")
        self.wait(30, "Add a device screen", ui.has, "Add device")
        ui.type_device_id(self.peer_id, self.waits.until)
        ui.key("ENTER")
        self.wait(30, "phone config has the peer with Syncthing Auto Accept off", device.phone_holds,
                  f"/rest/config/devices/{self.peer_id}", lambda d: d["autoAcceptFolders"] is False)
        self.check("peer device added through the app UI")
        self.peer_address_local()
        self.announce_peer()
        self.wait(90, "phone connected to the peer", self.peer_connected)
        self.check("phone and peer connected")
        self.wait(30, "the phone reports a direct local connection", device.phone_holds,
                  "/rest/system/connections", lambda d: direct_local(d["connections"][self.peer_id]))
        self.check("the phone reaches the peer on the local network directly, never through a relay")
        # The discovery cache ends with each Syncthing restart: later scenarios dial a static address.
        address = f"tcp://{os.environ['PEER_BEP']}"
        ok, _ = device.phone("PATCH", f"/rest/config/devices/{self.peer_id}", {"addresses": [address]})
        if ok is not True:
            raise Failure("could not set the peer address")
        self.check(f"static peer address {address} set on the phone for the later scenarios")

        self.wait(60, "Files screen opens automatically and lists the peer's files", ui.has,
                  "Clips" if playback else "Big video.mkv")
        ui.tap("Dismiss")
        self.wait(20, "the Introducer prompt is dismissed", negate(ui.has), "Bring them in")
        if playback:
            return
        self.wait(20, "Files screen lists peer names", self.file_names)
        self.check("Files screen shows the peer names, including special characters")
        if os.environ["SCREENSHOTS"] == "1":
            self.screenshot("files")
        ui.tap("Series")
        self.wait(20, "Series folder lists both episodes", self.series_listed)
        self.check("subdirectory Series lists both episodes")
        ui.key("BACK")
        self.wait(20, "Files screen after Back", ui.has, "Notes.pdf")

    def verify_selective_sync(self):
        ui, device = self.ui, self.device
        self.wait(30, "phone folder is receive-only", device.phone_holds, f"/rest/config/folders/{FOLDER}",
                  lambda d: d["type"] == "receiveonly")
        self.wait(30, "phone folder ignores *", device.phone_holds, f"/rest/db/ignores?folder={FOLDER}",
                  lambda d: d["ignore"] == ["*"])
        self.check("phone folder: receive-only, ignores [*]")
        self.automatic_sync(False)
        ui.tap_switch("Notes.pdf")
        self.wait(20, "Notes.pdf switch turns on", ui.checked, "Notes.pdf")
        self.wait(20, "selection stored in files/selection.json", device.device_json_holds, "files/selection.json",
                  lambda d: "Notes.pdf" in str(d))
        self.check("selecting Notes.pdf stored the intent in files/selection.json")
        file_count = int(os.environ["PEER_FILE_COUNT"])
        self.wait(20, "the phone's database is idle with every peer file and no local or needed bytes",
                  device.phone_holds, f"/rest/db/status?folder={FOLDER}",
                  lambda d: d["globalFiles"] == file_count and d["localBytes"] == d["needBytes"] == 0
                  and d["state"] == "idle")
        files = device.app_read("find", "files/folders", "-type", "f")
        if files is None or not re.fullmatch(rf"files/folders/{FOLDER}-[0-9a-f]{{12}}/\.stignore", files):
            raise Failure(f"unexpected app folder inventory: {files!r}")
        self.check(f"nothing downloaded: phone has {file_count} global files, no local bytes or needed items, only .stignore")

        def peer_sees_complete():
            completion = self.peer("GET", f"/rest/db/completion?folder={FOLDER}&device={self.phone_id}")
            if completion is not None:
                (self.out / "peer-completion.json").write_text(json.dumps(completion) + "\n")
            return evaluate(completion, lambda d: d["completion"] == 100 and d["needBytes"] == 0)

        self.wait(30, "the peer sees the phone at 100%", peer_sees_complete)
        self.check("peer sees the phone at 100% with nothing needed")

    def network_servers_off(self):
        ui = self.ui
        ui.tap("Discovery and relays")
        self.wait(20, "Discovery and relays screen", ui.has, "Public servers")
        ui.tap("Off")
        before = self.cursor()["engine"]
        self.pause_peer()
        ui.tap("Save")
        self.wait_probe(30, "saving Off stops and restarts the running session",
                        lambda d: d["engine"]["starts"] > before["starts"]
                        and d["engine"]["stops"] > before["stops"] and d["engine"]["running"])
        self.wait(30, "Syncthing applies the saved network options", self.device.phone_holds, "/rest/config/options",
                  lambda d: not d["globalAnnounceEnabled"] and not d["relaysEnabled"] and d["stunServers"] in ([], [""]))
        self.open_peer_gate()
        self.wait(60, "the static peer reconnects after saving Off", self.peer_connected)
        self.cursor()
        self.expect("saving Off causes exactly one restart", lambda d: d["engine"]["starts"] == before["starts"] + 1
                    and d["engine"]["stops"] == before["stops"] + 1)
        ui.key("BACK")
        self.wait(20, "Settings after saving Off", ui.has, "Offline mode")
        self.check("Discovery and relays Off restarts Syncthing once and reconnects the static peer")

    def verify_idle_sessions(self):
        ui, device = self.ui, self.device

        stops = self.cursor()["engine"]["stops"]
        when = self.device_millis()
        ui.go_home()
        self.wait_probe(20, "Syncthing stopped after Home", lambda d: d["engine"]["stops"] > stops)
        self.stop_within(when, "Home")
        self.wait(30, "REST closed in the background", device.phone_closed)
        self.wait(30, "peer sees the phone disconnected", negate(self.peer_connected))
        self.check("app in background: Syncthing stopped, REST API closed, peer sees the phone disconnected")
        starts = self.cursor()["engine"]["starts"]
        self.wait_disconnected()
        ui.open_app()
        self.wait_probe(30, "Syncthing started again", lambda d: d["engine"]["starts"] > starts and d["engine"]["running"])
        self.wait(60, "a new connection after the return", self.peer_connected)
        self.check("app visible again: Syncthing restarted and reconnected")

        self.wait(20, "Files screen", ui.has, "Settings")
        ui.tap("Settings")
        self.wait(20, "Settings screen", ui.has, "Offline mode")
        self.network_servers_off()
        self.wait(15, "the Offline mode switch", ui.query, lambda: ui.switch("Offline mode") is not None)
        switch = ui.switch("Offline mode")
        stops = self.cursor()["engine"]["stops"]
        when = self.device_millis()
        ui.tap_node(switch)
        self.wait_probe(20, "Syncthing stopped in offline mode", lambda d: d["engine"]["stops"] > stops)
        self.stop_within(when, "offline mode")
        self.wait(30, "REST closed in offline mode", device.phone_closed)
        self.wait(30, "peer sees the phone disconnected in offline mode", negate(self.peer_connected))
        ui.key("BACK")
        self.wait(20, "Files screen in offline mode", ui.has, OFFLINE_BANNER)
        self.check("offline mode: Syncthing stopped and stays stopped, Files says Offline mode")

        boot = self.cursor()["boot"]
        device.shell("am", "force-stop", PKG)
        # Until the closing transition ends no window has focus, and no screen can be checked.
        self.wait(15, "the launcher has focus after the force stop", negate(ui.avoska_on_top))
        ui.open_app()
        self.wait(20, "Files screen after a cold start", ui.has, OFFLINE_BANNER)
        self.wait_probe(20, "the new process evaluates visible and offline without starting Syncthing",
                        lambda d: d["boot"] != boot and d["session"]["visible"] and d["session"]["offline"]
                        and d["session"]["startDecisions"] == d["engine"]["starts"] == 0)
        self.check("offline mode survives a process restart: Syncthing stopped, Files says Offline mode")

        self.wait_disconnected()
        ui.tap("Settings")
        ui.tap_switch("Offline mode")
        self.wait(20, "the Offline mode switch is off", negate(ui.checked), "Offline mode")
        self.wait_probe(30, "the cold-start session starts Syncthing after Offline mode clears",
                        lambda d: d["session"]["visible"] and not d["session"]["offline"]
                        and d["engine"]["starts"] == 1 and d["engine"]["running"])
        self.wait(60, "the static peer reconnects after Offline mode clears", self.peer_connected)
        self.check("turning off Offline mode after a cold start reconnects the static peer")

    def run(self):
        device = self.device
        self.log(f"lane={self.lane} timeout_scale={self.waits.scale:g} delay_seed={self.delay_seed}")
        self.device_setup()
        self.log(f"device: {device.shell('getprop', 'ro.build.fingerprint').strip()}")
        abi = device.shell("getprop", "ro.product.cpu.abi").strip()
        page_size = device.shell("getconf", "PAGE_SIZE").strip()
        kernel = device.shell("uname", "-r").strip()
        self.log(f"device: ABI {abi}, PAGE_SIZE {page_size}, kernel {kernel}")
        device.adb("uninstall", PKG)
        device.require("install", "-t", os.environ["APK"], timeout=300)
        self.check("debug APK installed")
        device.shell("pm", "grant", PKG, "android.permission.POST_NOTIFICATIONS")
        demo = ("am", "broadcast", "-a", "com.android.systemui.demo", "-e", "command")
        device.shell(*demo, "enter")
        device.shell(*demo, "clock", "-e", "hhmm", "1200")
        device.shell(*demo, "notifications", "-e", "visible", "false")
        self.start_log_record()
        apk = os.environ.get("E2E_VLC_APK")
        self.pair(playback=bool(apk))
        if apk:
            from dev.e2e.vlc import Playback
            Playback(self).run(apk)
        else:
            self.verify_selective_sync()
            self.transfer_cases()
            self.deselect_cases()
            self.sizes_case()
            self.verify_idle_sessions()
        self.verify_direct_history()
        self.verify_crash_buffer()
        self.check("no crash in the crash buffer")
        device.shell(*demo, "exit")


def main():
    scenario = Scenario(Path(os.environ["OUT"]))
    success = False
    try:
        scenario.run()
        success = True
    except (Failure, waits.Timeout) as error:
        scenario.log(f"CHECK FAILED: {error}")
    finally:
        success = scenario.collect_diagnostics(success)
    if success:
        scenario.log("E2E PASSED")
    return 0 if success else 1


if __name__ == "__main__":
    raise SystemExit(main())
