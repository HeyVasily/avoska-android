package app.avoska.diagnostics

import java.io.File
import java.io.IOException
import java.time.Duration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class EventStoreTest {
    @get:Rule val folder = TemporaryFolder()

    private val day = Duration.ofDays(1).toMillis()
    private var now = 1_800_000_000_000L

    @Test
    fun keepsSevenDaysOrTheNewestThousandEventsInOrderAcrossRestarts() {
        val file = File(folder.root, "events.log")
        fun open() = EventStore(file, FILE_BYTES) { now }
        fun EventStore.log(range: IntRange) = range.forEach { append(DiagnosticEvent(now, "tag", "event $it")) }
        fun messages(range: IntRange) = range.map { "event $it" }

        // A quiet phone keeps old events: there are no 1000 newer ones.
        open().log(1..600)
        now += 8 * day
        open().log(601..1200)
        assertEquals(messages(201..1200), open().read().map { it.message })

        // A busy week keeps more than 1000.
        now += 6 * day
        open().log(1201..2400)
        assertEquals(messages(601..2400), open().read().map { it.message })

        // A flood stays bounded and loses the oldest events first.
        open().log(2401..14_000)
        val kept = open().read().map { it.message }
        assertTrue(kept.size >= 1000)
        assertEquals(messages(14_001 - kept.size..14_000), kept)
        assertTrue(folder.root.listFiles().orEmpty().sumOf { it.length() } <= 2 * FILE_BYTES)
    }

    @Test
    fun aNoticeStaysBesideItsMessageAndAnUnknownOneLeavesTheMessage() {
        val file = File(folder.root, "events.log")
        val notice = LogNotice(
            LogNotice.Kind.CHANGE_NOT_SENT, LogNotice.Subject.RENAME, LogNotice.Reason.NO_SPACE, folder = "media", amount = 3, free = 1,
        )
        // As release 0.8.0 wrote it, and as a later release may.
        file.writeText("$now\ttag\told\n$now\ttag\tnewer\t{\"kind\":\"LATER\"}\n")
        EventStore(file) { now }.append(DiagnosticEvent(now, "tag", "long ".repeat(1_000), notice))
        val events = EventStore(file) { now }.read()
        assertEquals(listOf(null, null, notice), events.map { it.notice })
        assertEquals(listOf("old", "newer"), events.take(2).map { it.message })
    }

    @Test
    fun tornAndOversizedEventsLeaveTheOthersReadable() {
        val file = File(folder.root, "events.log")
        val store = EventStore(file) { now }
        store.append(DiagnosticEvent(now, "tag", "Ü".repeat(100_000)))
        assertTrue(file.length() <= 1000)

        // A write that fails after its first bytes, then one that the end of the process cuts off.
        file.setReadOnly()
        assertThrows(IOException::class.java) { store.append(DiagnosticEvent(now, "tag", "lost")) }
        file.setWritable(true)
        file.appendText("$now\tnavigation\ttorn")
        store.append(DiagnosticEvent(now, "tag", "after a failed write"))
        file.appendText("$now\tnavigation\ttorn")
        EventStore(file) { now }.append(DiagnosticEvent(now, "tag", "after a restart"))
        assertEquals(listOf("after a failed write", "after a restart"), store.read().drop(1).map { it.message })
    }

    private companion object {
        const val FILE_BYTES = 128 * 1024
    }
}
