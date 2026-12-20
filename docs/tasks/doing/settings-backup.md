---
title: Back up and restore settings and paired computers
priority: P1
assignee: agent
depends_on: []
touches:
  - app/src/main/
  - docs/privacy.md
  - docs/design/
---

## Goal
After a reinstall or on a new phone, Avoska gets back its paired computers, folders and settings without
adding them again: automatically through Android's Google backup, or from a file the user exported.

## Steps
- [ ] The backup holds the paired computers (device ID and name, no addresses), the folders and which
      computers share them, the selection kept on the phone and all settings. It never
      holds the phone's Syncthing identity (key and device ID), files, the Syncthing database or the
      diagnostic log.
- [ ] Google backup: Settings switch "Back up to Google", on by default; off, Avoska writes nothing to it and
      removes its copy at the next backup run. Avoska backs up only while Android encrypts the backup on the
      device (screen lock set). Under the switch: the date of the last backup that reached Android, or why
      none is made (no screen lock). A restore on install brings the data back; the phone gets a new device ID.
      Phone-to-phone transfer at setup follows the same switch.
- [ ] Settings > Export settings… writes a file where the user picks; Import settings… reads one, replaces
      the settings and adds the computers and folders the phone does not have, after a confirmation that
      names them. It keeps the selection of folders the phone already has.
- [ ] After a restore or import, the app says that each computer has to accept the phone once, with its new
      device ID.
- [ ] docs/privacy.md and docs/design describe both backups.
- [ ] Tests: restore and import bring back computers, folders and settings without the identity; the switch
      off writes no backup.

## Design
- State: computers and folders live only in Syncthing's config.xml (over REST); files/status.json has an
  address-free copy. Selection: files/selection.json. Settings: files/settings.properties. Identity: files/syncthing/cert.pem, key.pem.
- One versioned JSON document for both paths: {format, version, settings, computers:[{id,name}],
  folders:[{id,label,computers,keep}]}. Video positions stay out (inode keys are not portable). Built field by field from the stores; never reads
  files/syncthing/, drops the own ID, addresses, folder passwords, log, data used, user holds, journals and
  unsent phone changes. Validated whole before anything changes (marker, version not newer, size cap, IDs).
- One apply rule: replace settings, add what is missing, never change or remove an existing computer,
  folder, share, selection or copy. A Google restore is that import into an empty install. Folder paths are
  derived from IDs. A share that needs a folder password returns as a plain computer that offers again.
- Google: custom key-value BackupAgent (no file rule next to the key; data_extraction_rules keep excluding
  everything). onBackup is the only writer: switch off deletes the entity, unreadable or unchanged state
  writes nothing, otherwise one gzipped entity. onRestore writes files/restore.json only; AppContainer
  applies its local part before the engine starts, RestSyncEngine's first refresh adds computers and folders
  (paused, ignores *, unpause), keeping the pending file on failure.
- Add backup/BackupDocument.kt, BackupSource.kt, PendingRestore.kt, SettingsBackupAgent.kt,
  engine/RestoreApply.kt; Settings rows: switch, Export (CreateDocument), Import (OpenDocument, confirm with
  the computers' names). Change AndroidManifest (allowBackup true, backupAgent), AppSettings, SelectionStore,
  AppContainer (dataChanged on stop), RestSyncEngine, RestJson.newFolderConfig, docs incl. Data safety.
- Tests: round trip without identity/addresses/passwords; switch off writes nothing; bad files change
  nothing; RestoreApply adds only what is missing and repeats safely; one emulator case with the local backup
  transport and the peer in CI.

## Done

## Next
Implementation by the developer, then review and CI.
