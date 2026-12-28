package app.avoska

import app.avoska.engine.DemoData
import app.avoska.engine.DemoFile
import app.avoska.engine.DemoState
import app.avoska.engine.FileKind
import app.avoska.engine.FileRef
import app.avoska.engine.GB
import app.avoska.engine.LocalCopy
import app.avoska.engine.MB
import app.avoska.engine.SharedFolder
import app.avoska.open.MimeTypes

/**
 * Demo content for the Google Play and landing page screenshots (docs/store/): one shared folder with files of
 * every kind, some on the phone, some not. The design scenes keep [DemoData].
 */
object StoreDemoData {
    const val FOLDER_ID = "my-files"
    const val FOLDER_LABEL = "My files"

    /** The file the store sync scene is downloading. */
    const val SYNCING = "Distributions/debian-13.2.0-amd64-netinst.iso"
    const val MENU_FILE = "Tickets/Train Berlin–Prague, 12 May.pdf"
    const val SEARCH = "lisbon"

    private const val DAY = 86_400_000L
    private const val NOW = 1_794_960_000_000L // 2026-11-17, as in DemoData

    private fun file(path: String, size: Long, daysAgo: Int, keep: Boolean, local: LocalCopy = LocalCopy.NONE) = DemoFile(
        ref = FileRef(FOLDER_ID, path),
        sizeBytes = size,
        modifiedMillis = NOW - daysAgo * DAY,
        // As the real engine's folder view decides it.
        kind = if (MimeTypes.isVideo(path)) FileKind.VIDEO else FileKind.DOCUMENT,
        keep = keep,
        local = local,
    )

    fun files(): List<DemoFile> {
        val on = LocalCopy.CURRENT
        return listOf(
            // First, so a sync starts with it.
            file(SYNCING, 790 * MB, daysAgo = 2, keep = true),
            file("Distributions/Fedora-Workstation-Live-43.iso", 2_400 * MB, daysAgo = 20, keep = false),
            file("Distributions/ubuntu-26.04-desktop-amd64.iso", 6_100 * MB, daysAgo = 35, keep = false),
            file("Tickets/Train Berlin–Prague, 12 May.pdf", 400_000, daysAgo = 4, keep = true, local = on),
            file("Tickets/Flight Lisbon–Porto, 3 June.pdf", 300_000, daysAgo = 6, keep = true, local = on),
            file("Tickets/Boarding pass LIS-OPO.pdf", 200_000, daysAgo = 6, keep = true, local = on),
            file("Tickets/Concert, row 12 seat 7.pdf", 500_000, daysAgo = 9, keep = true, local = on),
            file("Books/Lisbon city guide.pdf", 38 * MB, daysAgo = 12, keep = true, local = on),
            file("Books/Moby Dick.epub", 1_200_000, daysAgo = 200, keep = true, local = on),
            file("Books/Pride and Prejudice.epub", 800_000, daysAgo = 210, keep = true, local = on),
            file("Books/War and Peace.epub", 2_400_000, daysAgo = 220, keep = true, local = on),
            file("Books/Atlas of remote islands.pdf", 48 * MB, daysAgo = 90, keep = true),
            file("Apps/Avoska.apk", 112 * MB, daysAgo = 1, keep = true, local = on),
            file("Apps/Home budget 1.8.apk", 24 * MB, daysAgo = 30, keep = true, local = on),
            file("Apps/Offline maps 14.1.apk", 118 * MB, daysAgo = 16, keep = true, local = on),
            file("Movies/Holiday in Lisbon 2025.mp4", 3_400 * MB, daysAgo = 60, keep = true, local = on),
            file("Movies/School play, full cut.mkv", 2_200 * MB, daysAgo = 3, keep = true),
            file("Movies/Wedding film.mkv", 4_600 * MB, daysAgo = 400, keep = false),
            file("Conferences/Keynote 2026.mp4", 1_100 * MB, daysAgo = 25, keep = true, local = on),
            file("Conferences/Compose deep dive.mp4", 850 * MB, daysAgo = 24, keep = false),
            file("Conferences/Sync protocols talk.webm", 420 * MB, daysAgo = 23, keep = true, local = LocalCopy.OUTDATED),
            file("Podcasts/Episode 112, Local-first software.mp3", 68 * MB, daysAgo = 21, keep = true, local = on),
            file("Podcasts/Episode 113, Home servers.mp3", 72 * MB, daysAgo = 14, keep = true, local = on),
            file("Podcasts/Episode 114, Backups that work.mp3", 64 * MB, daysAgo = 7, keep = true),
        )
    }

    /** [DemoData.initialState], connected, with the store folder in place of the design folders. */
    fun initialState(): DemoState {
        val base = DemoData.initialState()
        val devices = base.devices.map { it.id }
        return base.copy(
            files = files().associateBy { it.ref },
            folders = listOf(
                SharedFolder(
                    FOLDER_ID, FOLDER_LABEL, deviceCount = devices.size, deviceIds = devices,
                    syncedAtMillis = System.currentTimeMillis() - 25 * 60_000L,
                ),
            ),
            freeBytes = 64 * GB,
            // Connected from the start, so a scene can start a sync at once.
            connecting = false,
        )
    }
}
