package app.avoska.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class EngineTraceTest {
    private class Recorder : EngineTrace {
        val decisions = mutableListOf<List<Any>>()
        override fun session(visible: Boolean, offline: Boolean, holds: Int, start: Boolean) {
            decisions += listOf(visible, offline, holds, start)
        }
    }

    @Test
    fun everySessionDecisionIsReportedBeforeItIsReturned() {
        val trace = Recorder()
        // Offline mode applied before the app becomes visible: no decision to start.
        assertNull(trace.decideSession(visible = false, offline = true, holds = 0, applied = "n"))
        assertNull(trace.decideSession(visible = true, offline = true, holds = 0, applied = "n"))
        assertEquals(listOf(listOf(false, true, 0, false), listOf(true, true, 0, false)), trace.decisions)

        // Visible and online, or held by a transfer in the background: a decision to start,
        // reported by the time the caller gets the options it starts with.
        assertEquals("n", trace.decideSession(visible = true, offline = false, holds = 0, applied = "n"))
        assertEquals(listOf(true, false, 0, true), trace.decisions.last())
        assertEquals("n", trace.decideSession(visible = false, offline = false, holds = 1, applied = "n"))
        assertEquals(listOf(false, false, 1, true), trace.decisions.last())
        assertEquals(4, trace.decisions.size)
    }

    @Test
    fun theDecisionIsSessionOptions() {
        val trace = Recorder()
        for (visible in listOf(false, true)) for (offline in listOf(false, true)) for (holds in 0..1) {
            val options = trace.decideSession(visible, offline, holds, "json")
            assertEquals(sessionOptions(visible, offline, holds, "json"), options)
            assertEquals(options != null, trace.decisions.last()[3])
        }
    }
}
