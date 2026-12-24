package app.avoska.engine

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

/** JSON samples are trimmed responses of Syncthing v2.1.7 (the project pin), in the shapes dev/e2e-emulator.sh exercises on the emulator. */
class RestJsonTest {
    private val phone = "2MRPVKT-ROAOMLB-MCSDFLB-IBUNWO2-FBKTC7L-CQYW6DB-7RGE6V5-GZIJUAD"
    private val peer = "MFZWI3D-BONSGYC-YLTMRWG-C43ENR5-QXGZDMM-FZWI3DP-BONSGYY-LTMRWAD"

    private fun json(text: String) = Json.parseToJsonElement(text)

    @Test
    fun parsesIntroducerAndItsIntroducedDevice() {
        val config = parseConfig(json("""
            {"devices":[{"deviceID":"$phone","introducer":true,"introducedBy":""},
                        {"deviceID":"$peer","introducedBy":"$phone"}]}
        """))
        assertEquals(listOf(ConfigDevice(phone, "", introducer = true), ConfigDevice(peer, "", introducedBy = phone)), config.devices)
    }

    @Test
    fun remembersTheAddressesAComputerListensOn() {
        val connections = json("""
            {"connections":{
              "$peer":{"connected":true,"primary":{"type":"tcp-server","address":"192.168.1.20:51234"},
                       "secondary":[{"type":"quic-client","address":"192.168.1.20:22000"}]},
              "$phone":{"connected":true,"primary":{"type":"relay-client","address":"203.0.113.5:22067"}},
              "OTHER":{"connected":false,"type":"tcp-client","address":"10.0.0.1:22000"}}}
        """)
        // The computer opened the TCP link, so its own port comes from discovery, on the same host only.
        val discovery = json("""
            {"$peer":{"addresses":["tcp://192.168.1.20:22000","tcp://10.8.0.2:22000","relay://203.0.113.5:22067/?id=X"]}}
        """)
        val known = knownAddresses(parseDirectLinks(connections), parseDiscoveryAddresses(discovery))
        assertEquals(mapOf(peer to listOf("tcp://192.168.1.20:22000", "quic://192.168.1.20:22000")), known)

        // A remembered address whose dial failed is dropped, the computer too when it has none left.
        val status = json("""
            {"lastDialStatus":{"tcp://192.168.1.20:22000":{"when":"2026-12-19T08:00:00Z","error":"i/o timeout"},
                               "quic://192.168.1.20:22000":{"when":"2026-12-19T08:00:00Z","error":null}}}
        """)
        val failed = parseFailedDials(status)
        val failedAt = Instant.parse("2026-12-19T08:00:00Z")
        assertEquals(mapOf("tcp://192.168.1.20:22000" to failedAt), failed)
        val seenBefore = mapOf(peer to failedAt.minusSeconds(60), phone to failedAt.minusSeconds(60))
        assertEquals(mapOf(peer to listOf("quic://192.168.1.20:22000")), withoutFailedDials(known, failed, seenBefore))
        assertEquals(emptyMap<String, List<String>>(), withoutFailedDials(mapOf(phone to listOf("tcp://192.168.1.20:22000")), failed, emptyMap()))

        // The dial failed while the computer slept; it then connected to the phone on that address,
        // which Syncthing does not dial again: the newer connection keeps the address.
        val seenAfter = mapOf(peer to failedAt.plusSeconds(60))
        assertEquals(known, withoutFailedDials(known, failed, seenAfter))
    }

    @Test
    fun discoveryReturnsDevicesWithAddresses() {
        val discovery = json("""
            {"$peer":{"addresses":["tcp://192.168.0.1:22000"]},"$phone":{"addresses":[]},"invalid":{}}
        """)
        assertEquals(listOf(peer), parseDiscoveryDeviceIds(discovery))
        val batch = parseEvents(json("""[{"id":1,"type":"DeviceDiscovered","data":{"device":"$peer"}}]"""), since = 0)
        assertEquals(setOf(peer), batch.discoveredDevices)
    }

    @Test
    fun lastSeenSkipsDevicesSyncthingNeverSaw() {
        val stats = json("""
            {"$peer":{"lastSeen":"2026-12-13T09:30:00+01:00","lastConnectionDurationS":12.5},
             "$phone":{"lastSeen":"1970-01-01T01:00:00+01:00","lastConnectionDurationS":0},"bad":{"lastSeen":"soon"}}
        """)
        assertEquals(mapOf(peer to java.time.Instant.parse("2026-12-13T08:30:00Z")), parseLastSeen(stats))
    }

