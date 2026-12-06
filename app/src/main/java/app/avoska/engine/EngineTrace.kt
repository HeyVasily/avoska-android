package app.avoska.engine

/**
 * Engine and transfer events, reported where they happen. The debug build records them for the
 * end-to-end test's state probe (`DebugHooks.engineTrace`); the release build passes [NONE].
 */
internal interface EngineTrace {
    fun visibility(visible: Boolean) = Unit
    fun offline(offline: Boolean) = Unit
    fun started() = Unit
    fun stopped() = Unit
    fun transfer(state: TransferState) = Unit

    /** One folder read: [moves] local copies moved by this read, [auto] files the next update fetches. */
    fun reconciled(folderId: String, moves: Int, auto: Int) = Unit
    fun published(name: String, reused: Int, fetched: Int) = Unit
    fun removedAfterDeselect(name: String) = Unit
    fun jobStarted() = Unit
    fun jobStopped(reason: Int) = Unit
    fun jobEnded(result: TransferResult) = Unit

    companion object {
        val NONE = object : EngineTrace {}
    }
}
