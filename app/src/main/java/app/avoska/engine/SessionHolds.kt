package app.avoska.engine

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update

/**
 * The transfer runs that hold the Syncthing session, the session the first of them chose, and
 * changes of the paired devices, which never happen inside a local-only session. [policy] reads
 * the network setting's inputs at the moment of each decision.
 */
internal class SessionHolds(private val policy: () -> SyncPolicy, private val wake: () -> Unit) {
    /** Guards the holds, the held session and pending device changes, and what callers change with them. */
    val lock = Any()
    val holds = MutableStateFlow(0)
    val held = MutableStateFlow<HeldSession?>(null)
    private val deviceChanges = MutableStateFlow(0)

    /**
     * Takes a hold for a run of [kind]. The first hold picks the session from the policy now; a
     * local-only one waits while a device change is pending.
     */
    suspend fun take(kind: SyncKind) {
        while (true) {
            synchronized(lock) {
                val session = if (holds.value == 0) heldSession(kind, policy()) else null
                if (session?.localOnly != true || deviceChanges.value == 0) {
                    if (session != null) held.value = session
                    holds.update { it + 1 }
                    return
                }
            }
            deviceChanges.first { it == 0 }
        }
    }

    /** Drops a hold; [then] runs under [lock] right after. */
    fun drop(then: () -> Unit = {}) = synchronized(lock) {
        holds.update { it - 1 }
        if (holds.value == 0) held.value = null
        then()
    }

    fun gate(kind: SyncKind, offline: Boolean): TransferPause? =
        transferGate(kind, offline, held.value, policy(), deviceChanges.value > 0)

    /**
     * Runs [change], which adds or removes paired devices, outside any local-only session: a
     * local-only run ends with a network pause, and [change] runs once [normalSession] reports
     * that the session runs without local-only mode, or that none runs. No local-only session
     * starts until [change] returns.
     */
    suspend fun <T> changeDevices(normalSession: Flow<Boolean>, change: suspend () -> T): T {
        synchronized(lock) { deviceChanges.update { it + 1 } }
        try {
            wake()
            combine(held, normalSession) { session, normal -> session?.localOnly != true && normal }.first { it }
            return change()
        } finally {
            deviceChanges.update { it - 1 }
        }
    }
}
