package app.avoska.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class EncryptionWatchTest {
    private val server = "SERVER1"
    private val computer = "COMPUTER"
    private fun connected(id: String) = SyncthingEvent("DeviceConnected", device = id)
    private fun disconnected(id: String) = SyncthingEvent("DeviceDisconnected", device = id)
    private fun confirmed(id: String) = SyncthingEvent("ClusterConfigReceived", device = id)
    private fun failure(text: String) = SyncthingEvent("Failure", text = text)

    @Test
    fun aFailureAfterConfirmationIsAttributedAndOutlivesTheDisconnect() {
        val watch = EncryptionWatch().reduce(
            listOf(
                connected(server), confirmed(server),
                failure("remote expects to exchange encrypted data, but is configured for plain data"), disconnected(server),
            ),
        )
        assertEquals(PasswordCheck.REQUIRED, watch.problems[server])
        assertEquals(PasswordCheck.REQUIRED, watch.reduce(listOf(connected(server))).problems[server])
        assertNull(watch.reduce(listOf(connected(server), confirmed(server))).problems[server])
    }

    @Test
    fun eachKnownTextHasItsResultAndOthersAreIgnored() {
        fun after(text: String) = EncryptionWatch().reduce(listOf(connected(server), failure(text))).problems[server]
        assertEquals(PasswordCheck.REQUIRED, after("remote expects to exchange encrypted data, but is configured for plain data"))
        assertEquals(PasswordCheck.REQUIRED, after("device is untrusted, but configured to receive plain data"))
        assertEquals(
            PasswordCheck.NOT_ENCRYPTED,
            after("remote expects to exchange plain data, but local data is encrypted (folder-type receive-encrypted)"),
        )
        assertNull(EncryptionWatch().reduce(listOf(connected(server), failure("something else"))).problems[server])
    }

    @Test
    fun anAnonymousFailureOnSeveralConnectionsMarksPossibleProblems() {
        val both = EncryptionWatch().reduce(
            listOf(connected(server), confirmed(server), connected(computer), failure("different encryption passwords used")),
        )
        assertEquals(mapOf(server to PasswordCheck.POSSIBLE, computer to PasswordCheck.POSSIBLE), both.problems)
        val one = both.reduce(listOf(confirmed(computer)))
        assertEquals(mapOf(server to PasswordCheck.POSSIBLE), one.problems)
    }
}
