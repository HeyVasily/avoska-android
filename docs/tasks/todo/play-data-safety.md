---
title: Check the Google Play data safety answers against the device ID backup
priority: P0
assignee: together
depends_on: []
touches: [docs/privacy.md]
---

## Goal

The Data safety form in Play Console is correct for the version that puts the phone's device ID in Android's backup with Google: its answers are either updated or checked and found right.

This file stays until the user says in plain words that the check is done. No pull request, release or cleanup deletes it before that.

## Steps

- [ ] Open the Data safety form of Avoska in Play Console (App content) and compare the saved answers with the expected ones below.
- [ ] Correct what differs and send the change for review.
- [ ] Check that `docs/privacy.md` says the same as the form.
- [ ] The user confirms that the form is right.

Expected answers:

- Data type: Device or other IDs, and no other type.
- Collected and shared: yes, because discovery and relay servers see the device ID.
- Processed ephemerally: no. Discovery servers keep the ID for a short time.
- Optional: Settings turns off discovery and relays, and Back up to Google.
- Purpose: app functionality.
- Encrypted in transit: yes. Deletion can be requested: yes, at the "Delete your data" section of `docs/privacy.md`.

## Done

- The ID and its private key go to Google's backup only when Android encrypts the backup on the phone. The form's help says that data nobody but the sender and recipient can read because of end-to-end encryption does not have to be declared. It says nothing about Android's own backup, so that this rule covers it is our reading.
- The ID is already covered by the declared type, so no new type is expected.

## Next

The user opens the form and compares it with the expected answers.
