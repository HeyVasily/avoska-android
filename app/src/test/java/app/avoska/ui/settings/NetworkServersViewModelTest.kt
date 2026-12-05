package app.avoska.ui.settings

import app.avoska.AppSettings
import app.avoska.engine.NetworkMode
import app.avoska.engine.NetworkServers
import app.avoska.engine.ServerList
import app.avoska.engine.ServerProblem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class NetworkServersViewModelTest {
    private val settings = AppSettings()
    private val validated = mutableListOf<String>()
    private var bridgeAnswer: String? = null
    private val pending = MutableStateFlow(false)
    private lateinit var viewModel: NetworkServersViewModel

    @Before
    fun setUp() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        viewModel = NetworkServersViewModel(settings, { json -> validated += json; bridgeAnswer }, pending)
    }

    @After
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun customServersAreCheckedByTheAppThenByTheBridgeBeforeTheyAreSaved() = runBlocking {
        val collector = launch(Dispatchers.Default) { viewModel.uiState.collect {} }
        viewModel.selectMode(NetworkMode.CUSTOM)
        await { it.changed }
        assertFalse("Custom without servers is not saved", viewModel.save())
        await { it.emptyCustom }

        viewModel.edit(ServerList.STUN, "stun.example.org\nstun.example.org")
        assertFalse(viewModel.save())
        await { it.problems == mapOf(ServerList.STUN to ServerProblem.DUPLICATE) }
        assertTrue("the app's own check comes first", validated.isEmpty())
        viewModel.edit(ServerList.STUN, " stun.example.org:3478 \n")
        await { it.problems.isEmpty() }

        bridgeAnswer = "invalid network address"
        assertFalse(viewModel.save())
        await { it.rejected == "invalid network address" }
        assertEquals(NetworkServers(), settings.preferences.value.networkServers)

        bridgeAnswer = null
        assertTrue(viewModel.save())
        val saved = NetworkServers(NetworkMode.CUSTOM, stun = listOf("stun.example.org:3478"))
        assertEquals(saved, settings.preferences.value.networkServers)
        assertEquals(saved.toJson(), validated.last())
        await { !it.changed && it.rejected == null }
        collector.cancel()
    }

    @Test
    fun publicAndOffKeepTheCustomListsAndSayWhenTheyWaitForATransfer() = runBlocking {
        val collector = launch(Dispatchers.Default) { viewModel.uiState.collect {} }
        settings.setNetworkServers(NetworkServers(NetworkMode.CUSTOM, relays = listOf("relay://r.example.org:1")))
        val form = NetworkServersViewModel(settings, { null }, pending)
        form.selectMode(NetworkMode.OFF)
        assertTrue(form.save())
        assertEquals(
            NetworkServers(NetworkMode.OFF, relays = listOf("relay://r.example.org:1")),
            settings.preferences.value.networkServers,
        )
        pending.value = true
        await { it.pending }
        collector.cancel()
    }

    /** Waits for the collected state to match: it is combined on another thread. */
    private suspend fun await(match: (NetworkServersUiState) -> Boolean) {
        withTimeout(TIMEOUT) { viewModel.uiState.first(match) }
    }

    private companion object {
        const val TIMEOUT = 5_000L
    }
}
