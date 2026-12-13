package app.avoska.ui.files

import app.avoska.engine.ListSource
import app.avoska.engine.Listing
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

sealed interface FilesList {
    data object Removed : FilesList
    /** [groups] holds the same [entries] on the On device tab, by parent folder. */
    data class Rows(
        val entries: List<FileRow>,
        val selectHint: Boolean,
        val groups: List<OnDeviceGroup>? = null,
    ) : FilesList
    data object NothingKept : FilesList
    data object Empty : FilesList
    data object Offline : FilesList
    data object Unavailable : FilesList
    data class Getting(val device: String? = null) : FilesList
    data class NoPeer(val device: String?) : FilesList
}

internal val firstIndexWait = 30.seconds

internal fun filesList(
    tab: FilesTab,
    listSource: ListSource,
    configured: Boolean,
    listing: Listing?,
    rows: List<FileRow>?,
    connectedFor: Duration?,
    nothingChosen: Boolean,
    device: String? = null,
    withoutSharingDevice: Boolean = false,
): FilesList = when {
    listSource == ListSource.LIVE && !configured -> FilesList.Removed
    !rows.isNullOrEmpty() -> FilesList.Rows(rows, selectHint = nothingChosen)
    tab == FilesTab.ON_DEVICE && rows != null -> FilesList.NothingKept
    tab == FilesTab.ALL && listSource == ListSource.LIVE && withoutSharingDevice -> FilesList.NoPeer(null)
    listing == Listing.INDEXED -> FilesList.Empty
    listSource == ListSource.OFFLINE -> FilesList.Offline
    listSource == ListSource.FAILED -> FilesList.Unavailable
    listSource == ListSource.STARTING -> FilesList.Getting()
    connectedFor == null -> FilesList.NoPeer(device)
    connectedFor < firstIndexWait -> FilesList.Getting(device)
    listing == Listing.UNCONFIRMED -> FilesList.Empty
    else -> FilesList.Unavailable
}
