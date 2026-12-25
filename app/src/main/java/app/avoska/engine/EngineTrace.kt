package app.avoska.engine


/**
 * Engine and transfer events, reported where they happen. The debug build records them for the
 * end-to-end test's state probe (`DebugHooks.engineTrace`); the release build passes [NONE].
 */
internal interface EngineTrace {
    /**
     * The engine evaluated its session inputs; [start] when they ask for a running session. Reported
     * before the engine acts on it, so a session's start always follows a report with [start].
     */
    fun session(visible: Boolean, offline: Boolean, holds: Int, start: Boolean) = Unit
    /** Syncthing started as [deviceId]. [apiAddress] reads its current REST listener. */
    fun started(deviceId: String, apiAddress: () -> String) = Unit
    fun stopped(apiAddress: String = "") = Unit
    fun transfer(state: TransferState) = Unit

    /** The running transfer checked its device connection and instructions, about once a second. */
    fun transferChecked() = Unit

    /**
     * Bringing a folder up to date began; its list was read, with [entries], unless the index had not
     * changed; it ended, also when it failed.
     */
    fun folderReadStarted() = Unit
    fun folderTreeRead(entries: Int) = Unit
    fun folderReadEnded() = Unit

    /** [bytes] of the catalogue or of its finished files were written, by a write that began at [startNanos]. */
    fun catalogueWritten(bytes: Long, startNanos: Long) = Unit

    /** One folder read: [moves] local copies moved by this read, [auto] files the next update fetches. */
    fun reconciled(folderId: String, moves: Int, pending: Int) = Unit
    /** The engine is about to pass these names to the native download bridge. */
    fun requested(names: List<String>) = Unit
    fun published(name: String, reused: Int, fetched: Int) = Unit
    fun removedAfterDeselect(name: String) = Unit
    fun jobStarted() = Unit
    fun jobStopped(reason: Int) = Unit
    fun jobEnded(result: TransferResult) = Unit
    /** An automatic run's worker started, for the background period or offer of [tier]. */
    fun workerStarted(tier: String) = Unit
    fun workerStopped(reason: Int) = Unit
    fun workerEnded(result: TransferResult) = Unit

    companion object {
        val NONE = object : EngineTrace {}
    }
}

/** [sessionOptions] for these inputs, reported to the trace before the caller acts on it. */
internal fun EngineTrace.decideSession(visible: Boolean, offline: Boolean, holds: Int, applied: String): String? =
    sessionOptions(visible, offline, holds, applied).also { session(visible, offline, holds, start = it != null) }
