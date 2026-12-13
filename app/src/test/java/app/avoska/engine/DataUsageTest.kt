package app.avoska.engine

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DataUsageTest {
    /** One reading of [connections]: the growth it accounts, or nothing. */
    private fun DataUsageCounter.read(connections: List<PeerConnection>): DataUsed = runBlocking {
        var used = DataUsed()
        count({ connections }) { used += it }
        used
    }

    private fun connections(vararg devices: String) = parsePeerConnections(
        Json.parseToJsonElement("""{"connections":{${devices.joinToString(",")}},"total":{"inBytesTotal":1}}"""),
    )

    private fun conn(type: String, local: Boolean, inBytes: Long, outBytes: Long, started: String = "2026-12-13T10:00:00Z") =
        """{"type":"$type","isLocal":$local,"address":"10.0.0.2:22000","startedAt":"$started",""" +
            """"inBytesTotal":$inBytes,"outBytesTotal":$outBytes}"""

    private fun device(id: String, primary: String, vararg secondary: String, connected: Boolean = true) =
        """"$id":{"connected":$connected,"inBytesTotal":0,"primary":$primary,"secondary":[${secondary.joinToString(",")}]}"""

    @Test
    fun relayedConnectionsCountAsInternetAndLanOnesAsLocalNetwork() {
        assertEquals(ConnectionNetwork.INTERNET, connectionNetwork("relay-client", isLocal = true))
        assertEquals(ConnectionNetwork.INTERNET, connectionNetwork("relay-server", isLocal = false))
        assertEquals(ConnectionNetwork.LOCAL, connectionNetwork("tcp-client", isLocal = true))
        assertEquals(ConnectionNetwork.LOCAL, connectionNetwork("quic-server", isLocal = true))
        assertEquals(ConnectionNetwork.INTERNET, connectionNetwork("tcp-server", isLocal = false))
    }

    @Test
    fun everyConnectionOfAConnectedDeviceIsRead() {
        val read = connections(
            device("A", conn("tcp-client", true, 100, 10), conn("relay-client", false, 5, 1, started = "2026-12-13T10:01:00Z")),
            device("B", conn("quic-server", false, 7, 3)),
            device("C", conn("tcp-client", true, 999, 999), connected = false),
        )
        assertEquals(
            listOf("A" to 110L, "A" to 6L, "B" to 10L),
            read.map { it.deviceId to it.bytes },
        )
        assertEquals(DataUsed(local = 110, internet = 16), DataUsageCounter().read(read))
    }

    @Test
    fun readingsAddOnlyTheGrowthAndARestartedCounterCountsFromZero() {
        val counter = DataUsageCounter()
        assertEquals(
            DataUsed(local = 150, internet = 20),
            counter.read(connections(device("A", conn("tcp-client", true, 100, 50)), device("B", conn("relay-client", false, 15, 5)))),
        )
        assertEquals(
            "growth since the last reading",
            DataUsed(local = 1_000, internet = 30),
            counter.read(connections(device("A", conn("tcp-client", true, 1_000, 150)), device("B", conn("relay-client", false, 40, 10)))),
        )
        assertEquals(
            "a counter below the last reading restarted",
            DataUsed(local = 0, internet = 12),
            counter.read(connections(device("A", conn("tcp-client", true, 1_000, 150)), device("B", conn("relay-client", false, 8, 4)))),
        )
        assertEquals(
            "a new connection counts from zero",
            DataUsed(local = 2_000, internet = 0),
            counter.read(connections(device("A", conn("tcp-client", true, 1_500, 500, started = "2026-12-13T11:00:00Z")))),
        )
        assertEquals(DataUsed(), counter.read(connections()))
    }

    @Test
    fun connectionsSharingAKeyAreMatchedOneToOne() {
        // Two connections to one device on the same transport, address and start second.
        val counter = DataUsageCounter()
        fun read(vararg bytes: Long) = counter.read(
            connections(device("A", conn("tcp-client", true, bytes[0], 0), *bytes.drop(1).map { conn("tcp-client", true, it, 0) }.toTypedArray())),
        )
        assertEquals(DataUsed(local = 120), read(100, 20))
        assertEquals("an unchanged reading adds nothing", DataUsed(), read(100, 20))
        assertEquals("only the growth of each", DataUsed(local = 15), read(110, 25))
        assertEquals("a sibling closed: the other grew by 5", DataUsed(local = 5), read(30))
        assertEquals(DataUsed(), read(30))
    }

    @Test
    fun aReadingWaitsForTheOneBeforeItSoAnOlderSnapshotIsNeverAccountedLater() = runTest {
        val counter = DataUsageCounter()
        var total = DataUsed()
        fun snapshot(bytes: Long) = connections(device("A", conn("relay-client", false, bytes, 0)))
        counter.count({ snapshot(100) }) { total += it }
        // The timer's request is slow to answer; the finish reading starts meanwhile.
        val timerResponse = CompletableDeferred<List<PeerConnection>>()
        var finishRead = false
        launch { counter.count({ timerResponse.await() }) { total += it } }
        launch { counter.count({ finishRead = true; snapshot(130) }) { total += it } }
        runCurrent()
        assertFalse("the finish reading waits for the timer's", finishRead)
        timerResponse.complete(snapshot(120))
        runCurrent()
        assertEquals(DataUsed(internet = 130), total)
        counter.count({ snapshot(140) }) { total += it }
        assertEquals(DataUsed(internet = 140), total)
    }
}
