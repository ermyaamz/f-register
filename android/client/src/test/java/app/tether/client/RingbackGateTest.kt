package app.tether.client

import app.tether.client.calls.RingbackGate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The ringback rule (protocol §5 `Call.alerting`): the same cases as the iPhone's RingbackGateTests.swift. */
class RingbackGateTest {
    private fun dialed(at: Double = 0.0) = RingbackGate().apply { dialed(now = at) }

    @Test fun silentUntilThePhoneSaysTheFarEndRings() {
        val g = dialed()
        assertFalse("nothing before the phone reports the call", g.plays(now = 0.1))
        g.update("c1", "connecting", outgoing = true, alerting = null, now = 0.4)
        g.update("c1", "dialing", outgoing = true, alerting = false, now = 0.5)
        assertTrue(g.armed)
        assertFalse(g.plays(now = 0.5))
        assertFalse("the phone reports the progress: no fallback, silent as a real phone", g.plays(now = 8.0))
        g.update("c1", "dialing", outgoing = true, alerting = true, now = 8.8)
        assertTrue("ALERTING: ringback", g.plays(now = 8.8))
        g.update("c1", "active", outgoing = true, alerting = null, now = 17.6)
        assertFalse(g.plays(now = 17.6))
        assertFalse(g.armed)
    }

    @Test fun aPhoneThatNeverSaysFallsBackAfterThreeSeconds() {
        assertEquals(3.0, RingbackGate.FALLBACK_SECONDS, 0.0)
        val g = dialed(at = 100.0)
        g.update("c1", "connecting", outgoing = true, alerting = null, now = 100.4)
        g.update("c1", "dialing", outgoing = true, alerting = null, now = 100.8)
        assertFalse(g.plays(now = 102.9))
        assertTrue("counted from the dial", g.plays(now = 103.0))
        assertTrue(g.plays(now = 109.0))
    }

    @Test fun aCallDialedOnThePhoneCountsFromItsFirstState() {
        val g = RingbackGate()
        assertFalse(g.plays(now = 50.0))
        g.update("c7", "dialing", outgoing = true, alerting = null, now = 10.0)
        assertFalse(g.plays(now = 12.9))
        assertTrue(g.plays(now = 13.0))
    }

    @Test fun alertingAlreadyTrueAtAReconnectPlaysAtOnce() {
        val g = RingbackGate()
        g.update("c2", "dialing", outgoing = true, alerting = true, now = 5.0)
        assertTrue(g.plays(now = 5.0))
    }

    @Test fun alertingStaysOnceTheFarEndRang() {
        val g = dialed()
        g.update("c1", "dialing", outgoing = true, alerting = true, now = 2.0)
        g.update("c1", "dialing", outgoing = true, alerting = false, now = 3.0)
        g.update("c1", "dialing", outgoing = true, alerting = null, now = 4.0)
        assertTrue(g.plays(now = 4.0))
    }

    @Test fun aLateFirstReportDoesNotStopAFallbackThatAlreadyPlays() {
        val g = dialed()
        g.update("c1", "dialing", outgoing = true, alerting = null, now = 0.5)
        assertTrue(g.plays(now = 3.5))
        g.update("c1", "dialing", outgoing = true, alerting = false, now = 3.5)
        assertTrue("no stop and restart", g.plays(now = 3.6))
        // An early first report does silence it.
        val h = dialed()
        h.update("c1", "dialing", outgoing = true, alerting = false, now = 2.9)
        assertFalse(h.plays(now = 3.5))
    }

    @Test fun repeatedDialingAfterTheFarEndWasHeardStaysSilent() {
        // #64: a repeated "dialing" after the far end became audible switched the local ringback on over its audio.
        val g = dialed()
        g.update("c1", "dialing", outgoing = true, alerting = true, now = 1.0)
        assertTrue(g.plays(now = 1.0))
        g.farEndHeard()
        assertFalse(g.plays(now = 1.1))
        assertFalse("the far end is no longer watched", g.armed)
        g.update("c1", "dialing", outgoing = true, alerting = true, now = 2.0)
        g.update("c1", "connecting", outgoing = true, alerting = null, now = 3.0)
        assertFalse(g.plays(now = 9.0))
        // Without alerting info (fallback) likewise.
        val f = dialed()
        f.update("c1", "dialing", outgoing = true, alerting = null, now = 0.5)
        f.farEndHeard()
        f.update("c1", "dialing", outgoing = true, alerting = null, now = 4.0)
        assertFalse(f.plays(now = 9.0))
    }

