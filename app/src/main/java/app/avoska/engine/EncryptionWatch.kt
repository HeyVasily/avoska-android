package app.avoska.engine

/** What Syncthing said about a device's folder password; null while nothing is known. */
enum class PasswordCheck {
    WRONG, REQUIRED, NOT_ENCRYPTED, POSSIBLE,
}

/** An event from Syncthing's default subscription that bears on folder passwords. */
data class SyncthingEvent(val type: String, val device: String? = null, val text: String? = null)

/**
 * A recognized Failure can follow a confirmation on the same connection. Failures without a
 * device identify the sole connected peer, or indicate a possible problem for each connected peer.
 * A mark outlives disconnects because Syncthing can suppress a duplicate failure.
 */
data class EncryptionWatch(
    val connected: Set<String> = emptySet(),
    val problems: Map<String, PasswordCheck> = emptyMap(),
) {
    fun reduce(events: List<SyncthingEvent>): EncryptionWatch = events.fold(this) { s, e -> s.on(e) }

    private fun on(e: SyncthingEvent): EncryptionWatch = when (e.type) {
        "DeviceConnected" -> e.device?.let { copy(connected = connected + it) } ?: this
        "DeviceDisconnected" -> e.device?.let { copy(connected = connected - it) } ?: this
        "ClusterConfigReceived" -> e.device?.let { copy(problems = problems - it) } ?: this
        "Failure" -> FAILURES[e.text]?.let { problem ->
            val peer = e.device ?: connected.singleOrNull()
            if (peer != null) copy(problems = problems + (peer to problem))
            else copy(problems = problems + (connected - problems.keys).associateWith { PasswordCheck.POSSIBLE })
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
