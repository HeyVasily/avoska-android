"""Backups end to end: a reinstall with Google's backup, a backup file, the states without either, and a reset."""

from base64 import b64decode
from collections import Counter
import json
import os
from pathlib import Path
import re
import secrets

from dev.e2e.device import Failure, PKG, evaluate, negate
from dev.resilience.peer import Peer

LOCAL_TRANSPORT = "com.android.localtransport/.LocalTransport"
# Where that transport keeps the backup of the app; only root reads it.
STORED = f"/data/data/com.android.localtransport/files/1/_delta/{PKG}"
LIST_STORED = f"su 0 ls {STORED} 2>&1"
# Outside the app's data, which a reset clears first (AppReset).
RESET_FILES = f"/data/user_de/0/{PKG}/files"
FOLDER = "e2e-media"
DOWNLOADS = "/sdcard/Download"
PLAIN = "avoska-backup.json"
ENCRYPTED = "avoska-backup.avoska"
SECRET_FOLDER = "e2e-secret"
SECRET_LABEL = "Secret media"
SECRET_FILE = "Secret plan.txt"
UNTRUSTED = "Untrusted computer"


def key_lines(pem):
    """The lines of a PEM file's body, each long enough to be unique in a log."""
    return [line for line in pem.splitlines() if len(line) >= 16 and not line.startswith("-----")]


def leaked(text, private):
    """Whether any of the [private] texts is in [text]."""
    return any(value in text for value in private)


def record_says(raw, *, encrypted):
    """The app's record of its last backup run (backup-record.properties)."""
    values = dict(line.split("=", 1) for line in raw.splitlines() if "=" in line)
    if values.get("unencrypted") not in ("true", "false"):
        return None
    if encrypted:
        return values["unencrypted"] == "false" and "lastBackup" in values
    return values["unencrypted"] == "true"


def stored_keys(status, raw):
    """What the app has in Android's backup, from a listing of its files there, named by the Base64 of the key."""
    text = raw.decode("utf-8", "replace")
    if status != 0:
        return set() if "No such file or directory" in text else None
    try:
        return {b64decode(name, validate=True).decode() for name in text.split()}
    except ValueError:
        return None


def repeated_errors(stream):
    """The app's own warnings and errors that a device log holds more than twice, whatever their numbers.

    The frames of a stack trace, which start with a tab, are part of the error above them.
    """
    lines = re.findall(r"^ *[0-9.]+ +[0-9]+ +[0-9]+ (?:[WEF] Avoska\w* *: (?!\t).*|I AvoskaDiag *: Error during .*)$", stream, re.MULTILINE)
    counts = Counter(re.sub(r"[0-9]+", "#", line.split(maxsplit=3)[3].rstrip()) for line in lines)
    return [line for line, count in counts.items() if count > 2]


def no_library_files(listing):
    """Whether a listing of the app's files, None if unread, has no library file."""
    return None if listing is None else not any("/library/" in name for name in listing.splitlines())


def tree(root):
    """Every file under [root] with its bytes' identity: size and modification time."""
    files = (path for path in Path(root).rglob("*") if path.is_file() and ".stfolder" not in path.parts)
    return {str(path.relative_to(root)): (path.stat().st_size, path.stat().st_mtime_ns) for path in files}


