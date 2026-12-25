# engine

The gomobile bridge in `bridge/` embeds the pinned Syncthing library and
downloads files. The host test harness exercises the bridge and the upstream
Syncthing behaviour on Linux with local peers. Findings are in
[Engine host-side findings](../docs/research/engine-host-findings.md).

## Bridge API

The bridge runs one Syncthing instance per process. `Start(home, networkJSON)`
forces a fresh loopback REST address and API key, enables GUI authentication,
turns off usage and crash reporting and upgrades, and sets the protocol close
timeout to one second. It returns once the REST API listens and Syncthing has
added every folder that is not paused, so a change or a download can follow at
once. Every folder gets no watcher, no periodic rescans, `ignorePerms`, no
conflict copies and Syncthing's trash can. Syncthing scans down to 1 MB of free
storage instead of 1 %, so that a deletion works on a full phone. With a change
journal in the home, `Start` first recovers the folder (see Changes from the
phone); a journal it cannot read fails the start. `Start` also deletes what an `InstallIdentity`
cut short left beside the pair. `Stop` waits for downloads, a change and
Syncthing to stop. From its beginning Syncthing makes no new connection: one made
while it stops could stay open, and the computer would refuse the next session
for 150 seconds.
`Running`, `Failure`, `APIAddress`, `APIKey` and `DeviceID` expose the
instance status. Exported calls use strings for data, bools for lifecycle status,
and errors. Calls that return data encode it as JSON or a single string, except the
list of a folder.

