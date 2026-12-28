package app.avoska.engine

/**
 * Which computers answered in this session without having accepted the phone. A computer that does
 * not know the phone completes the handshake, sends a Hello without its name and closes, so its
 * connection ends before a cluster configuration (engine/device_approval_test.go). A computer that
 * says its name knows the phone: its close is not a refusal. The error text is not read, since it
 * differs by transport.
 */
data class ApprovalWatch(
    /** Closed before their cluster configuration, and have not sent one since. */
    val awaiting: Set<String> = emptySet(),
    /** Connected without a name, and no cluster configuration yet. */
    private val undecided: Set<String> = emptySet(),
    /** Sent a cluster configuration on their current connection. */
    private val confirmed: Set<String> = emptySet(),
) {
    fun reduce(events: List<SyncthingEvent>): ApprovalWatch = events.fold(this) { watch, event -> watch.on(event) }

    private fun on(event: SyncthingEvent): ApprovalWatch {
        val id = event.device ?: return this
        return when (event.type) {
            // Syncthing also reports each further connection of a connected computer.
            "DeviceConnected" -> if (id in confirmed || event.deviceName != null) copy(undecided = undecided - id) else copy(undecided = undecided + id)
            "ClusterConfigReceived" -> ApprovalWatch(awaiting - id, undecided - id, confirmed + id)
            "DeviceDisconnected" ->
                ApprovalWatch(if (id in undecided) awaiting + id else awaiting, undecided - id, confirmed - id)
            else -> this
        }
    }
}
