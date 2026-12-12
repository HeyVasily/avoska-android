package app.avoska.engine

/** What Syncthing said about a device's folder password; null while nothing is known. */
enum class PasswordCheck {
    WRONG, REQUIRED, NOT_ENCRYPTED,
}

/** An event from Syncthing's default subscription that bears on folder passwords. */
data class SyncthingEvent(val type: String, val device: String? = null, val text: String? = null)

/**
 * Folder password problems, read from Syncthing's events. A failed check is logged once as a
 * Failure event with a fixed text and no device; the device it concerns never confirms the
 * connection with ClusterConfigReceived. So a Failure marks every device that is connected
 * without a confirmation, and a confirmation clears that device's mark. A reconnect with the
 * same problem logs nothing new, so the mark outlives a disconnect.
 */
data class EncryptionWatch(
    val connected: Set<String> = emptySet(),
    val confirmed: Set<String> = emptySet(),
    val problems: Map<String, PasswordCheck> = emptyMap(),
) {
    fun reduce(events: List<SyncthingEvent>): EncryptionWatch = events.fold(this) { s, e -> s.on(e) }

    private fun on(e: SyncthingEvent): EncryptionWatch = when (e.type) {
        "DeviceConnected" -> e.device?.let { copy(connected = connected + it, confirmed = confirmed - it) } ?: this
        "DeviceDisconnected" -> e.device?.let { copy(connected = connected - it, confirmed = confirmed - it) } ?: this
        "ClusterConfigReceived" -> e.device?.let {
            copy(confirmed = confirmed + it, problems = problems - it)
        } ?: this
        "Failure" -> FAILURES[e.text]?.let { problem ->
            copy(problems = problems + (connected - confirmed).associateWith { problem })
        } ?: this
        else -> this
    }

    companion object {
        /** Event types the watch reads, besides the ones the refresh reads. */
        val TYPES = setOf("DeviceConnected", "DeviceDisconnected", "ClusterConfigReceived", "Failure")

        /**
         * Syncthing's texts (lib/model/model.go); engine/download_test.go pins the first two
         * against the embedded Syncthing.
         */
        val FAILURES = mapOf(
            "different encryption passwords used" to PasswordCheck.WRONG,
            "remote expects to exchange encrypted data, but is configured for plain data" to PasswordCheck.REQUIRED,
            "device is untrusted, but configured to receive plain data" to PasswordCheck.REQUIRED,
            "remote expects to exchange plain data, but local data is encrypted (folder-type receive-encrypted)" to
                PasswordCheck.NOT_ENCRYPTED,
        )
    }
}