    @Test
    fun lastSeenTrustsSyncthingsNeverOverTheCacheOnceRead() {
        val cached = java.time.Instant.parse("2026-12-01T00:00:00Z")
        val seen = parseLastSeen(json("""{"$peer":{"lastSeen":"1970-01-01T00:00:00Z"}}"""))
        assertEquals(cached, lastSeenOf(null, peer, cached))
        assertEquals(null, lastSeenOf(seen, peer, cached))
    }

    @Test
    fun parsesIncomingRequestsAndKeepsTheOriginalRequestWhenIgnoring() {
        val pending = json("""{"$peer":{"name":"Desktop","address":"192.168.0.1:22000","time":"2026-12-11T12:00:00Z"}}""").jsonObject
        assertEquals(listOf(PendingDevice(peer, "Desktop")), parsePendingDevices(pending))
        val config = json("""{"remoteIgnoredDevices":[{"deviceID":"$phone"}],"devices":[]}""").jsonObject
        val ignored = checkNotNull(ignoreDeviceConfig(config, pending, peer))
        val entries = ignored.getValue("remoteIgnoredDevices").jsonArray
        assertEquals(config.getValue("remoteIgnoredDevices").jsonArray.single(), entries.first())
        assertEquals(JsonObject(pending.getValue(peer).jsonObject + ("deviceID" to JsonPrimitive(peer))), entries.last())
        assertEquals(ignored, ignoreDeviceConfig(ignored, JsonObject(emptyMap()), peer))
        assertEquals(1, parseEvents(json("""[{"id":1,"type":"PendingDevicesChanged"}]"""), since = 0).count)
    }

    @Test
    fun configListsDevicesAndFolders() {
        val config = parseConfig(
            json(
                """
                {"version":52,
                 "folders":[{"id":"e2e-media","label":"","path":"/data/user/0/app.avoska/files/folders/e2e-media",
                   "type":"receiveonly","devices":[{"deviceID":"$phone","introducedBy":"","encryptionPassword":""},
                   {"deviceID":"$peer","introducedBy":"","encryptionPassword":""}],"paused":false}],
                 "devices":[{"deviceID":"$phone","name":"localhost","addresses":["dynamic"]},
                   {"deviceID":"$peer","name":"e2e-computer","addresses":["dynamic"]}],
                 "gui":{"enabled":true},"options":{}}
                """,
            ),
        )
        assertEquals(listOf(ConfigDevice(phone, "localhost"), ConfigDevice(peer, "e2e-computer")), config.devices)
        // An empty label falls back to the ID, as in Syncthing's GUI.
        assertEquals(
            listOf(ConfigFolder("e2e-media", "e2e-media", "/data/user/0/app.avoska/files/folders/e2e-media", listOf(phone, peer))),
            config.folders,
        )
    }

    @Test
    fun connectionsKeepOnlyConnectedDevices() {
        val connected = parseConnectedDevices(
            json(
                """
                {"connections":{
                  "$peer":{"at":"2026-11-14T18:00:00Z","connected":true,"paused":false,"address":"10.0.0.2:22001","type":"tcp-client"},
                  "$phone":{"connected":false,"paused":false,"address":"","type":""}},
                 "total":{"inBytesTotal":1}}
                """,
            ),
        )
        assertEquals(setOf(peer), connected)
    }

    @Test
    fun connectionsReportWhetherEachLinkIsLocal() {
        val other = "AAAAAAA-AAAAAAA-AAAAAAA-AAAAAAA-AAAAAAA-AAAAAAA-AAAAAAA-AAAAAAA"
        val connections = parseConnections(
            json(
                """
                {"connections":{
                  "$peer":{"connected":true,"isLocal":true,"type":"tcp-client",
                    "primary":{"type":"tcp-client","isLocal":true},
                    "secondary":[{"type":"quic-client","isLocal":true},{"type":"relay-client","isLocal":false}]},
                  "$other":{"connected":true,"isLocal":false,"type":"relay-client"},
                  "$phone":{"connected":false,"isLocal":true,"primary":{"isLocal":true}}}}
                """,
            ),
        )
        assertEquals(mapOf(peer to listOf(true, true, false), other to listOf(false)), connections)
    }