    @Test fun repeatedDialingAfterActiveStaysSilent() {
        val g = dialed()
        g.update("c1", "dialing", outgoing = true, alerting = true, now = 1.0)
        g.update("c1", "active", outgoing = true, alerting = null, now = 2.0)
        g.update("c1", "dialing", outgoing = true, alerting = true, now = 2.1)
        assertFalse(g.plays(now = 2.2))
    }

    @Test fun theFarEndHeardBeforeThePhoneReportsTheCallStaysSilent() {
        val g = dialed()
        g.farEndHeard()
        g.update("c1", "dialing", outgoing = true, alerting = true, now = 1.0)
        assertFalse(g.plays(now = 5.0))
    }

    @Test fun aNewCallStartsAfresh() {
        val g = dialed()
        g.update("c1", "dialing", outgoing = true, alerting = true, now = 1.0)
        g.farEndHeard()
        g.update("c1", "ended", outgoing = true, alerting = null, now = 2.0)
        g.update("c2", "dialing", outgoing = true, alerting = false, now = 10.0)
        assertTrue(g.armed)
        assertFalse(g.plays(now = 10.0))
        g.update("c2", "dialing", outgoing = true, alerting = true, now = 12.0)
        assertTrue(g.plays(now = 12.0))
        // A new dial placed here, too.
        g.dialed(now = 20.0)
        assertNull(g.cid)
        assertNull(g.alerting)
        assertFalse(g.plays(now = 22.9))
        assertTrue(g.plays(now = 23.0))
    }

    @Test fun otherCallsAreIgnored() {
        val g = dialed()
        g.update("c1", "dialing", outgoing = true, alerting = true, now = 1.0)
        g.update("in", "ringing", outgoing = false, alerting = null, now = 2.0)        // call waiting
        g.update("old", "active", outgoing = true, alerting = null, now = 2.5)         // another call goes on
        g.update("old", "ended", outgoing = true, alerting = null, now = 2.6)
        assertEquals("c1", g.cid)
        assertTrue(g.plays(now = 3.0))
        val idle = RingbackGate()
        idle.update("in", "ringing", outgoing = false, alerting = null, now = 1.0)
        idle.update("in", "active", outgoing = false, alerting = null, now = 2.0)
        assertFalse(idle.armed)
        assertFalse(idle.plays(now = 9.0))
    }

    @Test fun theDialPlacedHereTakesTheFirstOutgoingCallReported() {
        // Reported for the first time already active (its earlier states were missed): no ringback for it.
        val g = dialed()
        g.update("c1", "active", outgoing = true, alerting = null, now = 4.0)
        assertEquals("c1", g.cid)
        assertFalse(g.plays(now = 5.0))
        // An incoming call does not take it.
        val h = dialed()
        h.update("in", "ringing", outgoing = false, alerting = null, now = 1.0)
        assertNull(h.cid)
        assertTrue(h.armed)
    }

    @Test fun stopForgetsTheCall() {
        val g = dialed()
        g.update("c1", "dialing", outgoing = true, alerting = true, now = 1.0)
        g.stop()
        assertNull(g.cid); assertNull(g.since); assertNull(g.alerting); assertFalse(g.done)
        assertFalse(g.plays(now = 2.0))
        assertFalse(g.armed)
    }

    @Test fun holdAndEndSilence() {
        for (state in listOf("holding", "ended")) {
            val g = dialed()
            g.update("c1", "dialing", outgoing = true, alerting = true, now = 1.0)
            g.update("c1", state, outgoing = true, alerting = null, now = 2.0)
            assertFalse(state, g.plays(now = 2.0))
        }
    }
}
