package app.avoska.engine

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class NetworkSettingsTest {
    private val id = "MFZWI3D-BONSGYC-YLTMRWG-C43ENR5-QXGZDMM-FZWI3DP-BONSGYY-LTMRWAD"

    // The same strings as engine/bridge/network_test.go appPublicNetwork, appOffNetwork and
    // appCustomNetwork: the bridge test proves Syncthing accepts them and what they turn on.
    @Test
    fun theJsonOfEachModeMatchesTheBridgeSamples() {
        assertEquals("", NetworkServers().toJson())
        assertEquals("", NetworkServers(NetworkMode.PUBLIC, discovery = listOf("https://kept.example.org")).toJson())
        assertEquals(
            """{"discoveryServers":[],"relayServers":[],"stunServers":[]}""",
            NetworkServers(NetworkMode.OFF, relays = listOf("relay://kept.example.org:1")).toJson(),
        )
        val custom = NetworkServers(
            NetworkMode.CUSTOM,
            discovery = listOf("https://discovery.example.org:8443/?id=$id"),
            relays = listOf("relay://relay.example.org:22067/?id=$id", "dynamic+https://pool.example.org/endpoint"),
            stun = listOf("stun.example.org:3478"),
        )
        assertEquals(
            """{"discoveryServers":["https://discovery.example.org:8443/?id=$id"],""" +
                """"relayServers":["relay://relay.example.org:22067/?id=$id","dynamic+https://pool.example.org/endpoint"],""" +
                """"stunServers":["stun.example.org:3478"]}""",
            custom.toJson(),
        )
    }

    @Test
    fun thePublicServersAreTheBridgeSample() {
        // engine/bridge/network_test.go TestPublicServersSample ties the same file to Syncthing's defaults.
        val sample = Json.parseToJsonElement(File("../engine/bridge/testdata/public-servers.json").readText()).jsonObject
        fun list(key: String) = sample.getValue(key).jsonArray.map { it.jsonPrimitive.content }
        assertEquals(list("discoveryServers"), PublicServers.discovery)
        assertEquals(list("relayServers"), PublicServers.relays)
        assertEquals(list("stunServers"), PublicServers.stun)
    }

    @Test
    fun onlyWebAddressesAreLinks() {
        assertEquals("https://discovery-lookup.syncthing.net/v2/?noannounce", PublicServers.linkTarget("https://discovery-lookup.syncthing.net/v2/?noannounce"))
        assertEquals("http://127.0.0.1:8080/?insecure", PublicServers.linkTarget("http://127.0.0.1:8080/?insecure"))
        assertEquals("https://relays.syncthing.net/endpoint", PublicServers.linkTarget("dynamic+https://relays.syncthing.net/endpoint"))
        assertNull(PublicServers.linkTarget("relay://relay.example.org:22067/?id=$id"))
        assertNull(PublicServers.linkTarget("stun.example.org:3478"))
        assertNull(PublicServers.linkTarget("httpsx://odd.example.org"))
    }

    @Test
    fun linesDropBlanksAndSpaces() {
        assertEquals(listOf("a", "b"), NetworkServers.lines("  a \n\n\tb\n  \n"))
    }

    @Test
    fun customListsAreCheckedPerList() {
        val ok = NetworkServers(
            NetworkMode.CUSTOM,
            discovery = listOf("http://10.0.0.1:8080/?insecure&noannounce"),
            relays = listOf("dynamic+http://pool.example.org/"),
            stun = listOf("[2001:db8::1]:3478"),
        )
        assertEquals(emptyMap<ServerList, ServerProblem>(), NetworkValidation.check(ok))
        val bad = NetworkServers(
            NetworkMode.CUSTOM,
            discovery = listOf("discovery.example.org"),
            relays = List(NetworkServers.MAX_ENTRIES + 1) { "relay://r$it.example.org:1" },
            stun = listOf("stun.example.org:3478", "stun.example.org:3478"),
        )
        assertEquals(
            mapOf(
                ServerList.DISCOVERY to ServerProblem.SCHEME,
                ServerList.RELAYS to ServerProblem.TOO_MANY,
                ServerList.STUN to ServerProblem.DUPLICATE,
            ),
            NetworkValidation.check(bad),
        )
        assertEquals(
            ServerProblem.SCHEME,
            NetworkValidation.check(NetworkServers(NetworkMode.CUSTOM, stun = listOf("stun.example.org")))[ServerList.STUN],
        )
        // Lists of other modes are not checked: they are kept only for a switch back.
        assertEquals(emptyMap<ServerList, ServerProblem>(), NetworkValidation.check(bad.copy(mode = NetworkMode.OFF)))
    }

    @Test
    fun customWithoutAnyServerIsRefused() {
        assertTrue(NetworkValidation.isEmptyCustom(NetworkServers(NetworkMode.CUSTOM)))
        assertFalse(NetworkValidation.isEmptyCustom(NetworkServers(NetworkMode.OFF)))
        assertFalse(NetworkValidation.isEmptyCustom(NetworkServers(NetworkMode.CUSTOM, stun = listOf("s.example.org:1"))))
    }

    @Test
    fun savedOptionsWaitForTheTransferAndThenRestartTheSession() {
        val off = NetworkServers(NetworkMode.OFF).toJson()
        // Saved during a transfer: the running session keeps its options.
        assertEquals("", appliedOptions(wanted = off, holds = 1, applied = ""))
        assertEquals("", sessionOptions(visible = true, offline = false, holds = 1, applied = ""))
        // The transfer ends: the session key changes, so the session restarts with the new options.
        val applied = appliedOptions(wanted = off, holds = 0, applied = "")
        assertEquals(off, applied)
        assertEquals(off, sessionOptions(visible = true, offline = false, holds = 0, applied = applied))
        // No session in the background without a hold, nor in offline mode.
        assertNull(sessionOptions(visible = false, offline = false, holds = 0, applied = off))
        assertNull(sessionOptions(visible = true, offline = true, holds = 0, applied = off))
        assertEquals(off, sessionOptions(visible = false, offline = false, holds = 2, applied = off))
    }

    @Test
    fun localOnlyOptionsKeepTheSavedServers() {
        assertEquals("""{"localOnly":true}""", localOnlyOptions(""))
        val off = NetworkServers(NetworkMode.OFF).toJson()
        val json = Json.parseToJsonElement(localOnlyOptions(off)).jsonObject
        assertEquals("true", json.getValue("localOnly").jsonPrimitive.content)
        assertEquals(0, json.getValue("relayServers").jsonArray.size)
        assertEquals(off, sessionNetworkOptions(off, null))
        assertEquals(off, sessionNetworkOptions(off, HeldSession(SyncKind.SYNC)))
        assertEquals(localOnlyOptions(off), sessionNetworkOptions(off, HeldSession(SyncKind.SYNC, "wifi")))
        assertEquals(
            """{"localOnly":true,"localNetworks":["192.168.43.1/24"]}""",
            sessionNetworkOptions("", HeldSession(SyncKind.UPDATE, "wifi", listOf("192.168.43.1/24"))),
        )
    }

    @Test
    fun allButDownloadNowHoldALocalOnlySession() {
        val local = SyncPolicy(blocked = false, localNetwork = "wifi")
        assertEquals(HeldSession(SyncKind.SYNC, "wifi"), heldSession(SyncKind.SYNC, local))
        assertEquals(HeldSession(SyncKind.SYNC), heldSession(SyncKind.SYNC, SyncPolicy(blocked = false)))
        assertEquals(HeldSession(SyncKind.UPDATE, "wifi"), heldSession(SyncKind.UPDATE, local))
        // Download now runs on any network.
        assertEquals(HeldSession(SyncKind.SINGLE_DOWNLOAD), heldSession(SyncKind.SINGLE_DOWNLOAD, local))
    }

    @Test
    fun theGateFollowsTheSessionOfTheHold() {
        val sync = SyncKind.SYNC
        val onWifi = HeldSession(sync, "wifi")
        val normal = HeldSession(sync)
        val wifi = SyncPolicy(blocked = false, localNetwork = "wifi")
        val open = SyncPolicy(blocked = false)
        val blocked = SyncPolicy(blocked = true)
        // Offline wins; Download now passes otherwise.
        assertEquals(TransferPause.OFFLINE, transferGate(SyncKind.SINGLE_DOWNLOAD, true, null, open))
        assertNull(transferGate(SyncKind.SINGLE_DOWNLOAD, false, onWifi, blocked))
        // An automatic run keeps the session it chose, and a local-only one only while tethering lasts.
        val update = SyncKind.UPDATE
        assertNull(transferGate(update, false, HeldSession(update), open))
        assertEquals(TransferPause.NETWORK, transferGate(update, false, HeldSession(update), wifi))
        assertEquals(TransferPause.NETWORK, transferGate(update, false, null, wifi.copy(blocked = true)))
        assertNull(transferGate(update, false, null, wifi))
        assertNull(transferGate(update, false, HeldSession(update, "wifi"), wifi))
        assertEquals(TransferPause.NETWORK, transferGate(update, false, HeldSession(update, "wifi"), wifi.copy(blocked = true)))
        // Its session admits only the subnets it started with.
        assertEquals(TransferPause.NETWORK, transferGate(update, false, HeldSession(update, "wifi", listOf("a")), wifi.copy(subnets = listOf("b"))))
        assertEquals(TransferPause.NETWORK, transferGate(update, false, HeldSession(update, "wifi"), open))
        // Before a hold, the policy decides.
        assertNull(transferGate(sync, false, null, wifi))
        assertEquals(TransferPause.NETWORK, transferGate(sync, false, null, blocked))
        // A local-only session runs while the policy still asks for it on the same network,
        // whatever the link hint says.
        assertNull(transferGate(sync, false, onWifi, wifi.copy(blocked = true)))
        assertNull(transferGate(sync, false, normal, open))
        // Another default network, or new addresses or routes on it, end the run.
        assertEquals(TransferPause.NETWORK, transferGate(sync, false, onWifi, wifi.copy(localNetwork = "cellular")))
        // A policy change after acquire never changes the running session: the run pauses.
        assertEquals(TransferPause.NETWORK, transferGate(sync, false, onWifi, open))
        assertEquals(TransferPause.NETWORK, transferGate(sync, false, normal, wifi))
        assertEquals(TransferPause.NETWORK, transferGate(sync, false, normal, blocked))
        // A Sync queued behind a Download now hold follows the policy, not that hold.
        val download = HeldSession(SyncKind.SINGLE_DOWNLOAD)
        assertNull(transferGate(sync, false, download, wifi))
        assertEquals(TransferPause.NETWORK, transferGate(sync, false, download, blocked))
    }
}
