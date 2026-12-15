package app.avoska.diagnostics

import java.io.File
import java.time.Duration
import org.junit.Assert.assertEquals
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
        fun open() = EventStore(file) { now }
        fun EventStore.log(range: IntRange) = range.forEach { append(DiagnosticEvent(now, "tag", "event $it")) }
        fun messages(range: IntRange) = range.map { "event $it" }

        // A quiet phone keeps old events: there are no 1000 newer ones.
        open().log(1..600)
        now += 8 * day
        open().log(601..1200)
        assertEquals(messages(201..1200), open().read().map { it.message })

        // A busy week keeps more than 1000, and the expired events leave the file.
        now += 6 * day
        open().log(1201..2400)
        assertEquals(messages(601..2400), open().read().map { it.message })
        assertEquals("event 201", file.readLines().first().substringAfterLast('\t'))

        // A flood stays bounded and loses the oldest events first.
        open().log(2401..14_000)
        assertEquals(messages(4001..14_000), open().read().map { it.message })
        assertTrue(file.readLines().size <= 11_000)
    }

    @Test
    fun storesOneRedactedLinePerEvent() {
        val store = EventStore(File(folder.root, "events.log")) { now }
        store.append(DiagnosticEvent(now, "tag", "first\n\tline"))
        store.append(DiagnosticEvent(now, "tag", "password: secret"))
        assertEquals(listOf(DiagnosticEvent(now, "tag", "first line")), store.read())
    }
}