class BackupCases:
    def __init__(self, scenario, pairing_file):
        self.s = scenario
        self.pairing_file = pairing_file
        self.ui = scenario.ui
        self.device = scenario.device
        self.password = f"backup-{secrets.token_hex(6)}"
        self.folder_password = f"folder-{secrets.token_hex(6)}"

    def cases(self):
        return (
            ("a reinstall with Google's encrypted backup keeps the ID", self.google_backup),
            ("Reset Avoska, also interrupted", self.reset_avoska),
            ("Back up to Google off", self.switch_off),
            ("a transport without encryption", self.unencrypted_transport),
            ("a backup file with the ID and a folder password, Android's backup off", self.file_with_the_id),
        )

    # Android's backup.

    def android_backup(self, *, encrypted):
        self.s.switch_android_backup(True)
        self.device.shell("bmgr", "transport", LOCAL_TRANSPORT)
        self.device.shell("bmgr", "wipe", LOCAL_TRANSPORT, PKG)
        self.device.shell("settings", "put", "secure", "backup_auto_restore", "1")
        self.device.shell("settings", "put", "secure", "backup_local_transport_parameters",
                          f"fake_encryption_flag={str(encrypted).lower()}")

    def reset(self):
        """Leaves Android as the other scenarios expect it: no backup and no stored copy."""
        self.device.adb("shell", f"bmgr wipe {LOCAL_TRANSPORT} {PKG}")
        self.device.adb("shell", "settings delete secure backup_local_transport_parameters")
        self.device.adb("shell", "bmgr enable false")

    def back_up(self, message, predicate):
        """Runs backups until the app's record says so: the transport reads its settings a moment late."""
        def ran():
            out = self.device.read(f"bmgr backupnow {PKG}")
            if out is None or "Success" not in out:
                return None
            raw = self.device.app_read("cat", "files/backup-record.properties")
            return None if raw is None else predicate(raw)

        self.s.wait(60, message, ran)

    def stores(self, *keys):
        """Android's backup holds exactly [keys] of the app."""
        what = " and ".join(f"the {key}" for key in keys) or "nothing"

        def listed():
            answer = self.device.completed(LIST_STORED)
            keys_now = None if answer is None else stored_keys(*answer)
            return None if keys_now is None else keys_now == set(keys)

        self.s.wait(30, f"Android's backup holds {what} of the app", listed)
        self.s.check(f"Android's backup holds {what} of the app")

    def reinstall(self):
        """Removes the app with its data and installs it again. Returns the device ID it had before."""
        previous = self.s.phone_id
        self.s.wait(20, "the folders and the selection before the reinstall", self.remember)
        self.ui.go_home()
        self.install_again()
        self.s.start_pairing()
        return previous

    def install_again(self):
        if self.device.require("uninstall", PKG).strip() != "Success":
            raise Failure("could not uninstall the app")
        self.device.require("install", "-t", os.environ["APK"], timeout=300)
        self.device.shell("pm", "grant", PKG, "android.permission.POST_NOTIFICATIONS")

    def selection(self):
        """What the phone keeps, by folder and path."""
        raw = self.device.app_read("cat", "files/selection.json")
        try:
            return None if raw is None else json.loads(raw)["folders"]
        except (ValueError, KeyError):
            return None

    def shares(self, folders):
        """The computers of each folder in the phone's config."""
        return {folder["id"]: {device["deviceID"] for device in folder["devices"]} - {self.s.phone_id} for folder in folders}

    def remember(self):
        def take(folders):
            self.kept_shares = self.shares(folders)
            return True
        self.kept_selection = self.selection()
        # The case selected a file before.
        return None if not self.kept_selection else self.device.phone_holds("/rest/config/folders", take)

    def folders_are_back(self):
        self.s.wait(60, "the folders are back with their computers", self.device.phone_holds, "/rest/config/folders",
                    lambda folders: self.shares(folders) == self.kept_shares)
        self.s.wait(20, "the selection is back", lambda: None if (now := self.selection()) is None else now == self.kept_selection)
        self.s.check(f"the restore brought back {len(self.kept_shares)} folder with its computers and the selection")

    # Backup files, through Android's file picker.

    def settings(self, row):
        # The header with the Settings button leaves the screen when the file list scrolls.
        self.ui.scroll("up", "Settings")
        self.ui.tap("Settings")
        self.s.wait(20, "Settings screen", self.ui.has, "Offline mode")
        self.ui.scroll("down", "About and licences")
        self.s.wait(15, f"{row} in Settings", self.ui.has, row)

    def close_settings(self):
        self.ui.key("BACK")
        self.s.wait(20, "Settings closes", negate(self.ui.has), "Back up to Google")

    def downloads(self):
        """Opens Downloads in the file picker, whatever place it starts at."""
        self.ui.tap("Show roots")
        entry = lambda: next((node for node in self.ui.nodes if node.get("text") == "Downloads"
                              and node.get("resource-id") == "android:id/title"), None)
        self.s.wait(20, "the file picker lists Downloads", self.ui.query, lambda: entry() is not None)
        self.ui.tap_node(entry())

    def file_size(self, name):
        answer = self.device.completed(f"stat -c %s {DOWNLOADS}/{name}")
        if answer is None:
            return None
        status, raw = answer
        return int(raw) if status == 0 else 0

    def type_password(self, password, action):
        """Types into the only field of the dialog, reads it back and presses [action]."""
        self.s.wait(20, "a password field", self.ui.query, lambda: self.ui.field() is not None)
        self.ui.tap("Show")
        self.ui.tap_node(self.ui.field())
        self.s.wait(20, "the password field has focus", self.ui.query,
                    lambda: (field := self.ui.field()) is not None and field.get("focused") == "true")
        # Under load `input text` drops characters of a long text.
        for end in range(6, len(password) + 6, 6):
            self.ui.act("input", "text", password[end - 6:end])
            self.s.wait(20, "the field shows what was typed", self.ui.query,
                        lambda: (field := self.ui.field()) is not None and field.get("text") == password[:end])
        self.hide_keyboard()
        self.ui.tap(action)

    def keyboard_shown(self):
        """Whether the on-screen keyboard shows, which can cover the button below a field."""
        return self.s.observe_text("dumpsys input_method", lambda out: "mInputShown=true" in out)

    def hide_keyboard(self):
        # A look that fails, as when ADB reconnects, says nothing about the keyboard: look again.
        seen = []

        def answered():
            seen[:] = [self.keyboard_shown()]
            return None if seen[0] is None else True

        self.s.wait(15, "the phone says whether the keyboard shows", answered)
        if seen == [True]:
            self.ui.key("BACK")
        self.s.wait(15, "the keyboard is closed", negate(self.keyboard_shown))

    def save_file(self, *, with_id):
        name = ENCRYPTED if with_id else PLAIN
        self.device.shell("rm", "-f", f"{DOWNLOADS}/{PLAIN}", f"{DOWNLOADS}/{ENCRYPTED}")
        self.settings("Save backup…")
        self.ui.tap("Save backup…")
        if with_id:
            self.ui.tap("Include this phone's ID and folder passwords")
            self.type_password(self.password, "Save")
        else:
            self.ui.tap("Save")
        self.downloads()
        button = lambda: next((node for node in self.ui.nodes if node.get("resource-id") == "android:id/button1"
                               and node.get("enabled") == "true"), None)
        self.s.wait(30, "the file picker can save", self.ui.query, lambda: button() is not None)
        self.ui.tap_node(button())
        self.s.wait(30, f"{name} is written", lambda: (lambda size: None if size is None else size > 0)(self.file_size(name)))
        self.s.wait(20, "Settings after saving", self.ui.has, "Save backup…")
        self.close_settings()
        self.s.check(f"Save backup… wrote {name}")

    def restore_file(self, *, keep_id=None):
        """Restores the saved file on the first screen; [keep_id] answers the question of a file with an ID."""
        name = PLAIN if keep_id is None else ENCRYPTED
        self.ui.tap("Restore from backup…")
        self.downloads()
        self.ui.tap(name)
        if keep_id is not None:
            self.type_password(self.password, "Open")
        self.s.wait(60, "the restore asks for confirmation", self.ui.has, "Restore from backup?")
        if keep_id is not None:
            self.ui.tap("Keep the previous ID" if keep_id else "Create a new ID")
        self.ui.tap("Restore")

    # What follows a reinstall.

    def new_id(self, previous):
        if self.s.phone_id == previous:
            raise Failure("the phone kept its ID without a backup of it")
        self.s.wait(30, "the first screen after a reinstall without a backup", self.ui.has, "Restore from backup…")
        self.s.check("without the ID in a backup the reinstalled app starts with a new ID")

    def same_id(self, previous):
        self.s.wait_probe(60, "Syncthing runs with the previous device ID",
                          lambda d: d["engine"]["running"] and d["engine"]["deviceId"] == previous)
        self.s.phone_id = previous
        self.folders_are_back()

    def syncs_again(self, name, source, before, backend=None):
        """The computer takes the phone back without a question and its files stay as they were."""
        self.s.peer_address_local()
        self.s.set_static_peer_address(backend)
        self.s.wait(90, "the phone reconnects under its previous ID", self.s.peer_connected, backend)
        self.s.wait(120, f"{name}, selected before the reinstall, downloads again", self.device.matches_peer_file, source, name)
        self.s.wait(15, "the computer has no new device to accept", negate(self.s.peer_sees_pending_phone), backend)
        if tree(source) != before:
            raise Failure("the computer's files changed after the phone came back")
        self.s.check("the computer accepted the phone without a question, and its files are unchanged")

    def asks_again(self, previous):
        """With another ID the computers and folders are back, and sync goes on once the computer accepts the phone."""
        self.folders_are_back()
        self.s.peer_command("DELETE", f"/rest/config/devices/{previous}")
        self.s.peer_address_local()
        self.s.set_static_peer_address()
        self.s.wait(60, "the computer sees the phone as a new device", self.s.peer_sees_pending_phone)
        self.s.wait(60, "Your computers says the restored computer has to accept the phone", self.ui.has, "Found. Waiting for approval")
        self.s.cursor()
        self.s.expect("the phone keeps its new ID", lambda d: d["engine"]["deviceId"] == self.s.phone_id)
        self.s.check("the restored phone has a new ID, which the computer has to accept")
        self.s.accept_phone()
        self.s.share_with_phone()
        self.s.wait(120, f"{self.pairing_file}, selected before the reinstall, downloads again",
                    self.device.matches_peer_file, self.s.peer_dir, self.pairing_file)
        self.s.wait(30, "Files opens once the restored computer is ready", self.ui.has, "Keep on device")
        self.s.check("once accepted, the phone downloads what was selected before the reinstall")

    # The cases.

    def paired(self):
        self.s.prepare_interrupted_pairing()
        self.s.accept_phone()
        self.s.share_with_phone()
        self.s.paired_files()

    def google_backup(self):
        try:
            self.android_backup(encrypted=True)
            self.paired()
            before = tree(self.s.peer_dir)
            self.back_up("Android stored an encrypted backup", lambda raw: record_says(raw, encrypted=True))
            self.stores("settings", "identity")
            previous = self.reinstall()
            self.same_id(previous)
            self.syncs_again(self.pairing_file, self.s.peer_dir, before)
        finally:
            self.reset()

    # Reset Avoska.

    def rename_unsent(self):
        """A change the computer does not get: it is away."""
        self.s.pause_peer()
        self.s.wait(30, "the phone queues a rename", lambda: self.device.command(
            "renameFile", folder=FOLDER, path=self.pairing_file, to="Renamed before the reset.txt"))

    def reset_in_settings(self):
        ui = self.ui
        ui.scroll("up", "Settings")
        ui.tap("Settings")
        self.s.wait(20, "Settings screen", ui.has, "Offline mode")
        ui.scroll("down", "Reset Avoska…")
        ui.tap("Reset Avoska…")
        self.s.wait(20, "the reset warns about the change not sent", ui.has, "1 change not sent to a computer yet will be lost.")
        ui.tap("Continue")
        self.s.wait(20, "the reset asks once more", ui.has, "Reset now?")
        ui.tap("Reset")
        self.s.wait(30, "Avoska closes", negate(ui.avoska_on_top))
        self.s.wait(30, "the app process is gone", self.s.process_stopped)

    def first_start(self, *previous):
        """The app starts as after a first install, under an ID that is none of [previous]."""
        self.s.start_pairing()
        if self.s.phone_id in previous:
            raise Failure("the phone kept or got back an ID from before the reset")
        self.s.wait(30, "the first screen", self.ui.has, "Restore from backup…")
        self.s.wait(20, "the phone has no computer", self.device.phone_holds, "/rest/config/devices",
                    lambda devices: {device["deviceID"] for device in devices} == {self.s.phone_id})
        self.s.wait(20, "the phone has no folder", self.device.phone_holds, "/rest/config/folders", lambda folders: folders == [])
        self.s.wait(20, "the phone has no downloaded file", lambda: no_library_files(self.device.read(f"run-as {PKG} find files -type f")))
        self.s.check("the app starts as after a first install, under a new ID")

    def interrupt_reset(self, tries):
        """
        The state of a clear that was cut short after [tries] tries: the marker, and part of the data gone.
        The app process has to be gone.
        """
        script = (f"mkdir -p {RESET_FILES} && printf {tries} > {RESET_FILES}/reset && rm -f /data/data/app.avoska/files/status.json"
                  " /data/data/app.avoska/files/settings.properties /data/data/app.avoska/files/backup-record.properties"
                  " && test -s files/syncthing/key.pem")
        self.ui.go_home()
        self.s.wait(20, "the app process is gone before the interrupted reset", self.stop_process)
        self.device.shell("run-as", PKG, "sh", "-c", script)

    def stop_process(self):
        stopped = self.s.process_stopped()
        if stopped is False:
            self.s.kill_app_process()
        return stopped

    def reset_avoska(self):
        try:
            self.android_backup(encrypted=True)
            self.paired()
            before = tree(self.s.peer_dir)
            self.back_up("Android stored an encrypted backup", lambda raw: record_says(raw, encrypted=True))
            self.stores("settings", "identity")
            self.rename_unsent()
            old = self.s.phone_id
            self.reset_in_settings()
            self.s.open_peer_gate()
            self.first_start(old)
            new = self.s.phone_id

            # The old ID is still in the backup. The next run starts the app's process, which finishes the clear.
            self.interrupt_reset(1)
            self.back_up("Android stored a backup of the cleared app", lambda raw: record_says(raw, encrypted=True))
            self.stores("settings")
            self.install_again()
            self.first_start(old, new)
            self.s.check("a reinstall after a backup run brings back neither the old ID nor the computers")

            # The limit: the app deletes its data itself and stays open.
            last = self.s.phone_id
            self.interrupt_reset(2)
            self.first_start(old, new, last)
            if tree(self.s.peer_dir) != before:
                raise Failure("a reset changed the computer's files")
            self.s.check("the resets left the computer's files as they were")
            self.s.peer_command("DELETE", f"/rest/config/devices/{old}")
        finally:
            self.reset()

    def switch_off(self):
        try:
            self.android_backup(encrypted=True)
            self.paired()
            self.back_up("Android stored an encrypted backup", lambda raw: record_says(raw, encrypted=True))
            self.stores("settings", "identity")
            self.settings("Back up to Google")
            self.ui.tap_switch("Back up to Google")
            self.s.wait(20, "Back up to Google is off", negate(self.ui.checked), "Back up to Google")
            self.close_settings()
            self.back_up("the backup is gone after a run with the switch off", lambda raw: "lastBackup" not in raw)
            self.stores()
            self.save_file(with_id=False)
            previous = self.reinstall()
            self.new_id(previous)
            self.restore_file()
            self.asks_again(previous)
        finally:
            self.reset()

    def unencrypted_transport(self):
        try:
            self.android_backup(encrypted=False)
            self.paired()
            self.back_up("the app saw no encryption", lambda raw: record_says(raw, encrypted=False))
            self.stores()
            self.save_file(with_id=True)
            previous = self.reinstall()
            self.new_id(previous)
            self.restore_file(keep_id=False)
            self.asks_again(previous)
        finally:
            self.reset()

    def file_with_the_id(self):
        self.s.switch_android_backup(False)
        peer = Peer(self.s.out / "peer.test", Path(os.environ["PEER_RUN"]) / "backup-untrusted",
                    os.environ["BIND_IP"], os.environ["HOST_IP"], self.s.out / "backup-peer.log")
        source = Path(os.environ["PEER_RUN"]) / "backup-source"
        try:
            self.share_encrypted(peer, source)
            self.pair_with_password(peer, source)
            before = tree(source)
            private = [self.password, self.folder_password, *self.private_key()]
            self.save_file(with_id=True)
            previous = self.reinstall()
            self.new_id(previous)
            private += self.private_key()
            self.restore_file(keep_id=True)
            self.same_id(previous)
            self.s.wait(15, "the untrusted computer is still untrusted", self.device.phone_holds,
                        f"/rest/config/devices/{peer.device_id}", lambda d: d["untrusted"] is True)
            self.syncs_again(SECRET_FILE, source, before, peer)
            self.s.wait(15, "no folder asks for its password", negate(self.ui.has), "Folder password")
            self.s.check("the folder with a password syncs after the restore without a question")
            self.no_secret_in_logs(private)
        finally:
            self.s.peer("DELETE", f"/rest/config/folders/{SECRET_FOLDER}")
            if peer.device_id:
                self.s.peer("DELETE", f"/rest/config/devices/{peer.device_id}")
            peer.stop()

    def share_encrypted(self, peer, source):
        """The test computer shares a folder with an untrusted one, which holds it encrypted."""
        s = self.s
        peer.launch()
        s.wait(30, f"{UNTRUSTED} starts Syncthing", peer.listeners_ready)
        status = peer.rest("GET", "/rest/system/status", expected=dict)
        if not status or not status.get("myID"):
            raise Failure(f"could not read the device ID of {UNTRUSTED}")
        peer.device_id = status["myID"]
        s.peer_command("PATCH", f"/rest/config/devices/{peer.device_id}", {"name": UNTRUSTED}, backend=peer)
        s.peer_command("PUT", f"/rest/config/devices/{s.peer_id}", {"deviceID": s.peer_id, "addresses": ["dynamic"]}, backend=peer)
        encrypted = {"id": SECRET_FOLDER, "label": SECRET_LABEL, "path": str(peer.folder), "type": "receiveencrypted",
                     "fsWatcherEnabled": False, "devices": [{"deviceID": peer.device_id}, {"deviceID": s.peer_id}]}
        s.peer_command("PUT", f"/rest/config/folders/{SECRET_FOLDER}", encrypted, backend=peer)
        (source / ".stfolder").mkdir(parents=True)
        (source / SECRET_FILE).write_bytes(os.urandom(100_000))
        port = peer.address.rsplit(":", 1)[1]
        s.peer_command("PUT", f"/rest/config/devices/{peer.device_id}", {
            "deviceID": peer.device_id, "name": UNTRUSTED, "addresses": [f"tcp://{os.environ['BIND_IP']}:{port}"]})
        s.peer_command("PUT", f"/rest/config/folders/{SECRET_FOLDER}", {
            "id": SECRET_FOLDER, "label": SECRET_LABEL, "path": str(source), "type": "sendreceive", "fsWatcherEnabled": False,
            "devices": [{"deviceID": s.peer_id}, {"deviceID": peer.device_id, "encryptionPassword": self.folder_password}]})
        s.wait(90, f"{UNTRUSTED} holds the encrypted file", lambda: evaluate(
            s.peer("GET", f"/rest/db/status?folder={SECRET_FOLDER}", backend=peer),
            lambda d: d["globalFiles"] == 1 and d["needFiles"] == 0))

    def pair_with_password(self, peer, source):
        s, ui = self.s, self.ui
        s.reset_phone()
        s.add_peer_in_ui(peer.device_id, untrusted=True)
        s.peer_address_local()
        s.set_static_peer_address(peer)
        s.wait(60, f"{UNTRUSTED} sees the phone as a pending device", s.peer_sees_pending_phone, peer)
        s.accept_phone(peer)
        devices = [{"deviceID": device_id} for device_id in (peer.device_id, s.peer_id, s.phone_id)]
        s.peer_command("PATCH", f"/rest/config/folders/{SECRET_FOLDER}", {"devices": devices}, backend=peer)
        s.wait(60, "the untrusted computer's offer", ui.enabled, "Accept")
        ui.tap("Accept")
        s.wait(20, "the offer opens Folder password", ui.has, "Folder password")
        self.type_password(self.folder_password, "Accept")
        s.wait(90, f"Files lists {SECRET_FILE}", ui.has, SECRET_FILE)
        ui.tap_switch(SECRET_FILE)
        s.wait(90, f"{SECRET_FILE} downloads decrypted", self.device.matches_peer_file, source, SECRET_FILE)
        s.check("the phone reads the encrypted folder of an untrusted computer with its password")

    def private_key(self):
        pem = self.device.read(f"run-as {PKG} cat files/syncthing/key.pem", sensitive=True)
        lines = key_lines(pem or "")
        if not lines:
            raise Failure("could not read the phone's key to look for it in the logs")
        return lines

    def no_secret_in_logs(self, private):
        texts = self.s.log_texts()
        if any(leaked(text, private) for text in texts):
            raise Failure("a password or the private key is in a log")
        self.s.check(f"no password and no private key in the device log and {len(texts) - 1} log files of the app")
