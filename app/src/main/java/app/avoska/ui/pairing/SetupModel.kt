package app.avoska.ui.pairing

import app.avoska.Setup
import app.avoska.engine.Connection
import app.avoska.engine.DeviceIds
import app.avoska.engine.EngineStatus
import app.avoska.engine.FolderOffer
import app.avoska.engine.ListSource
import app.avoska.engine.NetworkWait
import app.avoska.engine.askedBecause

// The setup of several computers on Your computers: what follows from the engine's state and the
// saved Setup. Pure functions; SetupViewModel acts on them.

/** The configured computers that share a folder with the phone. */
internal fun EngineStatus.sharingComputers(): Set<String> = folders.flatMapTo(mutableSetOf()) { it.deviceIds }

/**
 * Whether the computer [id] is set up: it shares a folder, and it has connected since a restore
 * that added it. For a computer added by hand a share exists only because it accepted the phone.
 */
internal fun EngineStatus.isReady(id: String, setup: Setup?): Boolean =
    id in sharingComputers() && id !in setup?.unseen.orEmpty()

/** The configured computers of [setup] that are not ready yet: what Finish setup counts. */
internal fun EngineStatus.notReady(setup: Setup?): Set<String> =
    devices.map { it.id }.filterTo(mutableSetOf()) { it in setup?.computers.orEmpty() && !isReady(it, setup) }

/** Syncthing's own configuration, not the startup cache. */
internal val EngineStatus.configurationRead: Boolean get() = listSource == ListSource.LIVE || offersRead

/** How long a computer with nothing left to add stays in the setup: folders shared one after another are one setup. */
internal const val SETUP_END_MILLIS = 60_000L

/**
 * [setup] after [status] at [now], by the wall clock. A computer leaves it once removed
 * ([configuredBefore]: seen in the live configuration since the app started, so one that a restore
 * is about to add stays) and, off Your computers ([onScreen]), [SETUP_END_MILLIS] after it became
 * ready with no offer left to accept by itself. A new offer within that time starts it again; one
 * found after it, as when the app was closed meanwhile, does not. A clock set back ends it too.
 */
internal fun prunedSetup(
    setup: Setup,
    status: EngineStatus,
    configuredBefore: Set<String>,
    onScreen: Boolean,
    now: Long,
    accepts: AcceptMemory = AcceptMemory(),
): Setup {
    val connected = status.devices.filter { it.connected }.map { it.id }.toSet()
    val seen = setup.copy(unseen = setup.unseen - connected)
    val configured = status.devices.map { it.id }.toSet()
    val waiting = status.offerPlan(seen, accepts).automatic.map { it.deviceId }.toSet()
    fun over(at: Long) = now - at !in 0 until SETUP_END_MILLIS
    val doneAt = if (onScreen) emptyMap() else seen.computers.mapNotNull { id ->
        // Until the offers are read, only a time saved before counts.
        val at = seen.doneAt[id] ?: now.takeIf { status.offersRead }
        at?.takeIf { status.isReady(id, seen) && (over(it) || id !in waiting) }?.let { id to it }
    }.toMap()
    return seen.copy(doneAt = doneAt).without(seen.computers.filterTo(mutableSetOf()) { id ->
        (status.configurationRead && id in configuredBefore && id !in configured) ||
            doneAt[id]?.let(::over) == true
    })
}

/** The setup's own memory of its accepts, which a restart of the app forgets. */
data class AcceptMemory(
    val accepting: FolderOffer? = null,
    /** Automatic accepts that failed; each waits for Try again. */
    val failed: Set<FolderOffer> = emptySet(),
    /** Offers the engine found changed: how often, and the offer read they were refused at. */
    val refused: Map<FolderOffer, Refusal> = emptyMap(),
) {
    data class Refusal(val times: Int, val offerRefresh: Long)
}

/** After so many refusals in a row an offer is asked: the engine sees something this screen does not. */
internal const val REFUSALS_BEFORE_ASKING = 5

/** The pending offers by what happens to them. */
internal data class OfferPlan(
    /** Accepted by themselves, or waiting for their computer to connect again. */
    val automatic: List<FolderOffer> = emptyList(),
    val failed: List<FolderOffer> = emptyList(),
    val asked: List<FolderOffer> = emptyList(),
    /** Why each asked offer is asked, for the log. */
    val reasons: Map<FolderOffer, String> = emptyMap(),
)

