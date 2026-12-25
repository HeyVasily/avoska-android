# CI

The repository is public. `.github/workflows/ci.yml` runs on every pull request and on every push to `master`. A new push to a pull request cancels the check of the previous one. Run the same checks locally with `bash dev/check.sh`; each check reports all violations, not only the first.

| Check | Script | What it catches |
|---|---|---|
| Secrets | `dev/check-secrets.sh` | gitleaks over the history of the checked-out commit and the uncommitted working tree; other fetched branches are left to their own checks |
| Repository rules | `dev/check-repo.sh` | signing keys, `local.properties` and similar files, APK/AAB files, files over 1 MiB (except `gradle/verification-metadata.xml`), Cyrillic text, development machine paths, missing dependency protections (below), links and images of the [landing page](#landing-page) that do not resolve (`dev/check-site.py`; links to other sites are not fetched) |
| Workflows | `dev/lint-workflows.sh` | actionlint, zizmor and ShellCheck; secrets outside an environment or in a pull request workflow (below) |
| Android | `dev/check-android.sh` | Android Lint, unit tests, a debug build, the release App Bundle, the instrumented test APK (compiled only), then `dev/check-16kb.sh`, `dev/check-debug-probe.sh` (the end-to-end state probe and the engine commands are in the debug build only), the [Baseline Profile](#baseline-profile) and `dev/check-licenses.py` |
| Engine | `dev/test-engine.sh` | Go tests of the Syncthing bridge and of the engine against real Syncthing peers on the host ([engine/README.md](../engine/README.md)), about 15 minutes in CI; not part of `dev/check.sh` |
| CodeQL | `.github/workflows/codeql.yml` | code scanning of Kotlin, Go and the workflows; not part of `dev/check.sh` |
| Emulator | `.github/workflows/emulator.yml` | instrumented tests, cold starts, the database after kills, a Go panic's trace, a Sync job under device conditions, and the release bundle on API 34 (4 KB pages) and API 36 (4 KB and 16 KB pages) |
| End-to-end Syncthing | `.github/workflows/emulator.yml` | real peer pairing, selective download, background completion, stop and network resume, deselect, on API 36 with 4 KB and native 16 KB pages |
| VLC playback | `.github/workflows/emulator.yml` | opens and seeks a video with the latest x86_64 VLC from F-Droid, on API 36 AOSP with 4 KB pages |
| Emulator readiness | `dev/test-emulator-attempts.py` | Host checks with fake adb for guest memory sampling, the low memory kill count, the root shell and boot state the device reports, and attempt diagnostics |
| Resilience | `.github/workflows/resilience.yml` | seeded peer changes, app actions and faults during sync, checked against invariants each round, on API 34 and 36, nightly and on demand ([below](#resilience)); its host tests are part of `dev/check.sh` |
| Exploratory | `.github/workflows/exploratory.yml` | the race detector on the bridge's tests, fuzzing, every debug scene and a random walk through the app, nightly and on demand ([below](#exploratory)); its host tests are part of `dev/check.sh` |
| End-to-end lint | `dev/lint-e2e.sh` | synchronisation rules of the Bash launcher and the Python device runner ([verification.md](verification.md#rules-for-the-script)), against a baseline that only shrinks; `--self-test` checks the rules on fixtures |
| End-to-end host tests | `python3 -B -m unittest discover -s dev/e2e` | Fake-adb completed reads, probes, UI, screen reader and diagnostic guards, and the peer gate byte allowance |
| Device waits | `dev/test-device-wait.py` | Host checks that device observers return unknown on incomplete reads or service errors, nested waits keep log-read evidence, and publication, REST health and screen capture checks require complete data. |
| Crash coverage | `dev/test-crash-coverage.py` | Host checks of `dev/crash-coverage.py`, which the device scripts use for their crash checks: an empty, cleared or rotated crash buffer fails, a crash after the interval's marker fails, an intact interval passes; marking writes to logd and retries a marker that did not land |
| F-Droid scanner | `.github/workflows/fdroid-scanner.yml` | suspected non-free dependencies and bundled binaries in tracked source |

Tools (actionlint, zizmor, gitleaks, OSV-Scanner, yq, bundletool) are official release binaries, for bundletool its release JAR, pinned by version and SHA-256 in `dev/pinned-tool.sh`, cached in `.build/tools/`. Actions are pinned by commit SHA; Dependabot updates them weekly.

## Android

`dev/check-android.sh` does nothing until `gradlew` exists. From then on it runs `lint`, `testDebugUnitTest`, `assembleDebug`, `bundleRelease` and `assembleDebugAndroidTest` for all modules, and needs a JDK and `ANDROID_HOME`. CI also validates the Gradle wrapper and keeps the reports of a failed build for 7 days.

Android Lint reads Kotlin sources while it analyses them, so a source change during a Gradle build can crash its Kotlin analysis (PSI, FIR or UAST errors such as `AsyncExecutionService.getService` returning null). `dev/check-android.sh` records the path, SHA-256 and change time (ctime, which every write updates) of every file under `app/src` and `engine` before and after its Gradle build. It fails and names each added, removed or changed path, in shell-quoted form. A rename shows as one removed and one added path. A file counts as changed when its content or its change time differs, so a write is caught even when the original bytes and modification time are restored before the build ends; reading a file leaves it unchanged. It stops before Gradle when the first inventory fails. When the second inventory or the comparison fails, the check fails and the checks after Gradle still run.

The app build compiles the Syncthing bridge from `engine/` (`dev/build-bridge.sh`), so it also needs Go and NDK 30.0.16248370 in `ANDROID_NDK_HOME`. GitHub runners ship an older NDK; in CI `dev/install-ndk.sh` installs the expected one with `sdkmanager`.

For pull requests that change `app/`, `engine/`, `gradle/`, the Gradle build files, or the bridge build script, gomobile patch or NDK setup script, the `android` job keeps the debug APK from a successful build as the `avoska-debug-apk` artifact for 7 days. Downloading the artifact requires signing in to GitHub.

### Open source software

Every app build generates `assets/open-source-licenses.json` for its variant. The generator reads
the Go build metadata from both bridge libraries. It copies linked modules' licenses from the
module cache, including replacement modules, and reads reviewed attribution from the pinned
sources when an Apache license uses a template. It scans the Go PC-line tables of both bridge
libraries for toolchain and module sources, adds file-level notices from those sources and
the cgo runtime files, and follows generator references that resolve to pinned source files. The inventory
records the NDK versions from the Android ELF notes and shares the Bionic startup notice across
the reviewed versions. Syncthing's exact Go version stays in the inventory, while the screen
shows the release tag recorded for its commit in `dev/licenses/syncthing-releases.json`.

Gradle supplies the AARs and JARs selected for the runtime classpath. The generator preserves
license and notice files inside those archives, including nested JARs. It checks the digest of
OkHttp's embedded Public Suffix List against the pinned Maven record, includes the MPL-2.0 notice
and license, and links to the list revision that produces those exact bytes. It includes the
pinned Unicode license and copyright notice for the Go, x/net, x/text, and OkHttp entries with
Unicode tables. Python 3 runs generation offline with the same Go and Gradle caches used by the
build.

The allow list is Apache-2.0, BSD-1-Clause, BSD-2-Clause, BSD-3-Clause, ISC, MIT, MPL-2.0,
Public Domain, SunPro, and Unicode-3.0. Review new Go license or file notice digests and Maven
runtime coordinates in `dev/licenses/`. For a dependency update, check the exact upstream license
and notices before updating those records. `dev/check.sh` uses Gradle's resolved coordinates and
the linked Go module versions to validate the debug APK and release App Bundle inventories. It
also checks the packaged native library metadata, Public Suffix List and Unicode tables, along
with license IDs and byte equality of each packaged and generated inventory. The checker
rebuilds every Go license entry from the pinned linked sources and compares its license IDs and
full notice hash with the packaged entry. The reviewed notice records pin the exact text hashes and license IDs for the Go standard library, Public Suffix
List, Unicode-bearing components, and Bionic. Tests cover upstream file credits and reject
missing components, wrong versions, disallowed licenses, and damaged notices even when both
JSON copies match.

The Compose tests check the Open source software row and subtitle in Settings, open Syncthing's
detail, and check the source link and Back in both themes. On a successful run the Emulator workflow uploads `license-screenshots-api*` artifacts (named by API and page size) with
`open-source-software-settings-{light,dark}.png`, `open-source-software-{light,dark}.png`, and
`syncthing-license-{light,dark}.png`. The same artifacts hold `player-*.png`: the player upright, on its
side and on the smallest screen, and the bar of a video whose player closed on a phone in both themes,
on the smallest phone with 2x text (`-none`: the same without the bar), on its side and on a tablet.

### Gradle dependency cache

CI, CodeQL and Emulator restore the same GitHub Actions cache for Gradle's downloaded artifacts, repository metadata and wrapper distribution. The key uses the runner OS and architecture and a hash of the Gradle build inputs, Android check script and Gradle setup action. Only the CI Android job saves an entry, after its full check succeeds. A `master` entry is visible to pull requests. A pull request can also save an entry for its own merge ref, which only runs of that pull request can restore. The previous `setup-gradle` cache could restore an older or partial snapshot, including state saved after a failed build.

An exact hit runs Gradle with `--offline` and strict dependency verification. The job log reports the matched key and offline mode. Without an exact hit, the job can reuse the latest cache for the same runner platform and wrapper properties, then resolve missing entries online with `--info` to log repository requests. A wrapper configuration without a matching cache downloads and verifies the distribution before unpacking it. Gradle retries transient repository errors, including HTTP 429 and 5xx, up to four total attempts with waits of 5, 10 and 20 seconds. Each build and test still runs once. CodeQL continues to disable the Gradle build cache so it can observe Kotlin compilation.

`settings.gradle.kts` resolves the Android application and test, Kotlin Android, Kotlin Compose and Baseline Profile plugins directly to their implementation modules. Their versions come from `gradle/libs.versions.toml`. This avoids fetching plugin marker POMs on cold builds.

The CI setup action sets `AVOSKA_CI_MAVEN_MIRROR=true` to enable the fixed Google Maven Central mirror ahead of Maven Central for plugin implementations and project dependencies. Maven Central is the next source for modules absent from the mirror. Once Gradle finds a module's metadata, it downloads that module's artifacts from the same repository and verifies them against `gradle/verification-metadata.xml`. Local builds retain the original repository order. [Google's mirror documentation](https://maven-central.storage.googleapis.com/index.html)

## CodeQL

`.github/workflows/codeql.yml` is an advanced setup: GitHub's default setup builds Kotlin without a way to install Go and the NDK first. It runs on pull requests, on pushes to `master` and weekly. The `master` ruleset requires its results. The default setup has to stay disabled in the repository settings, because GitHub rejects advanced-setup results while it is enabled.

The Go job builds the bridge with the `noassets` tag so CodeQL sees the Go source compiled by the app.

Kotlin is held at a version CodeQL's Kotlin extractor supports; Dependabot ignores newer Kotlin versions (`.github/dependabot.yml`).

## 16 KB pages

`dev/check-16kb.sh [apk|aab...]` checks every APK under `*/build/outputs/apk/` (except the androidTest APK) and every App Bundle under `*/build/outputs/bundle/`, or the files it is given. A bundle is checked through the split APKs that bundletool generates from it, as Play would serve them, after `bundletool validate`; its config must store libraries uncompressed with `PAGE_ALIGNMENT_16K`. In each APK it checks:

- `zipalign -c -P 16`;
- every library is built for the CPU of its ABI directory (ELF `e_machine`: AArch64, x86-64, ARM, 386);
- every `arm64-v8a` and `x86_64` library is stored uncompressed, and every LOAD segment is aligned to 16 KB;
- each of `arm64-v8a` and `x86_64` has the Syncthing bridge, `libgojni.so` (for a bundle: in one of its splits).

`dev/check-android.sh` passes it the debug APK and the release bundle by path, so a missing output fails the check.

At runtime the emulator workflow checks the app on a 16 KB device. Background: [research/16kb-page-size.md](research/16kb-page-size.md).

## Baseline profile

The app ships a Baseline Profile, so ART compiles the UI code of starting the app and of moving through folders ahead of time instead of interpreting it on first use. The journey runs on the demo engine, so the profile covers the UI, not the Syncthing engine code. `app/src/main/generated/baselineProfiles/baseline-prof.txt` is committed and is a plain source file of every build: AGP merges it with the profiles that the libraries ship and compiles the result into each non-debuggable APK and bundle; `androidx.profileinstaller` installs it on devices that do not get it from Play. `assembleRelease` and `bundleRelease` never generate it (`automaticGenerationDuringBuild = false`), so the Release workflow and F-Droid build from the committed file and the build stays reproducible. `dev/check-android.sh` fails when the release build's merged profile has no `app.avoska` rules or the release bundle has no compiled profile, and it compiles the journey and the `nonMinifiedRelease` app sources.

The `androidx.baselineprofile` plugin and the `:baselineprofile` module generate it. The journey (`BaselineProfileGenerator`) starts the app on the `folders` debug scene, opens Movies and its Series folder, goes back, switches the Files tabs and goes back to the folder list. The plugin adds the `nonMinifiedRelease` and `benchmarkRelease` build types to the app; `nonMinifiedRelease` compiles the debug sources instead of the release ones, so the scenes and the demo engine fill the screens. The filter keeps only `app.avoska` rules, without the debug scenes and the demo engine: the libraries' own profiles cover their code, and the file stays under the 1 MiB limit of [Repository rules](#ci).

To regenerate it after a change to startup or navigation, connect one device or emulator with API 34 or later (no root needed), then run:

```sh
./gradlew :app:generateBaselineProfile
```

The task builds both APKs, runs the journey on the device and writes the file into `app/src/main/generated/baselineProfiles/`; commit it with the change. AGP's test engine calls `adb` on the default server port 5037; with an adb server on another port, make port 5037 reach it for the run. The task also succeeds when the test could not reach the device, so check that the file changed and that `baselineprofile/build/outputs/androidTest-results/connected/` reports the test as passed.

## Emulator

`.github/workflows/emulator.yml` runs the instrumented tests (`app/src/androidTest`) with `dev/instrumented-tests.sh --device` on GitHub's hosted runners, which have KVM, on three x86_64 images:

| API | SDK image | Page size | RAM |
|---|---|---|---|
| 34 (minSdk) | `aosp_atd` | 4 KB | 2048 MiB |
| 36 (targetSdk) | `default` (AOSP) | 4 KB | 3072 MiB |
| 36 (targetSdk) | `google_apis_ps16k` | 16 KB | 4096 MiB |

The script checks the page size the job expects, installs the debug app and its test APK fresh, runs them with `am instrument`, and fails on a failed test or an app crash in logcat. Each `am instrument` run has a time limit (900 s for the main one, which takes 270 to 300 s), so a hang fails the job with its logs kept. The tests start the real Syncthing through the bridge, and check that an executable mapping of `base.apk` lies inside the bytes of `libgojni.so` in the APK, so the library runs from the APK in place. The script refuses to run the tests over an existing install, and keeps logcat and the crash log in `.build/instrumented/` on every exit. On 16 KB pages the script also fails unless `dumpsys package` shows `pageSizeCompat=0`, that is, Android runs the app without page size compatibility mode; as a control, a copy of the APK with its libraries moved to 4 KB offsets must get a nonzero value. It does not use Gradle's `connectedDebugAndroidTest`, which downloads the Unified Test Platform outside `gradle/verification-metadata.xml`.

Every emulator job, also in the end-to-end and Resilience workflows, starts the emulator with `-feature -HardwareDecoder`, so videos decode with Android's software decoders. The emulator's host-backed decoder (`c2.goldfish.h264.decoder`) crashed or hung its codec service in instrumented runs, which left the player buffering; phones use their own decoders.

The API 34 AOSP Automated Test Device uses `-lowram` to honor the 2048 MiB setting. The 4 KB instrumented jobs enable deep idle for the Doze test. The API 36 AOSP `default` image provides the phone UI without Google apps. The notification shade and keyboard are needed by the end-to-end harness. [Automated Test Device image differences](https://developer.android.com/studio/test/managed-devices#whats_removed_from_atd_images)

The API 36 Google APIs 16 KB phone image provides native 16 KB coverage. The 4096 MiB configuration had fewer low-memory kills during cold boot than the 2560 MiB configuration. Cold-boot background work on this image can trigger Android's low-memory killer while the test app is in the foreground. The 16 KB instrumented and end-to-end jobs first require a root shell (`su 0`, a capability error otherwise). They wait until the device reports user 0 unlocked and `ro.runtime.firstboot`, which Android's BootReceiver sets when it receives BOOT_COMPLETED (read as root), and the broadcast queues idle, then require at least three healthy memory samples across ten seconds. A healthy sample has at least 512 MiB of available guest RAM and a complete read of Android's low-memory kill count (`dumpsys activity lmk`, with the completion sentinel of `dev/device-wait.sh` and only the lines that dump prints). A new low-memory kill or an unreadable sample restarts the quiet window. The gate reads the kills again immediately before starting tests. The boot log capture stays a diagnostic.

The tests also compare the Go runtime's page size with the device's, and `WatcherTest` checks that Syncthing's filesystem watcher reports a file created, changed, renamed and deleted in a local folder. `BackgroundScheduleTest` runs next in its own instrumentation run, on WorkManager's test implementation. `QrScannerCameraTest` scans a device ID through the emulator's back camera, which shows `dev/testdata/scanner/device-id-qr.png` (`-camera-back imagefile:`; the upright frame shows the left 9/16 of a 4:3 image, so the code is centred there); emulators from android-broker have no such camera and skip it. `SettingsBackupAgentTest` runs in its own instrumentation run on Android's local backup transport with a root shell: with its fake encryption the backup holds the computers without the phone's own ID, and the phone's identity apart from them; without encryption or after a reset the identity is removed, a phone without one that was not reset keeps the stored copy, and with Back up to Google off the transport holds nothing. After the tests, the script cold-starts the app five times, alternating `am force-stop` with Syncthing running and a clean stop through Home, and requires the same device ID each time. `EngineDatabaseTest` then checks Syncthing's databases with SQLite's integrity check after the kills, starts the app, and after a clean stop finds the write-ahead logs checkpointed and the databases intact. `GoCrashTest` ends the process with a Go panic; the next start must write the panic's trace to logcat under the `AvoskaGoCrash` tag. A Sync job in the background then goes through a process kill, removal from Recents, Doze, Battery Saver, denied notifications and restricted battery use ([verification](verification.md#transfer-tests)). In the same job, `dev/bundle-smoke.sh --device` installs the minified release App Bundle through bundletool's APKs for the device, signed with a throwaway key, and requires that the app starts Syncthing (its REST API on a loopback port answers the health check, and after Home that listener is gone from a complete read of the socket table) without a crash, without page size compatibility mode on 16 KB pages, and with the same device ID after the APKs are installed again over its data. `dev/page-size-compat.sh` reads the compatibility mode for both scripts.

The three instrumented jobs took about 8.5 to 11 minutes in the image-split verification run. The workflow runs weekly, on demand (`workflow_dispatch`), on pushes to `master`, and on every push to a pull request whose changes include the app (`app/build.gradle.kts`, `app/src/main`, `app/src/debug`, `app/src/androidTest`), the bridge (`engine/`), the Gradle build (`gradlew`, root `build.gradle.kts`, `settings.gradle.kts`, `gradle.properties`, `gradle/wrapper/`, `gradle/libs.versions.toml`, `gradle/verification-metadata.xml`), the build scripts (`dev/build-app.sh`, `dev/build-bridge.sh`, `dev/gomobile-relative-module.patch`, `dev/install-ndk.sh`), the workflow, the shared Gradle cache action, or the scripts the jobs run on the emulator (`dev/device-wait.sh`, `dev/e2e/device.py`, `dev/resilience/device.py`, `dev/resilience/waits.py`, `dev/emulator-attempts.sh`, `dev/emulator-memory.py`, `dev/instrumented-tests.sh`, `dev/bundle-smoke.sh`, `dev/page-size-compat.sh`). A new push to a pull request cancels its running check; other runs are never cancelled. Locally, `bash dev/instrumented-tests.sh` builds and runs the same tests on an emulator from android-broker (`E2E_API`, default 36; the broker has no 16 KB image).

The **End-to-end Syncthing test** job runs twice a day (05:17 and 17:17 UTC) when `master` has changed since the last scheduled run, weekly, and when you choose **Actions → Emulator → Run workflow**. A small planning job compares `master` with the commit of the last completed, not cancelled, scheduled run of the workflow and starts the job only for a new commit. The **repeat** input of a manual run (1 to 20) starts that many parallel 4 KB runs. Each scheduled run that passes planning and each manual dispatch adds one 16 KB run. Every run is two parallel jobs: `main`, and `backup` with the [backup and restore scenarios](verification.md#backup-and-restore), so neither page size skips a scenario and the main job does not get longer. The first 4 KB run has a third job, `upgrade`, which installs the build over the last release ([Upgrade](verification.md#upgrade)); one page size is enough for the stored state. `E2E_SCENARIOS` chooses the part; unset, as in a local run, the suite runs `main` and `backup`. The job and artifact names carry the page size, run identifier and part. The job is optional for merging; a red run is a defect to fix at its root cause, as `AGENTS.md` requires.

On a manual dispatch, `screenshots` (default `false`) adds the raw light and dark Files captures to the API 36 4 KB run 1 artifact.

To verify a pull request's pairing behavior, dispatch Emulator on the pull request branch. The numbered and 16 KB `main` jobs include the interrupted pairing scenarios on each dispatch and schedule. The existing job limit is 60 minutes. The device result logs each case and the total added time. [Interrupted pairing checks](verification.md#interrupted-pairing)

The numbered Syncthing jobs and standalone **VLC playback** use the API 36 AOSP image. The compatibility job uses the API 36 Google APIs 16 KB image with 6144 MiB of guest RAM. This gives the background download more memory headroom after the boot readiness gate. The emulator uses the Pixel 2 device profile. Each job verifies the guest page size, and the 16 KB job checks with `dev/page-size-compat.sh` that the app runs in native 16 KB mode. The emulator reaches the runner through `10.0.2.2`, the alias for host loopback. The Syncthing scenarios check real UIDT background completion, durable partial reuse, network pause, deselect and lifecycle. The VLC job runs once with the plan. It fetches the latest x86_64 VLC from F-Droid using `dev/fetch-vlc.sh` and passes it via `E2E_VLC_APK`. The fetch skips a higher code when its complete APK proves it targets another ABI.

The jobs retain results, wait receipts, the diagnostic logcat stream, crash coverage, the peer log and available captures for 7 days. The artifacts are named `e2e-api36-pages<page-size>-run<id>-<part>-<attempt>` and `vlc-api36-pages4096-<attempt>`. The artifacts exclude the peer working directory, binary, and REST traffic.

### End-to-end stress

Manual runs assign both jobs of the eighth, ninth and tenth run of each group of ten to
stress lanes. The slow lane uses one emulator core and a 1.5× wait budget.
The jitter lane inserts seeded delays of 1–250 ms at action boundaries.
The scaled lane uses a 0.8× wait budget. A run with `repeat=10` covers the
three stress lanes and seven normal runs. The result names the lane,
timeout scale and delay seed. `pacing.jsonl` records each injected delay.

Treat every failure as a defect even if a later commit passes. Keep and
inspect the first run's artifacts, identify the root cause in the app, the
harness or the runner, and dispatch a fresh run on the fix. A failure on
master or in a scheduled run takes priority over feature work. The
automatic boot retry below keeps evidence from both attempts.
### Emulator memory diagnostics

Each instrumented, end-to-end and Resilience attempt collects guest `/proc/meminfo` about twice a second while its workload runs. It records app and system `dumpsys meminfo` before the harness and when a once-per-second `pm path app.avoska` probe first finds the installed app. The installation snapshot can follow the app's first launch. The first Syncthing start and the first two download publications trigger snapshots when those markers reach the emulator log. Collection errors produce warnings and the harness determines the test result.

The workflow extracts low-memory kills from each attempt's boot log. The `instrumented-memory-*` artifact and the end-to-end and Resilience result artifacts keep the per-attempt memory diagnostics on successful and failed runs.
The same artifacts keep each attempt's host ADB server log (`adb-server.log`) and emulator stdout and stderr (`emulator.log`) alongside `proc-meminfo.txt`. End-to-end artifacts also include read-only ADB transport snapshots after boot and after the background-completion marker.

### Emulator boot failures

Every emulator job writes the emulator's own output (`-stdouterr-file`, with kernel messages) and its boot logcat (`-logcat-output`) to a directory per attempt, and its script marks the directory once the emulator has booted. When an attempt fails, `dev/emulator-attempts.sh diagnose` keeps the emulator output and boot logcat in `.build/emulator-boot/attempt-N/`. When the boot mark is absent, it also keeps runner diagnostics and stops what is left of the emulator. The job then runs once more and reports the first boot failure as a warning on the run. The artifact of the job holds the diagnostics: find the cause of every boot failure.

## Large folders

`.github/workflows/large-folders.yml` measures the app with a folder of many files: memory, folder reads, catalogue writes, stalls of the main thread, start time and the size of Syncthing's database. It starts only by hand and judges nothing: a crash of the app is a result, and a red job means that the measurement itself failed. Compare its numbers before and after a change to the folder read, the catalogue or the start.

- **On demand,** **Actions → Large folders → Run workflow:** `files` and `ram` are lists, and each pair gets `repeat` jobs, at most 12 in all. `download` is the number of 2 KiB files to download. The app's heap limit is 192 MiB with 2048 and with 4096 MiB; the API 36 image ignores the emulator's `-lowram`.
- **Folder:** `dev/large-folders/measure.py` makes it on a stock Syncthing on the host: photos in directories of 400, albums of 12, nested projects and notes in directories of 10. The names have a mean length of about 65 characters. Large files are sparse, so the index has all their blocks.
- **Phases:** start without a folder, the first exchange of the index, start with the index, one folder read in steps, a selection, a download, leaving the app, start with the downloaded files, a kill in the middle of a second download. A read is a list that came from Syncthing; a pass brings the folder up to date without one. The kill shows how many finished files had no row on disk, in the catalogue or among the added ones, and that the next run records those without fetching them. When the app crashes three times in one phase, the phase ends.
- **Database:** with `database` on, each number of `files` gets one job, and the app is not measured. It runs `TestDatabaseMaintenance` and `TestMaintenanceInterrupted` ([engine/README.md](../engine/README.md)) on the host, then `dev/large-folders-database.sh` runs the second one on the emulator with the same database.
- **Limits:** the build is the debug one, on two virtual processors of a shared runner. Compare its times only with each other.
- **Results:** each job's summary has the table. Its artifact, kept 30 days, has every reading in `result.json`.

Locally, `bash dev/large-folders.sh --files 10000` measures on a connected emulator.

## Resilience

`.github/workflows/resilience.yml` runs `dev/resilience.sh` ([verification.md](verification.md#resilience-suite)) on GitHub's hosted runners, one seed per job, on the images of the [instrumented jobs](#emulator): API 34 `aosp_atd` (4 KB pages, 2048 MiB, `-lowram`, deep idle enabled) and API 36 AOSP `default` (4 KB pages, 3072 MiB, deep idle enabled), with `fail-fast` off.

The workflow starts the disposable emulator with writable system partitions so it can install the static App Standby overlay in the vendor partition. If the first remount requires an initial reboot to enable overlayfs, the workflow confirms that boot before installing the overlay. It reads the ADB shell UID after requesting root and again after restoring the ordinary shell. Android loads the overlay on the suite's intentional reboot.

- **Nightly** at 01:43 UTC when `master` has changed since the last completed, not cancelled, scheduled run of this workflow: 3 seeds of 8 rounds on API 34 and API 36, plus one API 37 local-network AppOp and sync job and one API 36 private relay job. Nightly corpus entries run even if the default branch is unchanged. At most twelve traces are kept, one per API and failure signature. A failing trace may use a separate emulator step of up to 30 minutes to find a smaller replay. The full job is capped at 90 minutes.
  - **Measured:** successful eight-round samples on API 34 and API 36 took 16:33 to 22:54 in the emulator step and 21:39 to 28:31 per job. The step includes emulator startup, the overlay and device setup.
  - **Budget:** the image installation step tries a failed download up to three times and is capped at 6 minutes. Each emulator attempt has up to 5 minutes to boot and 35 minutes for the entire step. Every rounds run of 8 rounds, nightly or dispatched, has a 28-minute (1680 s) harness budget after setup so CI can recover its last attempted prefix if it stops before writing a verdict. A run that outlasts it before writing a verdict writes `budget.json` and fails, and the job summary says so. A scheduled run then gets one `BUDGET` verdict and signature wherever it stopped, which the reducer skips; a dispatched run reports the overrun only through `budget.json` and the summary. When the budget ends only the teardown after the verdict, the verdict decides the job and a warning says diagnostics may be missing. Dispatch `rounds=8` to check a change that adds work to a round against this budget. A boot retry and trace reduction have separate step limits within the job cap.
- **On demand,** **Actions → Resilience → Run workflow:** `seeds` parallel runs per API (1 to 20), `rounds` per run (1 to 30), `api` (`both`, `34` or `36`), and `seed` to replay one seed on each chosen API. Use `trace` to replay the JSON of a recorded failure. The `index`, `large`, `api37` and `relay` profiles each run one dedicated job. Scale and compatibility dispatches have a 60-minute job cap and a 35-minute emulator step cap. Seeded and trace dispatches allow 180 minutes per job and 150 per emulator step. Use `report-dry-run` to exercise the grouping and rendering from a fixture.
- **Seeds:** a new run's seed is the workflow run ID times 100 plus the job's number, shown in the job's name.
- **Results:** each job's summary shows its rounds with their times, the verdict, the replay command with the API of the run (`E2E_API=34 bash dev/resilience.sh --seed … --rounds …`) and the waits summary. Its artifact, kept 14 days, holds `.build/resilience/` (the seed, `scenario.json`, `trace.jsonl`, `waits.jsonl`, logcat, peer log, checkpoint snapshots and `verdict.json`) and any emulator boot diagnostics. The memory sampler waits for the device again after the intentional guest reboot and resumes writing to the same diagnostic file.
- **Nightly reports:** a serialized job on the default branch writes issues with the workflow token. It opens one issue per failure signature across APIs and seeds, then comments on that issue for later workflow runs. The run marker makes repeated delivery of the same run idempotent. The workflow retains bounded replay JSON in the `rc-v3-` Actions cache and keeps candidate evidence with the run's artifacts. It replaces the corpus only after a matched cache was restored or GitHub's cache listing confirmed there was no previous corpus. If cache restore or evidence collection fails, the reporter can still publish issues. Bump the cache prefix when the scenario version changes.
- **End of a saved case:** close the issue of a failure once its cause is fixed. The next nightly report drops the saved cases of a closed issue's signature; a case that still fails comes back from the run that shows it.
- **Boot failures:** the rule of the emulator jobs applies: diagnostics are kept, the run gets one more attempt, and the boot failure is reported as a warning.

The workflow is optional for merging. A red run is a defect to fix at its root cause, as `AGENTS.md` requires: replay its seed on demand.

## Exploratory

`.github/workflows/exploratory.yml` runs the [exploratory checks](verification.md#exploratory-checks) at 03:23 UTC when `master` has changed since the last completed scheduled run, and on demand. No pull request needs it.

- **Measured:** the race detector takes about 4 minutes, fuzzing 16 (5 for each of the three targets), and the walk about 30: 15 for all scenes, 10 for the walk itself, the rest for the build and the boot.
- **On demand,** **Actions → Exploratory → Run workflow:** `check` chooses one job, `fuzz-time` the minutes for each target and `walk-minutes` those of the walk. `seed` and `episode` repeat a finding of the walk.
- **Fuzz inputs:** inputs that reached new code stay in the `go-fuzz-v1-` Actions cache, so each night goes on from the last. A failing input is in the job's artifact, under `testdata/fuzz/`.
- **Nightly reports:** the reporter of [Resilience](#resilience) opens one issue per failure signature, with the replay command. A run can report several findings.

A red run is a defect to fix at its root cause. A race inside Syncthing goes to `KNOWN_RACES` in `dev/explore/findings.py` only after a look at what it can do.

## Landing page

`.github/workflows/pages.yml` publishes `site/` to GitHub Pages at <https://heyvasily.com/avoska-android/>, on a push to `master` that changes `site/` and by hand. The repository's Pages source is "GitHub Actions". The page has no build step; its pictures come from `docs/store/capture.sh` and `docs/store/render.py` ([docs/store](store/README.md)).

## Secrets and release signing

The Release workflow reads the signing secrets only in its signing job, which uses the protected `release` environment. The Google Play jobs use the same environment for its OIDC token and read no secret. Configure its protection in repository settings. `dev/lint-workflows.sh` enforces the part in the files. It reads the workflows as YAML with the pinned `yq`, so quoted keys, anchors and multiline expressions are seen as GitHub sees them, and looks for the word `secrets` in any case across each string containing `${{` and every job and step `if` condition. This includes occurrences inside string literals. A value or condition consisting solely of `secrets.GITHUB_TOKEN` or `secrets['GITHUB_TOKEN']` is exempt. A workflow that is not one readable YAML document, or zizmor output that cannot be read, is an error of its own; the other rules still run.

- A secret is used only inside a job that names its `environment` as a non-empty literal, in the string form or as `name:`; an expression could resolve to an empty name, and the job would then read repository secrets. Not in workflow-level `env` or any other workflow-level key.
- No job passes secrets to a called workflow, neither `secrets: inherit` nor a `secrets` mapping (a calling job cannot name an environment).
- A workflow that `pull_request`, `pull_request_target`, `pull_request_review`, `pull_request_review_comment` or `issue_comment` triggers, and every local workflow it calls, uses no secret and no `environment`, and calls no workflow from another repository.
- Second opinion: zizmor's auditor-level `secrets-outside-env` audit, with its configuration and ignore comments switched off (`--no-config --no-ignores`).

## Dependencies

- **Updates:** Dependabot, configured in `.github/dependabot.yml`.
- **Known vulnerabilities:** `.github/workflows/dependency-audit.yml` runs `dev/audit-deps.sh` every day and when a dependency manifest or bridge source file changes in a pull request or on `master`. OSV-Scanner checks `go.mod`, Gradle lockfiles and `gradle/verification-metadata.xml` against the OSV database. The audit also runs pinned `govulncheck` with the `noassets` build tag and the Go version from `engine/go.mod`. It fails on reachable vulnerabilities in Go modules or the standard library. Gradle dependencies are covered through the verification file, which every dependency change has to update. The audit is not part of `dev/check.sh`, because it needs the network and its result changes without any change in the repository. To accept an OSV-Scanner advisory, list it with a reason in `osv-scanner.toml` in the repository root. GitHub disables scheduled workflows in a public repository after 60 days without activity, and they have to be enabled again by hand.
- **Pull requests, second check:** the `dependency-review` job fails a pull request that adds a dependency with a known vulnerability of moderate or higher severity, in any scope. It sees only what GitHub reads from the repository itself: Go modules and Actions, not Gradle.
- **Protections that cannot be forgotten:** `dev/check-repo.sh` fails when `gradlew` exists without a pinned wrapper checksum (`distributionSha256Sum`), without Gradle dependency verification (`gradle/verification-metadata.xml`), without the `gradle` ecosystem in Dependabot, or outside the repository root. `dev/check-android.sh` builds with `--dependency-verification strict`, so `gradle.properties` cannot weaken verification. `dev/check-repo.sh` also fails when a `go.mod` exists without the `gomod` ecosystem in Dependabot.

## F-Droid scanner

`.github/workflows/fdroid-scanner.yml` runs each Wednesday at 05:37 UTC and can be started from **Actions → F-Droid scanner → Run workflow** once the workflow is on the default branch. It is advisory and does not run on pull requests or block merges.

The job installs fdroidserver 2.4.6 and its dependencies from the SHA-256-pinned PyPI distributions in `dev/fdroid-requirements.txt`. It prefers wheels and builds source-only releases with the pinned build dependencies in `dev/fdroid-build-requirements.txt`. Update the lock files and verify a clean install when updating the scanner.

The job refreshes the F-Droid scanner signatures and scans a disposable copy of the tracked source for suspect Gradle dependencies, unexpected repositories, and bundled binaries. Scanning source covers these checks without a Go/NDK build. The generated APK, compiled Syncthing bridge, and resolved dependencies are outside the scan's scope. The Release workflow runs the same script and requires it to pass.

Open the run's **Summary** and read **F-Droid source scan** for the findings and affected paths. The scanner removes the Gradle wrapper files from its temporary copy as part of normal operation. Review reported problems and warnings individually. A failed setup, signature refresh, or scan also has details in the step log.

## GitHub Releases

Set the literal `versionName` and increment the integer `versionCode` in
[`app/build.gradle.kts`](../app/build.gradle.kts). Add notes in
`docs/releases/vN.N.N.md`; Google Play shows them too, up to 500 characters
([Google Play](#google-play)). F-Droid reads those two Gradle fields from the tag,
builds independently, and signs with its own key. The Git tag encodes the version name.
The workflow checks the name against the tag and checks that the version code is positive.

Pushing a tag such as `v0.1.0` runs the Release workflow. It compares the unsigned APKs of two
clean builds, so the release APK is reproducible, and runs the repository, Android and F-Droid
source checks ([verification](verification.md#release-apk-and-app-bundle)). The App Bundle is built
and signed as the Android Gradle Plugin and Google design it and is not byte-identical across
build paths; the workflow checks that the APKs bundletool generates from the two bundles are
byte-identical. The signing job then signs
the APK with `apksigner` and the App Bundle with `jarsigner`, both with the release key, and
verifies both. The publish job attaches `avoska-vN.N.N.apk`, `avoska-vN.N.N.aab` and their
SHA-256 files to a GitHub Release. Its notes are the notes file of the tagged commit followed by
Changes: `dev/release-github-notes.sh` lists the title of every pull request merged since the
previous release tag, without the `Prepare release` ones.
Only the publish job has write access to repository contents.

The App Bundle is the Google Play upload. The release key is also the Play upload key, and Play
App Signing uses the same key, which the operator uploads with Play's PEPK tool when enrolling
the app, so the APKs Play delivers carry the same certificate as the GitHub APK. The `play` job uploads
the App Bundle of the GitHub Release to Google Play ([Google Play](#google-play)).

Avoska [v0.1.0](https://github.com/HeyVasily/avoska-android/releases/tag/v0.1.0)
is published with version code 3. The preceding
[manual dry run](https://github.com/HeyVasily/avoska-android/actions/runs/48254159761)
produced byte-identical unsigned APKs and a throwaway-key APK whose signature
and checksum were verified after download.

Once the workflow is available in Actions, open **Actions → Release → Run workflow**,
select a branch or tag, and keep **dry_run** enabled. The run signs the APK and the App Bundle
with a throwaway key and uploads both, with their checksums, as `avoska-release-dry-run` for
7 days. A manual publication requires a release tag and **dry_run** disabled.

### One-time operator setup

1. Generate the Android signing key on a trusted machine outside any checkout.
   Keep the base64 keystore, the password and the certificate SHA-256 in a secure backup for future updates.

   ```sh
   keytool -genkeypair -storetype PKCS12 -keystore avoska-release.p12 -alias avoska \
     -keyalg RSA -keysize 4096 -sigalg SHA256withRSA -validity 10000 -dname "CN=Avoska"
   keytool -exportcert -keystore avoska-release.p12 -alias avoska | sha256sum
   ```

2. In **Settings → Environments**, create `release`, restrict deployments to
   tags matching `v*`. Releases run without manual approval.
3. Add these environment secrets and the environment variable.

   | Name | Kind | Value |
   |---|---|---|
   | `RELEASE_KEYSTORE_BASE64` | secret | Base64 of `avoska-release.p12` on a single line (`base64 -w 0 avoska-release.p12` on Linux) |
   | `RELEASE_KEYSTORE_PASSWORD` | secret | Keystore password entered in keytool |
   | `RELEASE_KEY_ALIAS` | secret | `avoska` |
   | `RELEASE_KEY_PASSWORD` | secret | The keystore password: PKCS12 uses one password |
   | `RELEASE_CERT_SHA256` | variable | Certificate SHA-256 printed by `keytool -exportcert` above |

   The signing job accepts the signed APK and App Bundle only when every signature carries the certificate with this SHA-256.

## Google Play

Every release tag publishes the App Bundle of its GitHub Release to Google Play, in the `play`
job of `.github/workflows/release.yml`. The job runs after the GitHub Release is published, so a
Play failure leaves that release and its assets in place and fails the run; **Re-run failed
jobs** repeats only the Play upload. A re-run helps only while the edit was not committed: once
`edits:commit` reached Play, the version code is used and the re-run fails on the upload. Before
a re-run, read the track with a dry run (below) and re-run only when the version is not on it.

- **Authentication:** Workload Identity Federation, without any service account key. In the
  `release` environment, `google-github-actions/auth` exchanges the job's GitHub OIDC token
  (`id-token: write`, only in the two Play jobs) at the provider
  `projects/6946756009/locations/global/workloadIdentityPools/github/providers/github` of the
  Google Cloud project `heyvasily-studio` for a 30-minute access token of
  `avoska-publisher@heyvasily-studio.iam.gserviceaccount.com` with the `androidpublisher`
  scope. The provider accepts only tokens of the `release` environment of repositories of the
  account (`repository_owner_id`); the service account accepts only this repository's
  `release` environment (`attribute.repo_env` `1442402419:release`). In Play Console the service
  account has release rights for testing tracks and store presence on Avoska only. The action
  writes no credentials file.
- **Upload:** `dev/play-publish.sh` calls the Android Publisher API v3 with `curl`: it opens an
  edit, uploads the bundle, which the job downloads from the GitHub Release and checks against
  the SHA-256 the signing job computed, and requires Play's SHA-256 of the received bundle to
  match. It then sets the track's release to that version code with status `completed`, named
  after the version, with the `en-US` notes, and commits the edit. An edit left uncommitted
  after a failure is deleted. In some managed-publishing states Play rejects a commit without
  `changesNotSentForReview`; the job then fails, deletes the edit, and that version goes out
  from Play Console.
- **Release notes:** `dev/play-notes.py` takes `docs/releases/vN.N.N.md` without its title.
  Notes over 500 characters keep the leading items that fit and end with `Full notes:` and the
  GitHub Release link; the job fails when not even the first item fits. The job summary shows
  the text Play gets.
- **Track:** `PLAY_TRACK` at the top of the workflow, now `alpha` (closed testing). Play grants
  production access to this personal developer account after at least 12 testers stayed opted in
  to the closed test for 14 days in a row and the operator applied for it. Then set it to
  `production`, and give the service account release rights for production in Play Console.
  That is the only change.
- **Gate:** the job publishes only when the `release` environment variable `PLAY_PUBLISH` is
  `true`; otherwise it shows a notice that Google Play was skipped and passes.
- **Dry run:** **Actions → Release → Run workflow** on a release tag with **dry_run** enabled
  also runs `play-check`, in the `release` environment, since the provider accepts only that
  environment's tokens and the environment deploys only from tags. It authenticates, opens an
  edit, reads the track's releases into the job summary and deletes the edit, so it publishes
  nothing and works before `PLAY_PUBLISH` is set; the summary also shows the release notes Play
  would get. On a branch the job is skipped.

### App signing key

Google Play signs the APKs it delivers with our release key, so the
signatures match the GitHub Release and F-Droid. Hand the key to Play App Signing once, with the
first App Bundle, on a trusted machine with JDK 11 or newer and `curl`; no checkout is needed:

1. In Play Console, on the first release, open **App signing preferences → Provide a copy of
   your app signing key** and, in its step 2, download `encryption_public_key.pem`.
2. Download `dev/play-export-signing-key.sh` at a pinned master commit, check its SHA-256 and
   run it; take the commit and the script's SHA-256 from the repository you trust (for example
   the commit page on GitHub and `sha256sum` of the file there):

   ```sh
   commit=FULL_COMMIT_SHA
   curl -fsSL -o play-export-signing-key.sh \
     "https://raw.githubusercontent.com/HeyVasily/avoska-android/$commit/dev/play-export-signing-key.sh"
   echo "SCRIPT_SHA256  play-export-signing-key.sh" | shasum -a 256 -c
   bash play-export-signing-key.sh ~/Downloads/encryption_public_key.pem
   ```

   The script stops without a working Java 11 or newer, as on macOS without a JDK, where
   `/usr/bin/java` is a stub. It downloads Google's `pepk.jar` and checks its pinned SHA-256,
   prompts for the values of `RELEASE_KEYSTORE_BASE64` (paste, then an empty line),
   `RELEASE_KEYSTORE_PASSWORD`, `RELEASE_KEY_ALIAS` and `RELEASE_KEY_PASSWORD`, and stops unless
   the certificate's SHA-256 is `RELEASE_CERT_SHA256`. The keystore is decoded only in a private
   temporary directory, which is deleted on every exit. It writes `avoska-play-signing-key.zip`
   to the current directory.
3. Back in Play Console, in step 4, **Upload your encrypted private key**: select that file.
   Skip step 5, the optional new upload key: the Release workflow signs the App Bundle with the
   same key. Save.
4. In **App integrity → Play app signing**, check that the app signing key certificate and the
   upload key certificate both show the SHA-256 of the release certificate,
   `D9:3A:83:92:1E:15:53:93:DC:13:FE:6A:5F:56:A0:44:52:F0:4A:E1:07:19:3C:C0:1F:88:AC:A3:9F:06:8E:2E`,
   then delete the ZIP.