    @Test
    fun peerLinksAreLocalOnlyWhenEveryLinkIs() {
        assertEquals(PeerLinks.NONE, peerLinksOf(emptyMap()))
        assertEquals(PeerLinks.LOCAL, peerLinksOf(mapOf(peer to listOf(true, true), phone to listOf(true))))
        assertEquals(PeerLinks.LOCAL, peerLinksOf(mapOf(peer to listOf(true), phone to listOf(false))))
        assertEquals(PeerLinks.LOCAL, peerLinksOf(mapOf(peer to listOf(true, false))))
        assertEquals(PeerLinks.INTERNET, peerLinksOf(mapOf(peer to listOf(false, false))))
    }

    @Test
    fun pendingFoldersBecomeOneOfferPerDevice() {
        val offers = parsePendingFolders(
            json(
                """
                {"e2e-media":{"offeredBy":{"$peer":{"time":"2026-11-14T18:00:00Z","label":"E2E Media",
                   "receiveEncrypted":false,"remoteEncrypted":false}}},
                 "nolabel":{"offeredBy":{"$peer":{"time":"2026-11-14T18:00:00Z","label":""}}}}
                """,
            ),
        )
        assertEquals(listOf(FolderOffer("e2e-media", "E2E Media", peer), FolderOffer("nolabel", "nolabel", peer)), offers)
        assertEquals(emptyList<FolderOffer>(), parsePendingFolders(json("{}")))
    }

    @Test
    fun browseTreeIsFlattenedWithSizesAndTimes() {
        val tree = parseTree(
            json(
                """
                [{"name":"Series","modTime":"2026-11-14T17:00:00Z","size":128,"type":"FILE_INFO_TYPE_DIRECTORY",
                  "children":[{"name":"Episode 01.mkv","modTime":"2026-11-14T17:00:01.5Z","size":2000000,"type":"FILE_INFO_TYPE_FILE"},
                    {"name":"Empty","modTime":"2026-11-14T17:00:00Z","size":0,"type":"FILE_INFO_TYPE_DIRECTORY"}]},
                 {"name":"a [b] {c} #d !e.txt","modTime":"2026-11-14T17:00:02Z","size":1024,"type":"FILE_INFO_TYPE_FILE"},
                 {"name":"link","modTime":"2026-11-14T17:00:02Z","size":0,"type":"FILE_INFO_TYPE_SYMLINK"}]
                """,
            ),
        )
        val t = Instant.parse("2026-11-14T17:00:00Z").toEpochMilli()
        assertEquals(
            listOf(
                RemoteEntry("Series", isDirectory = true, sizeBytes = 0, modifiedMillis = t),
                RemoteEntry("Series/Episode 01.mkv", isDirectory = false, sizeBytes = 2_000_000, modifiedMillis = t + 1_500),
                RemoteEntry("Series/Empty", isDirectory = true, sizeBytes = 0, modifiedMillis = t),
                RemoteEntry("a [b] {c} #d !e.txt", isDirectory = false, sizeBytes = 1024, modifiedMillis = t + 2_000),
            ),
            tree,
        )
        assertEquals(emptyList<RemoteEntry>(), parseTree(json("[]")))
    }

    @Test
    fun eventsGiveLastIdAndChangedFolders() {
        val batch = parseEvents(
            json(
                """
                [{"id":6,"type":"DeviceConnected","data":{"id":"$peer","deviceName":""}},
                 {"id":7,"type":"DeviceConnected","data":{"id":"$peer","deviceName":"Home PC"}},
                 {"id":8,"type":"RemoteIndexUpdated","data":{"device":"$peer","folder":"e2e-media","items":5}},
                 {"id":9,"type":"FolderSummary","data":{"folder":"other","summary":{}}},
                 {"id":10,"type":"RemoteIndexUpdated","data":{"device":"$peer","folder":"e2e-media","items":0}}]
                """,
            ),
            since = 5,
        )
        assertEquals(
            EventBatch(
                lastId = 10,
                count = 5,
                changedFolders = setOf("e2e-media", "other"),
                configChanged = false,
                peerEvents = listOf(
                    SyncthingEvent("DeviceConnected", device = peer),
                    SyncthingEvent("DeviceConnected", device = peer, deviceName = "Home PC"),
                    SyncthingEvent("RemoteIndexUpdated", device = peer),
                    SyncthingEvent("RemoteIndexUpdated", device = peer),
                ),
                remoteIndexes = mapOf("e2e-media" to 10L),
            ),
            batch,
        )
        assertTrue(parseEvents(json("""[{"id":10,"type":"ConfigSaved","data":{}}]"""), 9).configChanged)
        assertEquals(EventBatch(9, 0, emptySet(), false), parseEvents(json("[]"), 9))
    }

