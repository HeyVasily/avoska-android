package app.avoska.transfer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RequestNoticeTest {
    @Test
    fun aRequestIsNewOnce() {
        val first = requestNotice(open = setOf("a"), notified = emptySet(), showing = emptySet())
        assertEquals(RequestNotice(setOf("a"), alert = true, notified = setOf("a")), first)
        // The next run, with the notification still there.
        assertEquals(RequestNotice(setOf("a"), alert = false, notified = setOf("a")), requestNotice(setOf("a"), setOf("a"), setOf("a")))
        // Dismissed, or cleared by opening Avoska.
        assertEquals(RequestNotice(emptySet(), alert = false, notified = setOf("a")), requestNotice(setOf("a"), setOf("a"), emptySet()))
    }

    @Test
    fun aProcessThatEndedBeforeSavingFindsTheRequestInTheNotification() {
        assertEquals(RequestNotice(setOf("a"), alert = false, notified = setOf("a")), requestNotice(setOf("a"), emptySet(), setOf("a")))
    }

    /** "a" was answered; the process ended after "b" was saved as shown and before the notification lost "a". */
    @Test
    fun aNotificationThatWasNotReplacedInTimeIsReplacedSilentlyByTheNextRun() {
        val notice = requestNotice(open = setOf("b"), notified = setOf("a", "b"), showing = setOf("b"))
        assertFalse(notice.alert)
        assertTrue(notice.replaces(showing = setOf("b"), outdated = true))
        assertFalse(notice.replaces(showing = setOf("b"), outdated = false))
    }

    @Test
    fun aNewRequestJoinsTheOnesStillShown() {
        assertEquals(
            RequestNotice(setOf("a", "b"), alert = true, notified = setOf("a", "b")),
            requestNotice(open = setOf("a", "b"), notified = setOf("a"), showing = setOf("a")),
        )
        assertEquals(
            RequestNotice(setOf("b"), alert = true, notified = setOf("a", "b")),
            requestNotice(open = setOf("a", "b"), notified = setOf("a"), showing = emptySet()),
        )
    }

    @Test
    fun aQuietRunTellsNothingNewKeepsTheNotificationAndForgetsNoRequest() {
        assertEquals(
            RequestNotice(setOf("a"), alert = false, notified = setOf("a")),
            requestNotice(open = setOf("a", "new"), notified = setOf("a", "answered"), showing = setOf("a", "answered"), quiet = true),
        )
        // The process ended before "a" was saved: the notification has told it.
        assertEquals(setOf("a"), requestNotice(setOf("a", "new"), emptySet(), setOf("a"), quiet = true).notified)
    }

    @Test
    fun anAnsweredOrWithdrawnRequestLeavesAndIsNewWhenItReturns() {
        val left = requestNotice(open = setOf("b"), notified = setOf("a", "b"), showing = setOf("a", "b"))
        assertEquals(RequestNotice(setOf("b"), alert = false, notified = setOf("b")), left)
        assertEquals(setOf("a", "b"), requestNotice(setOf("a", "b"), left.notified, left.shown).shown)
        assertEquals(RequestNotice(emptySet(), alert = false, notified = emptySet()), requestNotice(emptySet(), setOf("b"), setOf("b")))
    }
}
