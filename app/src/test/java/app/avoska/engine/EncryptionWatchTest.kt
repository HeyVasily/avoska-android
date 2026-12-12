package app.avoska.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class EncryptionWatchTest {
    private val server = "SERVER1"
    private val computer = "COMPUTER"
    private fun connected(id: String) = SyncthingEvent("DeviceConnected", device = id)
    private fun disconnected(id: String) = SyncthingEvent("DeviceDisconnected", device = id)
    private fun confirmed(id: String) = SyncthingEvent("ClusterConfigReceived", device = id, id = 1)
    private fun failure(text: String) = SyncthingEvent("Failure", text = text, id = 1)

    @Test
    fun aFailureMarksOnlyDevicesConnectedWithoutConfirmationAndOutlivesTheDisconnect() {
        val watch = EncryptionWatch().reduce(
            listOf(
                connected(computer), confirmed(computer),
                connected(server), failure("different encryption passwords used"), disconnected(server),
            ),
        )
        assertEquals(PasswordCheck.WRONG, watch.check(server, usesPassword = true))
        assertNull(watch.check(computer, usesPassword = false))
        // The reconnect with the same password logs nothing new: the mark stays (C27).
        assertEquals(PasswordCheck.WRONG, watch.reduce(listOf(connected(server))).check(server, usesPassword = true))
    }

    @Test
    fun eachKnownTextHasItsResultAndOthersAreIgnored() {
        fun after(text: String) = EncryptionWatch().reduce(listOf(connected(server), failure(text))).check(server, true)
        assertEquals(PasswordCheck.REQUIRED, after("remote expects to exchange encrypted data, but is configured for plain data"))
        assertEquals(PasswordCheck.REQUIRED, after("device is untrusted, but configured to receive plain data"))
        assertEquals(
            PasswordCheck.NOT_ENCRYPTED,
            after("remote expects to exchange plain data, but local data is encrypted (folder-type receive-encrypted)"),
        )
        assertNull(EncryptionWatch().reduce(listOf(connected(server), failure("something else"))).check(server, false))
    }

    @Test
    fun aSavedPasswordIsCheckingUntilTheDeviceConfirmsOrFailsAgain() {
        val wrong = EncryptionWatch().reduce(listOf(connected(server), failure("different encryption passwords used")))
        val saved = wrong.beginPasswordCheck(server, 0)
        assertEquals(PasswordCheck.CHECKING, saved.check(server, usesPassword = true))
        assertEquals(PasswordCheck.ACCEPTED, saved.reduce(listOf(connected(server), confirmed(server))).check(server, true))
        assertEquals(
            PasswordCheck.WRONG,
            saved.reduce(listOf(disconnected(server), connected(server), failure("different encryption passwords used"))).check(server, true),
        )
    }

    @Test
    fun severalUnconfirmedDevicesAreAllMarkedAndClearOneByOne() {
        val both = EncryptionWatch().reduce(listOf(connected(server), connected(computer), failure("different encryption passwords used")))
        val one = both.reduce(listOf(confirmed(computer)))
        assertEquals(PasswordCheck.WRONG, one.check(server, true))
        assertNull(one.check(computer, usesPassword = false))
        assertEquals(PasswordCheck.ACCEPTED, one.check(computer, usesPassword = true))
    }
}
