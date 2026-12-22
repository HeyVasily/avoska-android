---
title: Keep the phone's device ID after a reinstall
priority: P2
assignee: agent
depends_on: [scanner-camera-compose]
touches: [app/src/main/java/app/avoska/backup, app/src/main/java/app/avoska/AppContainer.kt, app/src/main/res/xml, docs/decisions.md, docs/privacy.md, docs/verification.md]
---

## Goal
After Avoska is removed and installed again on the same phone, Android's backup returns its Syncthing identity with the settings. The device ID stays the same, and no computer has to accept the phone again. Without Google services or without a backup the app works in full: it creates a new identity and only the automatic restore is missing.

## Steps
- [ ] The backup agent writes the identity (`cert.pem`, `key.pem`) as its own entity, only to a backup Android encrypts on the device. It never goes to a device-to-device transfer, Export settings, the log or the diagnostics report. Back up to Google off deletes it with the settings.
- [ ] The entity carries a hash of `Settings.Secure.ANDROID_ID`, which survives a reinstall with the same signing key and changes after a factory reset. A different or missing value drops the identity, so two phones never share one ID.
- [ ] A restored identity is installed before the first engine start, both files or neither, and only when the phone has no identity yet. A damaged or mismatched pair is dropped and Syncthing creates a new one.
- [ ] Test that sync resumes under the kept ID with an empty Syncthing database: nothing is deleted or reverted on the computer, and the computer asks for no new approval.
- [ ] Test on an image without Google services, with Android's backup off, with Back up to Google off and with an unencrypted transport: install, first start, pairing, sync, Settings, and a reinstall that starts with a new ID, without a crash, a hang or a repeated error.
- [ ] Update decisions.md (Settings backup), the privacy policy, the comment in the data extraction rules, and check the Play data safety answers.
- [ ] Unit tests, `bash dev/check.sh` and the Emulator workflow green.

## Done

## Next
Start after scanner-camera-compose merges.