/**
 * Sorts the pending offers by the rule for accepting without a question. Only offers of computers
 * in [setup] qualify; the engine checks the rest again on Syncthing's own state ([app.avoska.engine.automaticAcceptAllowed]).
 */
internal fun EngineStatus.offerPlan(setup: Setup?, memory: AcceptMemory): OfferPlan {
    val configured = folders.associateBy { it.id }
    val new = mutableSetOf<String>()
    fun reason(offer: FolderOffer): String? {
        val device = devices.firstOrNull { it.id == offer.deviceId }
        return when {
            offer.deviceId !in setup?.computers.orEmpty() -> "the computer is not being set up"
            device == null -> "the computer is not configured"
            (memory.refused[offer]?.times ?: 0) >= REFUSALS_BEFORE_ASKING -> "the engine refused it"
            else -> {
                // A folder about to be accepted from another computer counts as one nobody uses yet.
                val inUse = configured[offer.folderId]?.inUse ?: false.takeIf { offer.folderId in new }
                askedBecause(offer, device.untrusted, removedFolders, inUse, folders.size + new.size)
                    .also { if (it == null && inUse == null) new += offer.folderId }
            }
        }
    }
    val pending = pendingOffers.filterNot { offer -> configured[offer.folderId]?.deviceIds.orEmpty().contains(offer.deviceId) }
    val reasons = pending.mapNotNull { offer -> reason(offer)?.let { offer to it } }.toMap()
    val (failed, automatic) = pending.filterNot { it in reasons }.partition { it in memory.failed }
    return OfferPlan(automatic, failed, pending.filter { it in reasons }, reasons)
}

/** The offer to accept now, if any: of a connected computer, the least refused first. */
internal fun EngineStatus.nextAccept(setup: Setup?, memory: AcceptMemory): FolderOffer? {
    if (listSource != ListSource.LIVE || memory.accepting != null) return null
    val connected = devices.filter { it.connected }.map { it.id }.toSet()
    return offerPlan(setup, memory).automatic
        .filter { it.deviceId in connected && (memory.refused[it]?.offerRefresh ?: -1) < offerRefresh }
        .minByOrNull { memory.refused[it]?.times ?: 0 }
}

/** A computer being saved, or whose save failed. */
internal data class Save(val id: String, val untrusted: Boolean = false, val failed: Boolean = false)

/** [NOT_FOUND]: still looked for, [SEARCH_MILLIS] after the search began. */
internal enum class ComputerState { ADDING, NOT_SAVED, CONNECTING, NOT_CONNECTED, NO_NETWORK, LOOKING, NOT_FOUND, AWAITING_APPROVAL, CONNECTED, READY }

/** How long a computer is looked for before Your computers says what to check on it; one that is on answers within half a minute. */
internal const val SEARCH_MILLIS = 60_000L

/** [name]: null until the computer said it. [folders]: how many it shares. */
internal data class ComputerRow(val id: String, val name: String?, val state: ComputerState, val folders: Int = 0) {
    /** A computer that shares a folder is removed in Settings, after a question. */
    val canRemove: Boolean get() = folders == 0
}

/** [notFound]: the computers whose search took [SEARCH_MILLIS]. */
internal fun computerRows(status: EngineStatus, setup: Setup?, saves: List<Save>, notFound: Set<String> = emptySet()): List<ComputerRow> {
    val configured = status.devices.map { device ->
        val state = when {
            status.isReady(device.id, setup) -> ComputerState.READY
            device.connected -> ComputerState.CONNECTED
            device.awaitingApproval -> ComputerState.AWAITING_APPROVAL
            status.changesWait == NetworkWait.NO_NETWORK && status.connection != Connection.Disabled -> ComputerState.NO_NETWORK
            status.connection == Connection.Connecting -> ComputerState.CONNECTING
            status.connection == Connection.Disabled || status.connection is Connection.Failed -> ComputerState.NOT_CONNECTED
            device.id in notFound -> ComputerState.NOT_FOUND
            else -> ComputerState.LOOKING
        }
        ComputerRow(device.id, device.name, state, status.folders.count { device.id in it.deviceIds })
    }
    val saving = saves.filter { save -> status.devices.none { it.id == save.id } }
        .map { ComputerRow(it.id, null, if (it.failed) ComputerState.NOT_SAVED else ComputerState.ADDING) }
    // The engine adds a restored computer once Syncthing runs.
    val restoring = (setup?.unseen.orEmpty() - (configured + saving).map { it.id }.toSet()).map { ComputerRow(it, null, ComputerState.ADDING) }
    return configured + saving + restoring
}

