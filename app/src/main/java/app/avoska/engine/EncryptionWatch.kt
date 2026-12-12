package app.avoska.engine

/** What Syncthing said about a device's folder password; null while nothing is known. */
enum class PasswordCheck {
    /** Saved; the device has not confirmed it yet. */
    CHECKING,

    /** The device exchanged its folder list with the password in place. */
    ACCEPTED,

    /** The device holds the folder encrypted with another password. */
    WRONG,

    /** The device holds encrypted data, and this phone has no password for it. */
    REQUIRED,

    /** A password is set, but the device holds plain data. */
    NOT_ENCRYPTED,
    ;

    companion object {
        /** Results the user has to act on. */
        val PROBLEMS = setOf(WRONG, REQUIRED, NOT_ENCRYPTED)
    }
}

/** An event from Syncthing's default subscription that bears on folder passwords. */
data class SyncthingEvent(val type: String, val device: String? = null, val text: String? = null, val id: Long = 0)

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
    val submissions: Map<String, Submission> = emptyMap(),
) {
    data class Submission(val afterEvent: Long, val result: PasswordCheck? = null)

    fun reduce(events: List<SyncthingEvent>): EncryptionWatch = events.fold(this) { s, e -> s.on(e) }

    private fun on(e: SyncthingEvent): EncryptionWatch = when (e.type) {
        "DeviceConnected" -> e.device?.let { copy(connected = connected + it, confirmed = confirmed - it) } ?: this
        "DeviceDisconnected" -> e.device?.let { copy(connected = connected - it, confirmed = confirmed - it) } ?: this
        "ClusterConfigReceived" -> e.device?.let { device ->
            report(device, e.id, PasswordCheck.ACCEPTED)
        } ?: this
        "Failure" -> FAILURES[e.text]?.let { problem ->
            (connected - confirmed).fold(this) { watch, device ->
                watch.report(device, e.id, problem)
            }
        } ?: this
        else -> this
    }

    private fun report(device: String, eventId: Long, result: PasswordCheck): EncryptionWatch {
        val submission = submissions[device]
        if (submission != null && eventId <= submission.afterEvent) return this
        val checks = if (submission != null && submission.result == null) {
            submissions + (device to submission.copy(result = result))
        } else submissions
        return if (result == PasswordCheck.ACCEPTED) {
            copy(confirmed = confirmed + device, problems = problems - device, submissions = checks)
        } else {
            copy(problems = problems + (device to result), submissions = checks)
        }
    }

    fun beginPasswordCheck(deviceId: String, afterEvent: Long) = copy(
        confirmed = confirmed - deviceId,
        problems = problems - deviceId,
        submissions = submissions + (deviceId to Submission(afterEvent)),
    )

    /** Retain the answer even if the device disconnects before the config write returns. */
    fun submissionResult(deviceId: String): PasswordCheck? =
        submissions[deviceId]?.let { it.result ?: PasswordCheck.CHECKING } ?: check(deviceId, usesPassword = true)

    /** What to show for [deviceId]; [usesPassword] when a folder shared with it has one. */
    fun check(deviceId: String, usesPassword: Boolean): PasswordCheck? = problems[deviceId] ?: when {
        submissions[deviceId]?.let { it.result == null } == true -> PasswordCheck.CHECKING
        usesPassword && deviceId in confirmed -> PasswordCheck.ACCEPTED
        else -> null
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
