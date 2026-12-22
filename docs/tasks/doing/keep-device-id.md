---
title: Keep the phone's device ID in backups
priority: P2
assignee: agent
depends_on: []
touches: [engine, app/src/main/java/app/avoska/backup, app/src/main/java/app/avoska/engine, app/src/main/java/app/avoska/AppContainer.kt, app/src/main/java/app/avoska/ui/settings, app/src/main/java/app/avoska/ui/pairing, app/src/main/res/xml, app/src/main/res/values/strings.xml, dev/e2e, dev/screenshots.sh, docs/ci.md, docs/decisions.md, docs/design, docs/privacy.md, docs/verification.md]
---

## Goal
A user who reinstalls Avoska or moves to another phone can keep the device ID, so no computer has to accept the phone again.

- **Google's backup** returns the identity by itself after a reinstall on the same phone.
- **A backup file** returns it on any phone. Export and Import settings become Save backup… and Restore from backup….

Without Google services or without a backup the app works in full: it creates a new identity and only the automatic restore is missing.

## Backup file
One switch, off by default: Include this phone's ID and folder passwords.

| | Off | On |
| --- | --- | --- |
| Holds | settings, computers, folders and their selection | the same, the identity and the folder passwords |
| Password | optional; empty writes a plain file, as today | required |
| After a restore | new ID, each computer accepts the phone once, folders with a password are connected again | the same ID, nothing to connect again |

- A file with a password is encrypted. The app says that a forgotten password cannot be recovered.
- Restore is offered in Settings and on the first screen. It asks for a password only for an encrypted file. A wrong password or a damaged file changes nothing.
- When the file holds an identity, the user chooses Keep the previous ID or Create a new ID. The first warns: only if Avoska on the old phone is no longer used.
- Saving warns about changes not sent yet: the backup does not hold them.
- Files exported by earlier versions still restore.
- Video positions, the log and the synced files stay out.

## Design
- **File:** a plain file is today's JSON, unchanged. An encrypted one has a magic, a header with version, key derivation, iterations, salt and nonce, and AES-256-GCM over the payload, with the header authenticated. The key comes from PBKDF2-HMAC-SHA256 at 600,000 iterations; other counts are accepted only up to 2,400,000. A password for a file with the ID has at least 8 characters.
- **One restore record:** Google's restore, the first screen and Settings only write `PendingRestore`, which can also carry the identity and the folder passwords. Nothing changes before the whole file is checked in memory; after the record is written the restore completes, also after a kill.
- **Install:** the engine installs a pending identity between Syncthing sessions, before the only place that starts Syncthing. The bridge checks the pair with the loader Syncthing uses and refuses while Syncthing runs. Only `cert.pem`, `key.pem` and the phone's own entry in the config change; the database, folders, library, selection and queued changes stay.
- **Folder passwords** come back through the functions that accept a folder with a password. Google's backup does not hold them, so a folder with a password asks for it once after a reinstall.
- **Secrets** have no field in `BackupDocument`. They never reach a log, the report, saved UI state or a plaintext temporary file.
- **In Settings** the second choice reads Keep this phone's ID, since the phone already has one. Create a new ID stays on the first screen.
- **Restore flow:** one composable with its own ViewModel behind one button, so setup-several-computers can move it.

## Steps
- [ ] Google's backup writes the identity (`cert.pem`, `key.pem`) as its own entity, only while Android encrypts the backup on the device. It never goes to a device-to-device transfer, the log or the diagnostics report. Back up to Google off deletes it with the settings.
- [ ] That entity carries a hash of `Settings.Secure.ANDROID_ID`, which survives a reinstall with the same signing key and changes after a factory reset. A different or missing value drops the identity, so an automatic restore never gives two phones one ID.
- [ ] A restored identity is installed while the engine is stopped, both files or neither. A damaged or mismatched pair is dropped, and the phone keeps or creates its own.
- [ ] The backup file and its screens as above, with light and dark screenshots.
- [ ] Test that sync resumes under the kept ID with an empty Syncthing database: nothing is deleted or reverted on the computer, and the computer asks for no new approval.
- [ ] Test on an image without Google services, with Android's backup off, with Back up to Google off and with an unencrypted transport. The full journey (install, first start, pairing, sync, Settings, saving and restoring a file, a reinstall that starts with a new ID) runs without Google services and with Android's backup off; the other states run the first start, Settings, save, restore and reinstall. No crash, hang or repeated error.
- [ ] Update decisions.md (Settings backup), flows.md, ui.md, the privacy policy, the comment in the data extraction rules, and check the Play data safety answers.
- [ ] Unit tests, `bash dev/check.sh` and the Emulator workflow green; independent review.

## Done

## Next
Implementation.
