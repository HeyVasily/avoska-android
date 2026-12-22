---
title: Keep the phone's device ID in backups
priority: P2
assignee: agent
depends_on: [scanner-camera-compose]
touches: [app/src/main/java/app/avoska/backup, app/src/main/java/app/avoska/AppContainer.kt, app/src/main/java/app/avoska/ui/settings, app/src/main/java/app/avoska/ui/pairing, app/src/main/res/xml, docs/decisions.md, docs/design, docs/privacy.md, docs/verification.md]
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

## Steps
- [ ] Design pass: file encryption with a standard password-based scheme from the platform, replacing an identity already in use from Settings, and folder passwords on restore.
- [ ] Google's backup writes the identity (`cert.pem`, `key.pem`) as its own entity, only while Android encrypts the backup on the device. It never goes to a device-to-device transfer, the log or the diagnostics report. Back up to Google off deletes it with the settings.
- [ ] That entity carries a hash of `Settings.Secure.ANDROID_ID`, which survives a reinstall with the same signing key and changes after a factory reset. A different or missing value drops the identity, so an automatic restore never gives two phones one ID.
- [ ] A restored identity is installed while the engine is stopped, both files or neither. A damaged or mismatched pair is dropped, and the phone keeps or creates its own.
- [ ] The backup file and its screens as above, with light and dark screenshots.
- [ ] Test that sync resumes under the kept ID with an empty Syncthing database: nothing is deleted or reverted on the computer, and the computer asks for no new approval.
- [ ] Test on an image without Google services, with Android's backup off, with Back up to Google off and with an unencrypted transport: install, first start, pairing, sync, Settings, saving and restoring a file, and a reinstall that starts with a new ID, without a crash, a hang or a repeated error.
- [ ] Update decisions.md (Settings backup), flows.md, ui.md, the privacy policy, the comment in the data extraction rules, and check the Play data safety answers.
- [ ] Unit tests, `bash dev/check.sh` and the Emulator workflow green; independent review.

## Done

## Next
Start after scanner-camera-compose merges.
