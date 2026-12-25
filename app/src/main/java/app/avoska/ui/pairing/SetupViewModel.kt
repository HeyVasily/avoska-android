package app.avoska.ui.pairing

import android.os.SystemClock
import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.avoska.AppSettings
import app.avoska.R
import app.avoska.Setup
import app.avoska.diagnostics.DiagnosticLog
import app.avoska.diagnostics.DiagnosticText
import app.avoska.engine.AddDeviceResult
import app.avoska.engine.AutomaticFolderAcceptResult
import app.avoska.engine.Connection
import app.avoska.engine.DeviceIds
import app.avoska.engine.EngineStatus
import app.avoska.engine.FolderOffer
import app.avoska.engine.SyncEngine
import app.avoska.ui.UiLog
import app.avoska.ui.files.OfferItem
import app.avoska.ui.files.offerItems
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** What the scanner says under the preview. */
internal sealed interface ScanMessage {
    data class Added(val id: String) : ScanMessage
    data class NotSaved(val id: String) : ScanMessage
    data class AlreadyAdded(val id: String) : ScanMessage
    data object OwnId : ScanMessage
    data object NotAnId : ScanMessage
}

/** The scanner, while [open]. [saved]: the computers this opening added. */
internal data class ScanState(
    val open: Boolean = false,
    val session: ScanSession = ScanSession(),
    val ids: Set<String> = emptySet(),
    val saved: Set<String> = emptySet(),
    val message: ScanMessage? = null,
)

/** The computers one Paste, one Nearby Add or one opening of the scanner added, for Undo. */
internal data class AddedBatch(val ids: Set<String>, val saved: Set<String> = emptySet())

internal data class SetupUiState(
    val computers: List<ComputerRow> = emptyList(),
    val folders: List<FolderRow> = emptyList(),
    /** Offers that need an answer. */
    val asked: List<OfferItem> = emptyList(),
    val phoneName: String = "",
    val phoneId: String = "",
    val nearby: List<String> = emptyList(),
    val paste: Paste? = null,
    /** Set once every save of the batch ended and one succeeded. */
    val undo: AddedBatch? = null,
    val scan: ScanState = ScanState(),
    val accepting: Boolean = false,
    /** The last manual accept failed. */
    val acceptFailed: FolderOffer? = null,
    @get:StringRes val removeFailed: Int? = null,
    /** The computers know this phone's ID from before a restore, so they need no approval. */
    val keptId: Boolean = false,
    /** Files opens without a tap once this has held for a second. */
    val opensFiles: Boolean = false,
) {
    val ready: Int get() = computers.count { it.state == ComputerState.READY }
    val hasFolder: Boolean get() = folders.any { !it.adding && it.failed == null }
}

/**
 * The setup of computers, for the whole navigation: what Your computers shows and does, and the
 * accepts that go on while the user is in Files. The saved part is [Setup]; the rest here is
 * forgotten with the process, after which the screen shows what Syncthing holds.
 */
