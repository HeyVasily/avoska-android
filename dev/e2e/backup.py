"""Backups end to end: a reinstall with Google's backup, a backup file, and the states without either."""

import os
from pathlib import Path
import secrets

from dev.e2e.device import Failure, PKG, evaluate, negate
from dev.resilience.peer import Peer

LOCAL_TRANSPORT = "com.android.localtransport/.LocalTransport"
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
            ("Back up to Google off", self.switch_off),
            ("a transport without encryption", self.unencrypted_transport),
            ("a backup file with the ID and a folder password, Android's backup off", self.file_with_the_id),
        )

    # Android's backup.

    def android_backup(self, enabled, *, encrypted=False):
        self.device.shell("bmgr", "enable", str(enabled).lower())
        state = "enabled" if enabled else "disabled"
        self.s.wait(20, f"Android's backup is {state}", self.s.observe_text, "bmgr enabled", lambda out: state in out)
        if not enabled:
            return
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

    def reinstall(self):
        """Removes the app with its data and installs it again. Returns the device ID it had before."""
        previous = self.s.phone_id
        self.ui.go_home()
        if self.device.require("uninstall", PKG).strip() != "Success":
            raise Failure("could not uninstall the app")
        self.device.require("install", "-t", os.environ["APK"], timeout=300)
        self.device.shell("pm", "grant", PKG, "android.permission.POST_NOTIFICATIONS")
        self.s.start_pairing()
        return previous

    # Backup files, through Android's file picker.

    def settings(self, row):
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
        if self.keyboard_shown() is True:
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
        """With another ID the computers and folders are back, and the computer has to accept the phone."""
        self.s.peer_command("DELETE", f"/rest/config/devices/{previous}")
        self.s.peer_address_local()
        self.s.set_static_peer_address()
        self.s.wait(60, "the computer sees the phone as a new device", self.s.peer_sees_pending_phone)
        self.s.cursor()
        self.s.expect("the phone keeps its new ID", lambda d: d["engine"]["deviceId"] == self.s.phone_id)
        self.s.check("the restored phone has a new ID, which the computer has to accept")

    # The cases.

    def paired(self):
        self.s.prepare_interrupted_pairing()
        self.s.accept_phone()
        self.s.share_with_phone()
        self.s.paired_files()

    def google_backup(self):
        try:
            self.android_backup(True, encrypted=True)
            self.paired()
            before = tree(self.s.peer_dir)
            self.back_up("Android stored an encrypted backup", lambda raw: record_says(raw, encrypted=True))
            previous = self.reinstall()
            self.same_id(previous)
            self.syncs_again(self.pairing_file, self.s.peer_dir, before)
        finally:
            self.reset()

    def switch_off(self):
        try:
            self.android_backup(True, encrypted=True)
            self.paired()
            self.back_up("Android stored an encrypted backup", lambda raw: record_says(raw, encrypted=True))
            self.settings("Back up to Google")
            self.ui.tap_switch("Back up to Google")
            self.s.wait(20, "Back up to Google is off", negate(self.ui.checked), "Back up to Google")
            self.close_settings()
            self.back_up("the backup is gone after a run with the switch off", lambda raw: "lastBackup" not in raw)
            self.save_file(with_id=False)
            previous = self.reinstall()
            self.new_id(previous)
            self.restore_file()
            self.asks_again(previous)
        finally:
            self.reset()

    def unencrypted_transport(self):
        try:
            self.android_backup(True, encrypted=False)
            self.paired()
            self.back_up("the app saw no encryption", lambda raw: record_says(raw, encrypted=False))
            self.save_file(with_id=True)
            previous = self.reinstall()
            self.new_id(previous)
            self.restore_file(keep_id=False)
            self.asks_again(previous)
        finally:
            self.reset()

    def file_with_the_id(self):
        self.android_backup(False)
        packages = self.device.read("pm list packages")
        if packages is None:
            raise Failure("could not list the installed packages")
        google = "package:com.google.android.gms" in packages.splitlines()
        self.s.log(f"Google services on this image: {'yes' if google else 'no'}")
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
        peer.start(s.waits.wait)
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