| Call | Result |
|---|---|
| `ReadIndex(folder, known)` | An `IndexList`: the files and directories of a folder, read whole in one query, so its pages show one state of the index whatever Syncthing stores meanwhile. `Revision` names that state; with `known` equal to it the list is `Unchanged` and has no pages. `Next` returns the pages, compact rows in the order of their paths ([list.go](bridge/list.go)), then an empty one; their entries must add up to `Count`. Symlinks and entries under a name that is not a directory are left out. A directory the index lacks although it has files in it, which Syncthing never announces under a temporary name, is listed. The read does not hold the lock of the other calls. `Stop` ends it, and pages of a stopped instance fail. |
| `FileInfo(folder, name)` | JSON object for a regular file with `size`, `modTime` (RFC 3339), `blocksHash` (hex) and `blockCount`. |
| `GlobalFiles(folder, namesJSON)` | JSON array in requested name order. Each row has `name`, `state` (`file`, `deleted`, `absent` or `other`), `size`, `modTime`, `blocksHash` and `version`. Only a valid tombstone is reported as `deleted`. Lookups use the index currently available, one name at a time. |
| `StagedBytes(targetDir)` | Decimal string with disk blocks allocated to the target’s staging files, including bitmaps. Missing staging is zero. Works while Syncthing is stopped. |
| `StagedFiles(targetDir)` | JSON array of staged files whose bitmap names them, with `folder`, `name`, `bytes` (allocated by the part and its bitmap) and `busy` (written by the running job). Works while Syncthing is stopped. |
| `IdentityID(certPEM, keyPEM)` | The device ID of a certificate and its private key. Fails, without detail, when Syncthing could not load the pair. Needs no running instance. |
| `InstallIdentity(home, certPEM, keyPEM)` | Gives the stopped Syncthing in the home another device ID and returns it. Fails while Syncthing runs; a pair that is not valid changes nothing. Removes the previous own device from `config.xml`, then replaces `key.pem` and `cert.pem`; the database, the computers, the folders and their passwords stay. After a failure or a kill midway the caller repeats it before the next `Start`, which would replace a half-installed pair with a new identity. Repeating a finished install changes nothing. |
| `ValidateNetwork(networkJSON)` | Nil when `Start` would accept the network options, otherwise the reason. Needs no running instance. |
| `DiscardStaged(targetDir, folder, namesJSON, orphans)` | Removes the part, bitmap and bitmap temp file of each named file. Names of the running job are skipped. With `orphans`, also removes staged files that no bitmap names. Returns JSON with `freedBytes` and `busy`, the skipped names. Works while Syncthing is stopped. |
| `StartDownload(folder, namesJSON, targetDir)` | A job ID. Pass a nonempty JSON array of folder-relative file names and an absolute output path inside the app-private directory that contains the engine home (`filesDir` on Android). The output must be disjoint from the shared folders and the engine home. All names must already resolve to regular files in the local index. Duplicate names are downloaded once. In a local-only session, jobs download only from devices configured when the session started. |
| `DownloadProgress(jobID)` | JSON with `state` (`running`, `completed`, `cancelled` or `failed`), an optional `error`, `bytesDone`, `bytesTotal` and `files`. Each file gives its name, byte counts, block reuse and fetch counts, and whether it is complete, along with its pinned `blocksHash`, `modTime` and `version`. The job’s `reason` is empty or the cause of a failure: `index-changed`, `no-space`, `peers-failed` (every connected provider failed to send a block) or `storage-error` (another local I/O error). |
| `CancelDownload(jobID)` | Waits for the job to stop and its parts to close. Repeating cancellation for the latest job is safe. |
| `StartChange(folder, changeJSON)` | A job ID. `changeJSON` is `{"id","kind","from","to","source"}`: kind `new` (`to`), `delete` (`from`) or `rename` (both); `id` is the app's queue entry; `source` is the file whose content the change publishes or removes, an absolute path inside the app-private directory and outside the engine home and the shared folders. Fails at once on invalid or Syncthing-reserved names, a path with control characters or spaces at its ends (an ignore line cannot hold it), a running download or change, a journal of another change, a missing source, or a folder that is not receive-only with `*`. A download is refused while a change runs. |
| `ChangeProgress(jobID)` | JSON with `state` (`running`, `applied`, `superseded`, `refused`, `cancelled` or `failed`), `stage` (`adopt`, `switch`, `disk`, `scan`, `confirm`, `restore`), `reason` (`not-adopted` or `changed-before-switch` when refused; `no-space`, `storage-error` or `scan-timeout` or `syncthing-stopped` when failed), `spaceNeeded` and `spaceFree` in bytes (with `no-space`, when known before a copy), `error` (also on an applied change whose restore failed), `confirmedBy`, `partial` (a superseded rename whose new name is the phone's), `mine` (when superseded, the paths whose global entry is the phone's result), `bytesTotal`, `bytesDone` and, when applied with a destination, `result` with its `size`, `modTime`, `blocksHash` and `version`. |
| `CancelChange(jobID)` | Ends the change at any stage and waits until the folder is receive-only with `*` and the copies are gone; other calls go on meanwhile. Once the change is on disk, the index is read once more, and a change a computer has ends `applied`. Each scan is bounded; if the restore fails, Syncthing stops, so the next `Start` restores it. |
| `RestoreMoved(home)` | Moves the files that a delete cut short left in Syncthing's folder back to the library, from the journal in the home; without one it does nothing. The app calls it at each start before it reads its list of files. A file that cannot go back stays for the next call. Fails with a journal it cannot read, and then moves nothing. Fails while Syncthing runs. |
| `SetChangeHoldForTest(stage)`, `ResumeChangeForTest(jobID)` | Make later changes wait after a stage (`held` in the progress) and let a held one go on. Only tests call them. |
| `SetFreeSpaceForTest(bytes)` | Makes later changes find this much free space; a negative number turns it off. Only tests call it. |
| `AnnounceKnown(knownJSON)` | Sends Syncthing's local discovery, on loopback, an announcement of each configured device's remembered direct addresses (`{"<device ID>": ["tcp://ip:port", …]}`), so its next dial tries them. They only add a first candidate: a device discovery already has addresses for is skipped, since an announcement replaces its entry, and so is an address whose last dial in this session failed after the device was last seen (`/rest/stats/device`): a failure before its latest connection is outdated. The entry lives in the discovery cache for 90 seconds; the configured addresses stay as they are. Relay and unspecified remembered addresses, unknown devices and this device are skipped. It sends nothing unless Syncthing's own IPv4 local discovery runs without an error, so another program on the port gets nothing. |
| `ProbeLocal(devicesJSON, timeoutMillis)` | Without Syncthing running, listens on Syncthing's local discovery port (IPv4 broadcast and IPv6 multicast, `lib/beacon`) for the device IDs in the JSON array. Sends one announcement under a random device ID and instance ID with no addresses, so a computer that hears it answers at once and nothing names the phone. Returns once every device was heard or at the timeout: JSON mapping each device heard to the subnets of the phone's interfaces it was heard on. Fails while Syncthing or another probe runs; `Start` ends a running probe first. |
| `DialNow()` | Pauses and resumes every configured device that is not connected or paused, so Syncthing dials it at once instead of at its next redial. Established connections are left alone; one that finishes its handshake between the check and the pause is closed and dialed again at once. Both changes happen under the bridge lock. Syncthing can save the config in between, so the paused devices are first listed in `dial-now-paused.json` in the home, and the next `Start` resumes them and deletes the list. The list is written and its directory synced before the pause; a list `Start` cannot read is kept and resumes nothing; one that does not parse resumes every paused device and is deleted. |
| `PageSize()` | The memory page size the Go runtime uses. |
| `SetCrashOutput(path)` | The Go runtime also writes the trace of a fatal error to this file, replacing its content, for the life of the process. |
| `PanicForTest(message)` | Panics on a new goroutine, which ends the process. Only the instrumented crash test calls it. |
| `SetLocalNetworksForTest(networksJSON)` | Replaces the interface subnets a local-only session allows with a JSON array of CIDRs; an empty string restores the phone's interfaces. Only tests call it. |
| `CheckDatabase(home)` | With Syncthing stopped, SQLite's integrity check of every database file in the home, one `name: result` line each; an error unless every result is `ok`. |

