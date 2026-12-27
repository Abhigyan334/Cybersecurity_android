package dev.ldah.harness.p2p

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** D80: bounded reachability window (max 5 minutes, indicator bound to the initiator, no renewal). */
class ArmedWindowTest {
    private class Recorder : ArmedWindowAudit {
        val events = ArrayList<String>()
        override fun p2pArmOpened(deadlineMs: Long, budgetMs: Long, initiator: String) {
            events.add("opened:$initiator:$budgetMs:$deadlineMs")
        }

        override fun p2pArmClosed(reason: String, initiator: String, sessionWasOpen: Boolean) {
            events.add("closed:$reason:$initiator:$sessionWasOpen")
        }
    }

    @Test
    fun windowIsClampedToFiveMinutesAndBoundToTheInitiator() {
        var now = 1_000L
        val audit = Recorder()
        val window = ArmedWindow({ now }, audit)
        val deadline = window.open("controller", 10 * 60 * 1000L)
        assertEquals(ArmedWindow.MAX_WINDOW_MS, window.budgetMs)
        assertEquals(1_000L + ArmedWindow.MAX_WINDOW_MS, deadline)
        assertEquals("controller", window.initiator)
        assertTrue(window.isOpen)
        assertEquals(listOf("opened:controller:${ArmedWindow.MAX_WINDOW_MS}:$deadline"), audit.events)
        assertEquals(ArmedWindow.MAX_WINDOW_MS, window.remainingMs())
    }

    @Test
    fun requestedWindowShorterThanTheCapIsKeptAndClampedToTheMinimum() {
        var now = 500L
        val window = ArmedWindow({ now }, Recorder())
        window.open("controller", 12_000L)
        assertEquals(12_000L, window.budgetMs)
        assertEquals(12_500L, window.deadlineMs)
        window.close("test")
        window.open("controller", 10L)
        assertEquals(ArmedWindow.MIN_WINDOW_MS, window.budgetMs)
    }

    @Test
    fun noRenewalWhileOpenAndCloseHappensOnce() {
        var now = 100L
        val audit = Recorder()
        val window = ArmedWindow({ now }, audit)
        window.open("controller", 5_000L)
        var threw = false
        try {
            window.open("controller", 5_000L)
        } catch (e: IllegalArgumentException) {
            threw = true
        }
        assertTrue("open() while open must not renew the window", threw)
        assertEquals(1, audit.events.size)
        assertTrue(window.close("disarmed", sessionWasOpen = true))
        assertFalse(window.isOpen)
        assertFalse(window.close("again"))
        assertEquals(2, audit.events.size)
        assertEquals("closed:disarmed:controller:true", audit.events[1])
        // A fresh open after close is a new window (needs a fresh indicator from the caller).
        now = 600_000L
        window.open("controller", 9_000L)
        assertEquals(2, audit.events.count { it.startsWith("opened:") })
        assertEquals(3, audit.events.size)
    }

    @Test
    fun consumeIsSingleUseAndResetsOnlyWithANewWindow() {
        var now = 0L
        val window = ArmedWindow({ now }, Recorder())
        window.open("controller", 10_000L)
        assertFalse(window.isConsumed)
        assertTrue(window.consume())
        assertTrue(window.isConsumed)
        // D85: a successful bind consumes the arm; a second consume fails.
        assertFalse(window.consume())
        // A fresh window starts unconsumed.
        window.close(ArmedWindow.REASON_SESSION_ENDED, sessionWasOpen = true)
        window.open("controller", 10_000L)
        assertFalse(window.isConsumed)
        assertTrue(window.consume())
        // A closed window cannot be consumed.
        window.close(ArmedWindow.REASON_SESSION_ENDED, sessionWasOpen = true)
        assertFalse(window.consume())
    }

    @Test
    fun sessionEndedAndKnockFloodReasonsAreRecorded() {
        var now = 0L
        val audit = Recorder()
        val window = ArmedWindow({ now }, audit)
        window.open("controller", 10_000L)
        assertTrue(window.close(ArmedWindow.REASON_SESSION_ENDED, sessionWasOpen = true))
        assertEquals("closed:session_ended:controller:true", audit.events.last())
        now = 100L
        window.open("controller", 10_000L)
        assertTrue(window.close(ArmedWindow.REASON_KNOCK_FLOOD, sessionWasOpen = false))
        assertEquals("closed:knock_flood:controller:false", audit.events.last())
    }

    @Test
    fun windowAutoClosesAtTheDeadline() {
        var now = 0L
        val audit = Recorder()
        val window = ArmedWindow({ now }, audit)
        window.open("controller", 10_000L)
        now = 9_999L
        assertFalse(window.checkExpiry(sessionWasOpen = true))
        assertTrue(window.isOpen)
        assertEquals(1L, window.remainingMs())
        now = 10_000L
        assertTrue(window.checkExpiry(sessionWasOpen = true))
        assertFalse(window.isOpen)
        assertEquals("closed:window_expired:controller:true", audit.events.last())
        assertEquals(0L, window.remainingMs())
        assertFalse(window.checkExpiry())
    }
}
