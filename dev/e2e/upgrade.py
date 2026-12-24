"""An update of the app over the last release, with a state worth losing."""

import hashlib
import json
import os
from pathlib import Path

from dev.e2e.backup import FOLDER, BackupCases, tree
from dev.e2e.device import Failure, PKG, negate

PARTIAL = "Big video.mkv"
RENAMED = "Renamed before the update.txt"
ADDED = "Added before the update.bin"
ADDED_BYTES = 300_000
SETTINGS = "files/settings.properties"
LEVELS = ("changesNetwork=", "largeNetwork=")
WIFI_LEVELS = {name + "WIFI" for name in LEVELS}


def lines(raw):
    """The entries of the settings file but the data used, which a download changes."""
    return None if raw is None else {line for line in raw.splitlines() if line and not line.startswith(("#", "dataUsed="))}


class Upgrade:
    """
    The release before this commit pairs, downloads a file, gets part of another and queues changes
    while the computer is away. This build is then installed over it and has to go on from there.
    APK and GOJNI_RANGE name the build in place; NEW_APK and NEW_GOJNI_RANGE the update.
    """

    def __init__(self, scenario, kept_file):
        self.s = scenario
        self.device = scenario.device
        self.kept_file = kept_file
        self.backup = BackupCases(scenario, kept_file)

    def run(self):
        state = self.use_the_release()
        self.update()
        self.nothing_is_lost(state)
        self.sync_goes_on()

    def use_the_release(self):
        s = self.s
        s.log(f"upgrade from {os.environ['OLD_VERSION']}")
        self.backup.paired()
        # Not the defaults, which a lost setting falls back to.
        s.set_levels("EVERYWHERE", "WIFI_MOBILE")
        s.automatic_sync(False)
        s.wait_probe(25, "the first download has ended", lambda d: d["transfer"]["phase"] == "IDLE")
        s.hold_transfer()
        s.wait(20, f"{PARTIAL} is selected", lambda: self.device.command("select", folder=FOLDER, path=PARTIAL))
        s.wait(30, "Sync starts", lambda: self.device.command("sync"))
        s.wait(60, f"a part of {PARTIAL} is on the phone", self.device.has_part, (FOLDER, PARTIAL))
        s.pause_peer()
        s.wait(30, "the phone queues a rename", lambda: self.device.command(
            "renameFile", folder=FOLDER, path=self.kept_file, to=RENAMED))
        s.wait(30, "the phone queues a new file", lambda: self.device.command(
            "addFile", folder=FOLDER, path=ADDED, size=ADDED_BYTES, seed=7))
        s.wait(30, "both changes wait for a computer", self.changes_wait)
        s.wait(20, "the folders and the selection before the update", self.backup.remember)
        state = {"id": s.phone_id, "library": self.library(), "settings": lines(self.device.app_read("cat", SETTINGS)),
                 "computer": tree(s.peer_dir)}
        if not state["library"] or not state["settings"]:
            raise Failure("could not read the state before the update")
        s.check(f"before the update: {len(state['library'])} files, {len(state['settings'])} settings, two changes that wait")
        return state

    def changes_wait(self):
        try:
            changes = json.loads(self.device.app_read("cat", "files/changes.json"))["changes"]
            return [(c["kind"], c["to"], c["state"]) for c in changes] == [("rename", RENAMED, "queued"), ("new", ADDED, "queued")]
        except (TypeError, ValueError, KeyError):
            return None

    def library(self):
        """Every file the app holds, with its digest; the part of a download can still grow."""
        out = self.device.read(f"run-as {PKG} find files/library files/outbox -type f ! -name '*.part' ! -name '*.bitmap' -exec sha256sum {{}} +")
        return None if out is None else set(out.splitlines())

    def update(self):
        apk = os.environ["NEW_APK"]
        self.device.require("install", "-r", "-t", apk, timeout=300)
        path = self.device.shell("pm", "path", PKG).strip().removeprefix("package:")
        installed = self.device.shell("sha256sum", path)[:64]
        if installed != hashlib.sha256(Path(apk).read_bytes()).hexdigest():
            raise Failure("the phone does not have this build after the update")
        os.environ["GOJNI_RANGE"] = os.environ["NEW_GOJNI_RANGE"]
        self.s.check("this build is installed over the release")

    def nothing_is_lost(self, before):
        s = self.s
        s.start_pairing()
        if s.phone_id != before["id"]:
            raise Failure("the phone has another device ID after the update")
        self.backup.folders_are_back()
        files = self.library()
        if files is None or not before["library"] <= files:
            raise Failure(f"files changed in the update: {sorted(before['library'] - (files or set()))}")
        s.wait(20, "both changes still wait", self.changes_wait)
        s.wait(20, "Files shows the folder", s.ui.has, "Keep on device")
        if tree(s.peer_dir) != before["computer"]:
            raise Failure("the update changed the computer's files")
        self.settings_stay(before["settings"])
        s.check("the ID, folders, selection, settings, files and waiting changes are as before the update")

    def settings_stay(self, before):
        """The app shows the levels, and keeps every other setting when it next writes them all."""
        s = self.s
        s.ui.tap("Settings")
        s.wait(20, "Settings shows the levels from before the update", s.ui.query,
               lambda: {"Everywhere", "Wi-Fi + mobile"} <= set(s.ui.texts))
        s.ui.key("BACK")
        s.wait(20, "Files after Settings", s.ui.has, "Keep on device")
        s.set_levels("WIFI", "WIFI")
        saved = set()

        def levels_saved():
            saved.clear()
            saved.update(lines(self.device.app_read("cat", SETTINGS)) or ())
            return WIFI_LEVELS <= saved if saved else None

        s.wait(20, "the new levels are saved", levels_saved)
        lost = {line for line in before - saved if not line.startswith(LEVELS)}
        if lost:
            raise Failure(f"settings changed in the update: {sorted(lost)}")

    def sync_goes_on(self):
        s = self.s
        before = s.cursor()
        kept = (s.peer_dir / self.kept_file).read_bytes()
        s.open_peer_gate()
        s.wait(120, "the computer has the phone back", s.peer_connected)
        s.wait(15, "the computer has no new device to accept", negate(s.peer_sees_pending_phone))
        s.wait(180, f"{PARTIAL} downloads to the end", s.matches_peer_file, PARTIAL)
        s.wait_probe(30, "the download went on from its part", lambda d: d["boot"] == before["boot"]
                     and d["downloads"]["last"] == PARTIAL and d["downloads"]["reused"] > 0)
        s.wait(120, "the computer has both changes", lambda: self.computer_has(kept))
        s.check("after the update the part goes on, and the computer gets the rename and the new file")

    def computer_has(self, kept):
        renamed, added = (self.s.peer_dir / name for name in (RENAMED, ADDED))
        return (renamed.is_file() and added.is_file() and not (self.s.peer_dir / self.kept_file).exists()
                and renamed.read_bytes() == kept and added.stat().st_size == ADDED_BYTES)