A session retains the latest job's snapshot and accepts one active job. Each
download pins the indexed size, modification time and block list at job start.
The phone's shared directories keep `.stignore` set to `*`.

### Changes from the phone

A change runs in stages. `adopt`: write the journal
(`phone-change.json` in the home: folder, paths, their parent directories, and
the files a delete moves); copy the source, with its modification time, to each
path the computers have as a file and create their existing parents; unignore exactly the paths and
their parents (glob characters escaped); full scan while receive-only. An
identical copy takes the global version; anything else is refused. `switch`:
send-only, a scan of the paths (it queues behind the restart's full scan),
then each path is checked again, since Syncthing could pull a computer's file
until the switch. `disk`: the rename, removal or copy. `scan`: the paths.
Every change needs 4 MB free beside its copies, for the scans, the database and
the journal, else it fails with `no-space` before anything moves.
A delete renames its source into the folder instead of copying it, so it needs
no other space; only a file with the indexed size and blocks is moved. `disk`
renames it back and syncs both directories before `scan` announces that the
folder has it no more, and the app deletes it once the change is applied. A file
that a pull deleted or replaced in the folder before the switch comes back from the trash can. Only a file with
the size and the blocks in the journal goes back; size and time together prove
it without a read. When neither place has it, computers replaced it more than
once, or past the trash can: nothing goes back, and the change is refused as
`changed-before-switch`.
A directory change (`"directory": true`) deletes or renames a directory with
the files and subdirectories it lists, each file with its own source, in one
switch: every directory is unignored exactly too, the index may hold nothing
else under the old or the new directory (checked at `adopt` and after
`switch`, else refused as `folder-changed`), and `disk` also makes the new
directories and removes the old ones.
`confirm`: wait until every path's global entry is the phone's result (the
source deleted; the destination modified by the phone with the source's size,
modification time and blocks; a new directory present) and one trusted device
of the folder has it. Old directories are waited for 10 seconds more on that
device, since a computer keeps one that holds files it ignores. If
a computer's change won for a path, the paths that are the phone's result
still reach a computer first. `restore`: `*`, receive-only, full scan, the
moved files back in the library, the copies and the temporary files of a pull
cut short removed, the journal deleted. If that fails, `restore` stops Syncthing,
moves the files back and keeps the journal; `CancelChange` then returns the
error. With a journal, `Start` moves the files
back, sets the folder receive-only with `*`, removes the copies and deletes the
journal before any folder runs, and fails if a file cannot go back; the app then runs the change again, which completes an earlier
attempt's result or makes the change anew.

Syncthing keeps a file's block size when the file grows or shrinks past a
block size limit, as long as it stays half or twice the size for the new
length; a name keeps it after a deletion too. Syncthing's scan of the copies
follows this by itself. To recognise its own result at a new name, the bridge
hashes the source with the block size of that name's index entry.

One scheduler assigns blocks to current providers and prefers the peer with
the fewest bytes outstanding. While a peer connected over a local network
has the file, the others serve only the blocks it cannot: it lacks the file,
disconnected, failed the block, or owes replies and delivered nothing for 30
seconds. Errors do not restart that clock. It is void once nobody asked that
peer for 30 seconds, or for two minutes while it still holds reads and has
room for a block. A single block it holds for two minutes while it delivers
others may also go elsewhere. Every two seconds the job reads from Syncthing
which links are local. Each peer has a window of eight reads and 32 MiB. A
silent peer fills its own window while other peers keep serving files. A
read pending for 30 seconds can get another provider. The original read
continues, and any duplicate reply is discarded after the first verified
copy. Transport errors allow retry after a 250 ms peer cooldown. Two content
failures exhaust that peer for the block. A missing index row is retried
when providers disappear. A tombstone or a confirmed content change ends the
download. If a job ends with reads still in flight, their slots remain
charged across jobs in the same engine session until Syncthing returns the
reply or disconnects. Cancelling a job closes its parts promptly.

The scheduler probes pending files before opening them and closes idle parts
while they wait for a provider. The aggregate open-part limit is eight per
known peer plus four local slots, including parts being published. Verified
replies are checkpointed in batches of up to eight independently of other
reads still in flight.

Verified blocks are written by offset to a staged `.part` file. Staging uses
a sibling directory named `.avoska-parts-<SHA-256 of canonical target path>`
on the same filesystem as the output. The part and bitmap have fixed-length
names keyed by the SHA-256 of the folder ID, a NUL separator, and the indexed
file name. Published paths retain their indexed names.

The bitmap also records the folder ID and indexed name, so the staging calls
can list and discard parts by name; a bitmap without them names no part. A
bitmap is trusted only when its folder and
name hash to its own file name. While Syncthing is stopped, the staging calls
use the canonical target path; while it runs, they check the target as a
download does.

Before writing a batch, the bridge saves its block numbers with the durable
bitmap. After syncing the part, it atomically records those verified blocks
and clears the in-flight entries. On restart after an interrupted write, the
bridge checks the in-flight ranges and reuses the earlier durable blocks of
the same staged file. Recovery assumes the staging directory is app-private
and only the bridge writes to it. An unexplained stamp or identity change
triggers a scan of the existing part. Progress shows durable bytes. On
completion the bridge sets the modification time, syncs and renames the part,
removes the bitmap, and syncs both directories. Before a checkpoint or publication depends on a
new directory, the bridge syncs the entry in its parent.

### Network options

An empty `networkJSON` or `{}` uses stock Syncthing listeners, discovery,
relays and STUN servers. `listenAddresses` optionally replaces the direct
TCP and QUIC listeners. Providing any of `discoveryServers`, `relayServers`
or `stunServers` switches all three server lists to explicit mode. In that
mode omitted or empty lists disable their respective service. For example,
`{"discoveryServers":[]}` preserves direct listeners and makes no global
discovery, relay or STUN requests. Custom addresses replace the public
defaults and are supplied as arrays of discovery URLs, relay URLs and STUN
`host:port` addresses. The user selects the server, which controls its
redirects and any relay addresses its dynamic pool returns. Unknown keys and
null values are rejected. Local discovery uses
Syncthing's local discovery setting.

`"localOnly": true` starts a session that connects only over local networks:
it turns relays, global discovery, STUN and NAT off whatever the server lists
say, keeps only the `tcp` entries of the listen list (a QUIC connection the
phone accepts could move to another address after admission), and sets
`allowedNetworks` on every configured device and on the device defaults to
the subnets of the running interfaces, loopback, link-local and
`alwaysLocalNets`. `"localNetworks": ["192.168.43.1/24"]` beside it sets exactly
those subnets instead: the app names its own hotspot or cable there for a run
it starts by itself. Syncthing then neither dials nor accepts a configured
device's connection from another address, except for a device removed and
added again: Syncthing admits its connection without the address check while
the device is away. Best effort: open connections are not checked again, so
after a switch of the phone's network, which ends the run in the app, or a
device removed and added again, a connection admitted before can still carry
data; and a QUIC connection the phone dials is checked by the address it
dials only, so on an asymmetric path the computer's data can arrive from a
non-local source address.
`Start` fails when it cannot read the interfaces or the enumeration finds
none. A start without `localOnly` clears `allowedNetworks` again. Syncthing does not re-check open connections when its
configuration changes, so the app switches modes by restarting the session. The app's Discovery and relays screen
chooses the options; `ValidateNetwork(networkJSON)` checks them as `Start`
would, without starting Syncthing.

Addresses are checked up front with the rules Syncthing applies only when it
starts using a server: a discovery URL with `id` needs a valid device ID, an
`http://` discovery URL needs `insecure` (or `id`) and `noannounce`, and a
`relay://` URL needs a port and, with `id`, a valid device ID.

`dev/build-bridge.sh` builds an AAR using the Go version and the
gomobile/gobind tool versions pinned in `go.mod`.

## Running

```sh
bash dev/test-engine.sh                         # default suite
bash dev/test-engine.sh -test.run TestPaused    # one test
```

The script vets the module, builds the test binary and Syncthing's relay server
(`cmd/strelaysrv` from the pinned module, for the local peer tests) into
`.build/engine/` and,
where `unshare -rn` and `ip` work, runs it in a network namespace that has only
a loopback interface. Otherwise it prints a warning and runs without one; the
tests then rely on their loopback-only configuration. Inside the namespace
Syncthing warns that it runs as a privileged user; that is the namespace's
uid 0 and is harmless. Output is also written to `.build/engine/test.log`.
Measurements are logged as lines starting with `RESULT`.

Heavier runs:

| Variable | Default | Meaning |
|---|---|---|
| `ENGINE_CYCLES` | 20 | start/stop cycles in `TestStartStopCycles` |
| `ENGINE_DATABASE_FILES` | unset | a number of files runs `TestDatabaseMaintenance`, which prints the database's size through changes with and without maintenance |
| `ENGINE_DATABASE_DIR` | unset | an existing directory where `TestDatabaseMaintenance` keeps the database and from which `TestMaintenanceInterrupted` takes it to measure the maintenance and to stop and kill Syncthing during it |
| `ENGINE_INDEX_SCALE` | unset | `1` runs the cold, warm and delta refreshes for a synthetic 20 GB index |
| `ENGINE_INDEX_SCALE_BIG` and `ENGINE_INDEX_SCALE_SMALL` | 200 and 9800 | sparse 100 MiB files and 1 KiB files for the index scale test |
| `ENGINE_LOG` | unset | `1` sends Syncthing's debug log to stderr |
| `ENGINE_NETNS` | 1 | `0` runs without the network namespace |

Run the index scale test with
`ENGINE_INDEX_SCALE=1 bash dev/test-engine.sh -test.run '^TestBridgeIndexScale$'`.

## How it works

- The "phone" runs the shipped bridge for bridge download and index-scale
  tests. Pairing, folder pause and lifecycle tests drive embedded Syncthing
  over REST and `/rest/events`.
- The "computer" is the same test binary run again as a child process in
  helper mode (`TestMain`), so it is Syncthing from the same pinned module. The
  bridge runs in a separate child process to test recovery after SIGKILL.
- Both use temporary homes, static `tcp://127.0.0.1:<port>` addresses, and
  have global and local discovery, relays, NAT, usage and crash reporting,
  upgrades and the browser turned off. The local peer tests add a private relay
  on loopback, read its `/status` counters, and, for the upgrade, local
  discovery. The local-only tests check that a local-only session never uses
  the relay, that a running download waits while only the relay is left and
  resumes over the local address, that `allowedNetworks` refuses an address
  outside the allowed subnets, both when the phone dials and when it listens,
  and that a computer that can reach the phone only over QUIC connects only
  in a normal session.
  They log each session restart's time.
- The test binary with `ENGINE_ANNOUNCE_TO=<file>` and
  `ENGINE_ANNOUNCE="<device ID> <address>..."` writes that device's local
  discovery packet; the emulator harness sends it to the phone. The phone folder is receive-only and is
  created paused, set to `*`, then unpaused.

## Pinned versions

- Syncthing v2.1.7, commit `d6d0181f7d466381c4b39ec8fd944c364f939b32`, as the
  pseudo-version `v1.30.0-rc.1.0.20261020195438-d6d0181f7d46`; the module
  path has no `/v2`, so the tag cannot be required directly.
- Go 1.26.12, pinned in `engine/go.mod`. With an older `go` installed,
  `GOTOOLCHAIN=auto` (the default) downloads it.
- Syncthing's two `replace` directives are copied into `go.mod`. The
  `jackpal/gateway` one targets v1.1.1 while Syncthing requires v1.2.0, so it
  has no effect upstream either; it is kept identical on purpose.
- Build tag `noassets`: the module does not contain the generated GUI assets.
  The app never serves the GUI, so this is what it needs too. The bridge and
  host tests carry `//go:build noassets`.
