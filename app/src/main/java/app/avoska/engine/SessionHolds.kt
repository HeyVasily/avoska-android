package app.avoska.engine

import kotlinx.coroutines.flow.MutableStateFlow

/**
 * The transfer runs that hold the Syncthing session and the session the first of them chose.
 * [policy] reads the network setting's inputs for a kind of run at the moment of each decision.
 */
internal class SessionHolds(private val policy: (SyncKind) -> SyncPolicy) {
    /** Guards the holds and the held session, and what callers change with them. */
    val lock = Any()
    val holds = MutableStateFlow(0)
    val held = MutableStateFlow<HeldSession?>(null)

    /**
     * Takes a hold for a run of [kind]; the first hold picks the session from the policy now.
     * [taken] runs under [lock] once the hold counts, so the caller owns exactly the holds it took.
     */
    fun take(kind: SyncKind, taken: () -> Unit = {}) = synchronized(lock) {
        if (holds.value == 0) held.value = heldSession(kind, policy(kind))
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
        transferGate(kind, offline, held.value, policy(kind))
}
