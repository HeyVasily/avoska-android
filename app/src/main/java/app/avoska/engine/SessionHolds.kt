package app.avoska.engine

import kotlinx.coroutines.flow.MutableStateFlow

/**
 * The transfer runs that hold the Syncthing session and the session the first of them chose.
 * [decision] reads the levels and the network for a run's kind at the moment of each call; [found] what the last
 * probe heard.
 */
internal class SessionHolds(private val decision: (SyncKind?) -> Decision, private val found: () -> LocalFound? = { null }) {
    /** Guards the holds and the held session, and what callers change with them. */
    val lock = Any()
    val holds = MutableStateFlow(0)
    val held = MutableStateFlow<HeldSession?>(null)

    /**
     * Takes a hold for a run of [kind] in a pass of [mode]; the first hold picks the session, a
     * local-only one bound to the default network now, and to the subnets the probe heard a
     * computer on there. [taken] runs under [lock] once the hold counts, so the caller owns exactly
     * the holds it took.
     */
    fun take(kind: SyncKind, mode: SessionMode = SessionMode.INTERNET, taken: () -> Unit = {}) = synchronized(lock) {
        if (holds.value == 0) {
            held.value = if (mode == SessionMode.LOCAL) {
                val key = decision(kind).networkKey ?: ""
                HeldSession(kind, mode, key, found()?.takeIf { it.networkKey == key }?.subnets)
            } else {
                HeldSession(kind, mode)
            }
        }
        holds.value += 1
        taken()
    }

    /** Drops a hold the caller took; [then] runs under [lock] right after. Never below zero. */
    fun drop(then: () -> Unit = {}) = synchronized(lock) {
        if (holds.value > 0) {
            holds.value -= 1
            if (holds.value == 0) held.value = null
        }
        then()
    }

    /** The holds and the session they chose, at one moment. */
    fun current(): Pair<Int, HeldSession?> = synchronized(lock) { holds.value to held.value }

    fun gate(kind: SyncKind, offline: Boolean): TransferPause? =
        transferGate(kind, offline, held.value, decision(kind))
}