    @Test
    fun theDefaultSubscriptionCountsOnlyEventsThatNeedARefreshAndKeepsPasswordEvents() {
        val batch = parseEvents(
            json(
                """
                [{"id":20,"type":"StateChanged","data":{"folder":"e2e-media","from":"idle","to":"scanning"}},
                 {"id":21,"type":"ClusterConfigReceived","data":{"device":"$peer"}},
                 {"id":22,"type":"Failure","data":"different encryption passwords used"},
                 {"id":23,"type":"DeviceDisconnected","data":{"id":"$peer","error":"EOF"}}]
                """,
            ),
            since = 19,
        )
        assertEquals(23, batch.lastId)
        assertEquals(2, batch.count) // not StateChanged and Failure
        assertEquals(
            listOf(
                SyncthingEvent("ClusterConfigReceived", device = peer),
                SyncthingEvent("Failure", text = "different encryption passwords used"),
                SyncthingEvent("DeviceDisconnected", device = peer),
            ),
            batch.peerEvents,
        )
    }

    @Test
    fun offerFlagsUntrustedDevicesAndFolderPasswordsAreParsed() {
        val offers = parsePendingFolders(
            json("""{"media":{"offeredBy":{"$peer":{"label":"Media","remoteEncrypted":true,"receiveEncrypted":false}}}}"""),
        )
        assertEquals(listOf(FolderOffer("media", "Media", peer, remoteEncrypted = true)), offers)
        val config = parseConfig(
            json(
                """
                {"devices":[{"deviceID":"$peer","name":"server","untrusted":true}],
                 "folders":[{"id":"media","path":"/x","devices":[{"deviceID":"$phone","encryptionPassword":""},
                                                              {"deviceID":"$peer","encryptionPassword":"secret"}]}]}
                """,
            ),
        )
        assertTrue(config.devices.single().untrusted)
        assertEquals(setOf(peer), config.folders.single().passwordDevices)
    }

    @Test
    fun aFolderPasswordGoesIntoTheSameWriteAsTheDevice() {
        val defaults = json("""{"id":"","type":"sendreceive","devices":[],"paused":false}""")
        val folder = newFolderConfig(defaults, FolderOffer("media", "Media", peer), "/x", password = "secret")
        assertEquals(
            json("""[{"deviceID":"$peer","encryptionPassword":"secret"}]"""),
            folder["devices"],
        )
        val existing = json("""{"id":"media","devices":[{"deviceID":"$phone"},{"deviceID":"$peer","encryptionPassword":"old","introducedBy":""}]}""")
        assertEquals(
            json("""[{"deviceID":"$phone"},{"deviceID":"$peer","encryptionPassword":"new","introducedBy":""}]"""),
            folderDevicesPatch(existing, peer, "new")["devices"],
        )
        // The same password leaves the device list unchanged (C27).
        assertEquals(existing.jsonObject["devices"], folderDevicesPatch(existing, peer, "old")["devices"])
        assertEquals(json("""{"untrusted":true}"""), untrustedDevicePatch())
    }

    @Test
    fun aDeviceIsMarkedUntrustedOnlyWhenEveryFolderSharedWithItHasAPassword() {
        fun config(plainPassword: String) = parseConfig(
            json(
                """
                {"devices":[{"deviceID":"$peer","name":"nas"}],
                 "folders":[{"id":"plain","path":"/a","devices":[{"deviceID":"$peer","encryptionPassword":"$plainPassword"}]},
                            {"id":"secret","path":"/b","devices":[{"deviceID":"$peer","encryptionPassword":"pw"}]},
                            {"id":"other","path":"/c","devices":[{"deviceID":"$phone"}]}]}
                """,
            ),
        )
        // A plain folder would be unshared by Syncthing if the device became untrusted.
        assertFalse(canMarkUntrusted(config(""), peer))
        assertTrue(canMarkUntrusted(config("pw2"), peer))
        assertFalse(canMarkUntrusted(config("pw2"), "UNKNOWN"))
    }