/** A folder on the phone, one being added, or one whose accept [failed]. */
internal data class FolderRow(
    val id: String,
    val label: String,
    /** The computers that share it. */
    val computers: List<String>,
    val adding: Boolean = false,
    val failed: FolderOffer? = null,
    val canRemove: Boolean = false,
)

internal fun folderRows(status: EngineStatus, plan: OfferPlan): List<FolderRow> {
    fun name(id: String) = status.devices.firstOrNull { it.id == id }?.name ?: id.substringBefore('-')
    val connected = status.devices.filter { it.connected }.map { it.id }.toSet()
    val folders = status.folders.map { FolderRow(it.id, it.label, it.deviceIds.map(::name), canRemove = !it.inUse) }
    val ids = status.folders.map { it.id }.toSet()
    val adding = plan.automatic.filter { it.folderId !in ids && it.deviceId in connected }.groupBy { it.folderId }
        .map { (id, offers) -> FolderRow(id, offers.first().label, offers.map { name(it.deviceId) }, adding = true) }
    val failed = plan.failed.map { FolderRow(it.folderId, it.label, listOf(name(it.deviceId)), failed = it) }
    return folders + adding + failed
}

/** Whether Files opens without a tap: the phone's only computer is ready and nothing of it is left to answer. */
internal fun EngineStatus.opensFilesByItself(setup: Setup?, saves: List<Save>, memory: AcceptMemory): Boolean {
    val only = devices.singleOrNull()?.id ?: return false
    return offersRead && only in setup?.computers.orEmpty() && isReady(only, setup) && saves.isEmpty() && memory.accepting == null &&
        pendingOffers.none { offer -> folders.none { it.id == offer.folderId && only in it.deviceIds } }
}

/** More new IDs than this in one text are a mistake, not a set of computers. */
internal const val PASTE_LIMIT = 20

/** What one Paste adds and what it leaves out. */
internal data class Paste(
    val add: List<String> = emptyList(),
    val duplicates: Int = 0,
    val alreadyAdded: Int = 0,
    val ownId: Boolean = false,
    /** The start of each mistyped ID. */
    val typos: List<String> = emptyList(),
    /** Set when there are more than [PASTE_LIMIT] new IDs: none is added. */
    val tooMany: Int? = null,
) {
    val foundNothing: Boolean get() = this == Paste()
}

/** [known]: the computers configured or being saved. */
internal fun classifyPaste(scan: DeviceIds.Scan, ownId: String, known: Set<String>): Paste {
    val distinct = scan.ids.distinct()
    val new = distinct.filter { it != ownId && it !in known }
    val tooMany = new.size.takeIf { it > PASTE_LIMIT }
    return Paste(
        add = if (tooMany == null) new else emptyList(),
        duplicates = scan.ids.size - distinct.size,
        alreadyAdded = distinct.count { it != ownId && it in known },
        ownId = ownId in distinct,
        typos = scan.typos.distinct(),
        tooMany = tooMany,
    )
}

/** What the scanner's camera read in a frame with a QR code. */
internal sealed interface ScannedCode {
    data class Id(val id: String) : ScannedCode
    data object Other : ScannedCode
}

internal enum class ScanNote { ALREADY_ADDED, OWN_ID, NOT_AN_ID }

/** One opening of the scanner: the last code it saw, so that a code held in view is read once. */
internal data class ScanSession(private val last: ScannedCode? = null, private val lastMillis: Long = 0) {
    /** [add] is a new computer to save, [note] what to say about a code that is none. */
    data class Step(val session: ScanSession, val add: String? = null, val note: ScanNote? = null, val id: String? = null)

    /** [known]: the computers configured or being saved. */
    fun on(code: ScannedCode, nowMillis: Long, ownId: String, known: Set<String>): Step {
        val next = ScanSession(code, nowMillis)
        if (code == last && nowMillis - lastMillis < REPEAT_MILLIS) return Step(next)
        return when (code) {
            ScannedCode.Other -> Step(next, note = ScanNote.NOT_AN_ID)
            is ScannedCode.Id -> when (code.id) {
                ownId -> Step(next, note = ScanNote.OWN_ID, id = code.id)
                in known -> Step(next, note = ScanNote.ALREADY_ADDED, id = code.id)
                else -> Step(next, add = code.id, id = code.id)
            }
        }
    }

    private companion object {
        const val REPEAT_MILLIS = 2_000L
    }
}
