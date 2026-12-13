package app.avoska.engine

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Test

class DataUsageTest {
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
}
