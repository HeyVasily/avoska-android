package app.avoska.engine

/** What computers ask of the user, as Syncthing holds it at the end of a run. */
internal data class OpenRequests(
    /** Computers the phone does not know that ask to connect. */
    val devices: List<PendingDevice> = emptyList(),
    /** Folders the phone's computers share and the phone does not have, except those the user removed. */
    val offers: List<FolderOffer> = emptyList(),
    /** The names of the phone's computers by ID. */
    val names: Map<String, String> = emptyMap(),
)

/**
 * The open requests among Syncthing's [pending] computers and [offers]. Syncthing keeps an entry
 * until it is answered or withdrawn, and for a moment after an answer: [config] tells what the phone has.
 */
internal fun openRequests(
    config: ConfigSnapshot,
    pending: List<PendingDevice>,
    offers: List<FolderOffer>,
    removedFolders: Set<String>,
): OpenRequests {
    val names = config.devices.associate { device -> device.id to device.name.ifEmpty { DeviceIds.short(device.id) } }
    val shared = config.folders.associate { it.id to it.deviceIds }
    return OpenRequests(
        devices = pending.filterNot { it.id in names },
        offers = offers.filter { offer ->
            offer.deviceId in names && offer.folderId !in removedFolders && offer.deviceId !in shared[offer.folderId].orEmpty()
        },
        names = names,
    )
}