internal class SetupViewModel(
    private val engine: SyncEngine,
    private val settings: AppSettings,
    private val elapsedMillis: () -> Long = SystemClock::elapsedRealtime,
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val searchMillis: Long = SEARCH_MILLIS,
) : ViewModel() {
    private data class Memory(
        val saves: List<Save> = emptyList(),
        val accepts: AcceptMemory = AcceptMemory(),
        val nearby: List<String> = emptyList(),
        val paste: Paste? = null,
        val batch: AddedBatch? = null,
        val scan: ScanState = ScanState(),
        val acceptFailed: FolderOffer? = null,
        @get:StringRes val removeFailed: Int? = null,
        /** The computers looked for as long as [SEARCH_MILLIS]; the search goes on. */
        val notFound: Set<String> = emptySet(),
    )

    private val memory = MutableStateFlow(Memory())
    /** What the accepts of this run came to: Files and the folder list ask by it too. */
    val accepts: StateFlow<AcceptMemory> = memory.map { it.accepts }.stateIn(viewModelScope, SharingStarted.Eagerly, AcceptMemory())
    private val setup = settings.preferences.map { it.setup }.distinctUntilChanged()
    private val saveJobs = mutableMapOf<String, Job>()

    /** The minute of each computer that is looked for. */
    private val searches = mutableMapOf<String, Job>()

    /** The computers seen in Syncthing's own configuration since the app started. */
    private val configuredBefore = mutableSetOf<String>()

    val uiState: StateFlow<SetupUiState> = combine(engine.status, setup, memory, ::stateFor)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), current())

    init {
        viewModelScope.launch { combine(engine.status, setup, ::timeSearches).collect() }
        viewModelScope.launch {
            engine.status.collect { status ->
                if (status.configurationRead) configuredBefore += status.devices.map { it.id }
                memory.update { m ->
                    m.copy(
                        // Added in another way after its save failed here.
                        saves = m.saves.filterNot { save -> save.failed && status.devices.any { it.id == save.id } },
                        nearby = m.nearby.filterNot { id -> status.devices.any { it.id == id } },
                        accepts = if (!status.offersRead) m.accepts else m.accepts.copy(
                            failed = m.accepts.failed.filterTo(mutableSetOf()) { it in status.pendingOffers },
                            refused = m.accepts.refused.filterKeys { it in status.pendingOffers },
                        ),
                        acceptFailed = m.acceptFailed.takeIf { !status.offersRead || it in status.pendingOffers },
                    )
                }
            }
        }
    }

    /** Starts the minute of each computer now looked for and ends it for the others: found, removed, or without a network. */
    private fun timeSearches(status: EngineStatus, setup: Setup?) {
        val looking = computerRows(status, setup, emptyList()).filter { it.state == ComputerState.LOOKING }.map { it.id }.toSet()
        val ended = searches.keys - looking
        ended.forEach { searches.remove(it)?.cancel() }
        if (ended.isNotEmpty()) memory.update { it.copy(notFound = it.notFound - ended) }
        for (id in looking - searches.keys) searches[id] = viewModelScope.launch {
            delay(searchMillis)
            memory.update { it.copy(notFound = it.notFound + id) }
        }
    }

    /** Dials the computers at once and gives each another minute. */
    fun lookAgain() {
        searches.values.forEach { it.cancel() }
        searches.clear()
        memory.update { it.copy(notFound = emptySet()) }
        timeSearches(engine.status.value, settings.preferences.value.setup)
        viewModelScope.launch { engine.refreshList(null) }
    }

    private fun current() = stateFor(engine.status.value, settings.preferences.value.setup, memory.value)

    private fun stateFor(status: EngineStatus, setup: Setup?, m: Memory): SetupUiState {
        val plan = status.offerPlan(setup, m.accepts)
        return SetupUiState(
            computers = computerRows(status, setup, m.saves, m.notFound),
            folders = folderRows(status, plan),
            asked = status.offerItems(plan.asked),
            phoneName = status.thisDeviceName,
            phoneId = status.thisDeviceId,
            nearby = m.nearby,
            paste = m.paste,
            undo = m.batch?.takeIf { batch -> batch.saved.isNotEmpty() && m.saves.none { it.id in batch.ids && !it.failed } },
            scan = m.scan,
            accepting = m.accepts.accepting != null,
            acceptFailed = m.acceptFailed,
            removeFailed = m.removeFailed,
            keptId = setup?.keptId == true,
            opensFiles = !m.scan.open && status.opensFilesByItself(setup, m.saves, m.accepts),
        )
    }

    /** The computers another add must not repeat: configured, being saved, or on their way from a backup. */
    private fun known(): Set<String> = engine.status.value.devices.map { it.id }.toSet() +
        memory.value.saves.filterNot { it.failed }.map { it.id } + settings.preferences.value.setup?.unseen.orEmpty()

    // Adding computers

    fun paste(text: String) {
        val paste = classifyPaste(DeviceIds.scan(text), engine.status.value.thisDeviceId, known())
        DiagnosticLog.info(
            "Paste: ${paste.add.size} new, ${paste.duplicates} repeated, ${paste.alreadyAdded} known, ${paste.typos.size} mistyped" +
                (paste.tooMany?.let { ", none of $it added" } ?: ""),
        )
        memory.update { it.copy(paste = paste) }
        addBatch(paste.add)
    }

    fun addNearby(id: String) {
        if (id !in known()) addBatch(listOf(id))
    }

    private fun addBatch(ids: List<String>) {
        if (ids.isEmpty()) return
        memory.update { it.copy(batch = AddedBatch(ids.toSet()), removeFailed = null) }
        ids.forEach { save(it) }
    }

    /** Adds the typed ID; returns why it cannot, or null. */
    @StringRes
    fun addTyped(text: String, untrusted: Boolean): Int? {
        val status = engine.status.value
        val id = DeviceIds.normalize(text) ?: return R.string.invalid_device_id
        if (id == status.thisDeviceId) return R.string.pairing_own_id
        val existing = status.devices.firstOrNull { it.id == id }
        return when {
            existing != null && existing.untrusted != untrusted ->
                if (existing.untrusted) R.string.pairing_already_untrusted else R.string.pairing_already_trusted
            id in known() -> R.string.pairing_already_added
            else -> null.also { save(id, untrusted) }
        }
    }

    /** The computer [id] is saved: here, or from its request to connect. */
    fun added(id: String) {
        // One added again after a removal is not gone while the status does not show it yet.
        configuredBefore -= id
        settings.updateSetup { Setup.adding(it, id, engine.status.value.folders.isNotEmpty()) }
    }

    private fun save(id: String, untrusted: Boolean = false) {
        memory.update { m -> m.copy(saves = m.saves.filterNot { it.id == id } + Save(id, untrusted)) }
        saveJobs[id] = viewModelScope.launch {
            // A start that failed is tried again with the save.
            if (engine.status.value.connection is Connection.Failed) engine.retryEngineStart()
            val result = engine.addDevice(id, untrusted)
            if (result == AddDeviceResult.OwnId) {
                // Before Syncthing's first start the phone does not know its own ID.
                memory.update { m ->
                    m.copy(
                        saves = m.saves.filterNot { it.id == id },
                        paste = (m.paste ?: Paste()).copy(ownId = true),
                        batch = m.batch?.let { it.copy(ids = it.ids - id) },
                        scan = if (id in m.scan.ids) m.scan.copy(message = ScanMessage.OwnId) else m.scan,
                    )
                }
                return@launch
            }
            if (result != AddDeviceResult.Added) {
                UiLog.info("computer ${UiLog.shortId(id)} not saved: ${result::class.simpleName}")
                memory.update { m ->
                    m.copy(
                        saves = m.saves.map { if (it.id == id) it.copy(failed = true) else it },
                        scan = if (id in m.scan.ids) m.scan.copy(message = ScanMessage.NotSaved(id)) else m.scan,
                    )
                }
                return@launch
            }
            added(id)
            memory.update { m ->
                m.copy(
                    batch = m.batch?.let { if (id in it.ids) it.copy(saved = it.saved + id) else it },
                    scan = if (id in m.scan.ids) m.scan.copy(saved = m.scan.saved + id, message = ScanMessage.Added(id)) else m.scan,
                )
            }
            // The save's own read of the configuration can fail: the row reads "Adding" until the next one.
            engine.status.first { status -> status.devices.any { it.id == id } }
            memory.update { m -> m.copy(saves = m.saves.filterNot { it.id == id }) }
        }
    }

    fun saveAgain(id: String) {
        memory.value.saves.firstOrNull { it.id == id && it.failed }?.let { save(id, it.untrusted) }
    }

    /** Takes [ids] off the phone: saves that were not sent are cancelled, configured computers removed. */
    fun remove(ids: Set<String>) {
        memory.update { it.copy(removeFailed = null, batch = it.batch?.takeIf { batch -> batch.ids.none(ids::contains) }) }
        viewModelScope.launch {
            // A save that Syncthing is writing ends first, so its computer is there to remove.
            ids.mapNotNull(saveJobs::remove).forEach { it.cancelAndJoin() }
            for (id in ids) {
                val removed = engine.removeDevice(id) || engine.status.value.devices.none { it.id == id }
                if (removed) settings.updateSetup { it?.without(setOf(id)) }
                memory.update { m ->
                    m.copy(saves = m.saves.filterNot { it.id == id }, removeFailed = m.removeFailed ?: R.string.remove_device_failed.takeUnless { removed })
                }
            }
        }
    }

    fun undo(batch: AddedBatch) = remove(batch.ids)

    /** The message with Undo has gone. */
    fun undoShown(batch: AddedBatch) = memory.update { if (it.batch == batch) it.copy(batch = null) else it }

    /** The user is on another screen: what was under way on Your computers ends there. */
    fun left() = memory.update { it.copy(scan = ScanState(), batch = null) }

    // The scanner

    fun openScanner() = memory.update { it.copy(scan = ScanState(open = true), paste = null) }

    fun onCode(code: ScannedCode) {
        // A frame read as the scanner closes.
        if (!memory.value.scan.open) return
        val step = memory.value.scan.session.on(code, elapsedMillis(), engine.status.value.thisDeviceId, known())
        memory.update { m ->
            val message = when (step.note) {
                ScanNote.ALREADY_ADDED -> ScanMessage.AlreadyAdded(checkNotNull(step.id))
                ScanNote.OWN_ID -> ScanMessage.OwnId
                ScanNote.NOT_AN_ID -> ScanMessage.NotAnId
                null -> m.scan.message
            }
            m.copy(scan = m.scan.copy(session = step.session, message = message, ids = m.scan.ids + setOfNotNull(step.add)))
        }
        step.add?.let { save(it) }
    }

    /** Undo then covers what this opening of the scanner added. */
    fun closeScanner() = memory.update { m ->
        if (m.scan.ids.isEmpty()) m.copy(scan = ScanState()) else m.copy(batch = AddedBatch(m.scan.ids, m.scan.saved), scan = ScanState(), removeFailed = null)
    }

    // Computers on the local network

    suspend fun watchNearby() {
        while (true) {
            val heard = engine.discoveryDeviceIds()
            val known = known() + engine.status.value.thisDeviceId
            memory.update { it.copy(nearby = heard.filterNot { id -> id in known }.distinct().take(NEARBY_LIMIT)) }
            delay(NEARBY_MILLIS)
        }
    }

    // Folders

    /** Accepts the offers that need no question, one at a time. Runs only while the app is on the screen. */
    suspend fun acceptOffers() {
        combine(engine.status, setup, accepts) { status, setup, accepts ->
            Triple(status.nextAccept(setup, accepts), accepts.refused, status.offerPlan(setup, accepts).reasons)
        }.distinctUntilChanged().collectLatest { (offer, refused, reasons) ->
            log(reasons)
            if (offer == null) return@collectLatest
            delay(STABLE_MILLIS)
            val accepts = memory.value.accepts
            val still = engine.status.value.nextAccept(settings.preferences.value.setup, accepts)
            if (still == offer && accepts.refused == refused) accept(offer, automatic = true)
        }
    }

    private var logged = emptyMap<FolderOffer, String>()

    private fun log(reasons: Map<FolderOffer, String>) {
        for ((offer, reason) in reasons) if (logged[offer] != reason) {
            DiagnosticLog.info("Folder from ${DiagnosticText.field(UiLog.shortId(offer.deviceId))} not accepted automatically: $reason")
        }
        logged = reasons
    }

    /** The user accepted an offer that was asked. */
    fun accept(offer: FolderOffer) = accept(offer, automatic = false)

    private fun accept(offer: FolderOffer, automatic: Boolean) {
        if (memory.value.accepts.accepting != null) return
        memory.update { it.copy(accepts = it.accepts.copy(accepting = offer), acceptFailed = null) }
        viewModelScope.launch {
            val result = if (automatic) engine.acceptFolderAutomatically(offer) else null
            val accepted = if (automatic) result == AutomaticFolderAcceptResult.Accepted else engine.acceptFolder(offer)
            memory.update { m ->
                val accepts = m.accepts.copy(accepting = null)
                when {
                    accepted -> m.copy(accepts = accepts.copy(refused = accepts.refused - offer))
                    result is AutomaticFolderAcceptResult.OfferChanged -> {
                        val refusal = AcceptMemory.Refusal((accepts.refused[offer]?.times ?: 0) + 1, result.offerRefresh)
                        m.copy(accepts = accepts.copy(refused = accepts.refused + (offer to refusal)))
                    }
                    automatic -> m.copy(accepts = accepts.copy(failed = accepts.failed + offer))
                    else -> m.copy(accepts = accepts, acceptFailed = offer)
                }
            }
        }
    }

    fun acceptAgain(offer: FolderOffer) = memory.update { it.copy(accepts = it.accepts.copy(failed = it.accepts.failed - offer)) }

    fun ignore(offer: FolderOffer) {
        memory.update { m -> m.copy(acceptFailed = m.acceptFailed.takeUnless { it == offer }) }
        engine.ignoreFolder(offer)
    }

    /** Takes a folder with nothing in use off the phone, without a question. */
    fun removeFolder(id: String) {
        if (engine.status.value.folders.none { it.id == id && !it.inUse }) return
        val removed = engine.removeFolder(id)
        memory.update { it.copy(removeFailed = R.string.remove_folder_not_saved.takeUnless { removed }) }
    }

    // The saved setup

    /** Drops the computers that are done or gone, as they become so; [onScreen]: Your computers is in the back stack. */
    suspend fun prune(onScreen: Boolean) {
        combine(engine.status, setup, accepts) { _, _, _ -> }.collectLatest {
            while (true) {
                fun pruned(setup: Setup) =
                    prunedSetup(setup, engine.status.value, configuredBefore, onScreen, nowMillis(), memory.value.accepts)
                val saved = settings.preferences.value.setup ?: break
                if (pruned(saved) != saved) settings.updateSetup { it?.let(::pruned) }
                val done = settings.preferences.value.setup?.doneAt?.values?.minOrNull() ?: break
                delay((done + SETUP_END_MILLIS - nowMillis()).coerceAtLeast(1))
            }
        }
    }

    /** The user goes on to Files, now or because nothing is left to do. */
    fun openFiles() {
        if (settings.preferences.value.setup?.filesOpened == false) settings.updateSetup { it?.copy(filesOpened = true) }
    }

    private companion object {
        /** How long an offer must hold before it is accepted. */
        const val STABLE_MILLIS = 1_000L
        const val NEARBY_MILLIS = 2_000L
        const val NEARBY_LIMIT = 5
    }
}
