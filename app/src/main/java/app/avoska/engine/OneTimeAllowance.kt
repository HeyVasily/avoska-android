package app.avoska.engine

import app.avoska.transfer.NetworkState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * What goes beyond the levels once, never saved: the user's permission for the Sync that runs
 * next, and the changes that open pairing and first-run wait screens allow while Avoska is on
 * screen. Only the app's own work gets them, never an automatic run.
 */
internal class OneTimeAllowance(levels: SyncLevels) {
    data class State(
        val user: Override? = null,
        val holds: Int = 0,
        val visible: Boolean = false,
        val syncRunning: Boolean = false,
        val levels: SyncLevels,
    )

    private val mutable = MutableStateFlow(State(levels = levels))
    /** Changes whenever [override] may answer differently. */
    val state: StateFlow<State> = mutable.asStateFlow()
    private val ids = AtomicLong()

    /** Allows [classes] once on the network [networkKey]; empty classes or no network end the permission. */
    fun allow(classes: Set<TransferClass>, networkKey: String?) {
        val next = if (classes.isEmpty() || networkKey == null) null else Override(classes, networkKey, ids.incrementAndGet())
        mutable.update { it.copy(user = next) }
    }

    /** The transfers are now in [state]: the permission ends when a Sync ends, not when it pauses. */
    fun transfer(state: TransferState) {
        val running = state.request?.kind == SyncKind.SYNC && state.phase != TransferPhase.IDLE
        mutable.update { it.copy(syncRunning = running, user = it.user.takeUnless { _ -> it.syncRunning && !running }) }
    }

    /** The default network is now [key]: a permission for another one ends. */
    fun network(key: String?) = mutable.update { it.copy(user = it.user?.takeIf { u -> u.networkKey == key }) }

    /** The levels are now [levels]: a change ends the permission. */
    fun levels(levels: SyncLevels) = mutable.update {
        it.copy(levels = levels, user = it.user.takeIf { _ -> it.levels == levels })
    }

    /** Avoska is on screen, or no longer: a screen's hold counts only while it is. */
    fun visible(visible: Boolean) = mutable.update { it.copy(visible = visible) }

    /** Holds changes on the current network until the returned release, which works once. */
    fun hold(): () -> Unit {
        mutable.update { it.copy(holds = it.holds + 1) }
        val released = AtomicBoolean()
        return { if (released.compareAndSet(false, true)) mutable.update { it.copy(holds = it.holds - 1) } }
    }

    /**
     * The permission for a run of [kind] (null: the visible app's session) on [network]: the
     * user's, else changes while a screen holds them, Avoska is on screen and the phone is not
     * roaming. Roaming always asks first, as pull to refresh does.
     */
    fun override(kind: SyncKind?, network: NetworkState?): Override? {
        if (kind == SyncKind.UPDATE || network == null) return null
        val s = state.value
        return s.user ?: Override(setOf(TransferClass.CHANGES), network.key, 0)
            .takeIf { s.holds > 0 && s.visible && network.level() != NetworkLevel.EVERYWHERE }
    }
}