    @Test
    fun acceptedFolderIsReceiveOnlyAndPaused() {
        val defaults = json("""{"id":"","label":"","path":"~","type":"sendreceive","devices":[],"paused":false,"minDiskFree":{"value":1,"unit":"%"},"rescanIntervalS":3600}""")
        val folder = newFolderConfig(defaults, FolderOffer("e2e-media", "E2E Media", peer), "/data/folders/e2e-media")
        assertEquals("e2e-media", folder.str("id"))
        assertEquals("E2E Media", folder.str("label"))
        assertEquals("/data/folders/e2e-media", folder.str("path"))
        assertEquals("receiveonly", folder.str("type"))
        assertEquals("true", folder["paused"]!!.jsonPrimitive.content)
        assertEquals(defaults.jsonObject["minDiskFree"], folder["minDiskFree"]) // other defaults kept
        assertEquals(peer, folder["devices"]!!.jsonArray.single().jsonObject.str("deviceID"))
        assertEquals("0", folder["rescanIntervalS"]!!.jsonPrimitive.content)
        assertEquals("false", folder["fsWatcherEnabled"]!!.jsonPrimitive.content)
        assertEquals("true", folder["ignorePerms"]!!.jsonPrimitive.content)
        assertEquals("0", folder["maxConflicts"]!!.jsonPrimitive.content)
    }

    @Test
    fun newDeviceKeepsDiscoveryDefaultsAndDisablesSyncthingAutoAccept() {
        val device = newDeviceConfig(json("""{"deviceID":"","name":"","addresses":["dynamic"],"autoAcceptFolders":true}"""), peer)
        assertEquals(peer, device.str("deviceID"))
        assertEquals(JsonArray(listOf(JsonPrimitive("dynamic"))), device["addresses"])
        assertEquals(JsonPrimitive(false), device["autoAcceptFolders"])
    }

    @Test
    fun ignoredFoldersAreReadAndOneIsTakenOut() {
        val device = json("""{"deviceID":"$peer","ignoredFolders":[{"id":"a","label":"Films"},{"id":"b","label":""}]}""")
        val config = parseConfig(json("""{"devices":[$device],"folders":[]}"""))
        assertEquals(listOf(IgnoredFolder("a", "Films"), IgnoredFolder("b", "b")), config.devices.single().ignoredFolders)
        assertEquals(listOf("b"), stopIgnoringFolderPatch(device, "a")!!["ignoredFolders"]!!.jsonArray.map { it.jsonObject.str("id") })
        assertEquals(null, stopIgnoringFolderPatch(device, "c"))
    }

    @Test
    fun ignoringAFolderAddsItOnceToTheDevice() {
        val now = Instant.parse("2026-11-14T18:00:00Z")
        val offer = FolderOffer("e2e-media", "E2E Media", peer)
        val device = json("""{"deviceID":"$peer","ignoredFolders":[{"time":"2026-01-01T00:00:00Z","id":"old","label":"Old"}]}""")
        val patch = ignoreFolderPatch(device, offer, now)
        val ignored = patch["ignoredFolders"]!!.jsonArray.map { it.jsonObject.str("id") }
        assertEquals(listOf("old", "e2e-media"), ignored)
        val again = ignoreFolderPatch(JsonObject(device.jsonObject + patch), offer, now)
        assertEquals(listOf("old", "e2e-media"), again["ignoredFolders"]!!.jsonArray.map { it.jsonObject.str("id") })
        assertFalse(ignoreFolderPatch(json("""{"deviceID":"$peer"}"""), offer, now)["ignoredFolders"]!!.jsonArray.isEmpty())
    }

    @Test
    fun folderDevicesPatchKeepsTheDevicesAFolderHas() {
        val third = "AAAAAAA-BBBBBBB-CCCCCCC-DDDDDDD-EEEEEEE-FFFFFFF-GGGGGGG-HHHHHHH"
        val folder = json("""{"id":"e2e-media","devices":[{"deviceID":"$phone","introducedBy":""},{"deviceID":"$peer","introducedBy":""}]}""")
        val patch = folderDevicesPatch(folder, third)
        assertEquals(listOf(phone, peer, third), patch["devices"]!!.jsonArray.map { it.jsonObject.str("deviceID") })
        // The existing entries are kept whole, and a known device is not added twice.
        assertEquals(folder.jsonObject["devices"]!!.jsonArray[1], patch["devices"]!!.jsonArray[1])
        assertEquals(2, folderDevicesPatch(folder, peer)["devices"]!!.jsonArray.size)
    }

    @Test
    fun pausedFoldersAreParsed() {
        val config = parseConfig(json("""{"folders":[{"id":"a","path":"/x/a","paused":true,"devices":[]},{"id":"b","path":"/x/b"}],"devices":[]}"""))
        assertEquals(listOf(true, false), config.folders.map { it.paused })
    }

    private fun JsonObject.str(key: String) = this[key]!!.jsonPrimitive.content
}
