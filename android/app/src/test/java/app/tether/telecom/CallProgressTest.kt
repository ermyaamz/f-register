package app.tether.telecom

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** `alerting` in an outgoing call's state (protocol §5) from the helper's precise call state (§6 INFO `precise`). */
class CallProgressTest {
    @Test fun noFieldUntilAPreciseStateWasSeenThenFalseUntilTheFarEndRings() {
        val p = CallProgress()
        assertNull("a phone without precise call state: clients fall back", p.alerting("c1", dialingOut = true, nowMs = 0))
        assertTrue(p.note("c1", "dialing", 100))
        assertEquals(false, p.alerting("c1", true, 100))
        assertFalse("the same again changes nothing", p.note("c1", "dialing", 200))
        assertTrue(p.note("c1", "alerting", 4000))
        assertEquals(true, p.alerting("c1", true, 4000))
        assertFalse("stays true", p.note("c1", "dialing", 4100))
        assertEquals(true, p.alerting("c1", true, 4100))
    }

    @Test fun onlyOnAnOutgoingCallBeforeItConnects() {
        val p = CallProgress()
        p.note("c1", "alerting", 0)
        assertNull(p.alerting("c1", dialingOut = false, nowMs = 0))
    }

    @Test fun otherStatesAreNotProgress() {
        val p = CallProgress()
        for (fg in listOf("active", "idle", "holding", "disconnected", "incoming", "unknown", "")) assertFalse(fg, p.note("c1", fg, 0))
        assertNull(p.alerting("c1", true, 0))
    }

    @Test fun aStateBeforeTelecomShowsTheCallIsKeptBriefly() {
        val p = CallProgress(earlyMs = 3000)
        assertFalse(p.note(null, "dialing", 1000))
        assertEquals(false, p.alerting("c1", true, 1500))
        assertNull("used once", p.alerting("c2", true, 1600))
        p.note(null, "alerting", 10_000)
        assertNull("too old", p.alerting("c3", true, 13_001))
        p.note(null, "alerting", 20_000)
        assertNull("never for the test line", p.alerting("t1", true, 20_100, adoptEarly = false))
        assertEquals(true, p.alerting("c4", true, 20_200))
        p.note(null, "dialing", 30_000)
        p.note(null, "idle", 30_100)
        assertNull("the call went away before Telecom showed it", p.alerting("c5", true, 30_200))
    }

    @Test fun anEndedCallIsForgotten() {
        val p = CallProgress()
        p.note("c1", "alerting", 0)
        p.forget("c1")
        assertNull(p.alerting("c1", true, 0))
    }

    @Test fun theTestLinesFakeProgress() {
        assertNull(FakeProgress.of(null))
        assertNull(FakeProgress.of("busy"))
        assertEquals(FakeProgress(300, 2000, 6000), FakeProgress.of("alerting"))
        assertEquals(FakeProgress(300, 3000, 7000), FakeProgress.of("alerting:3000"))
        assertEquals("bounded", FakeProgress(300, 20_000, 24_000), FakeProgress.of("alerting:999999"))
        assertEquals(FakeProgress(300, null, 6000), FakeProgress.of("silent"))
        assertEquals(FakeProgress(null, null, 6000), FakeProgress.of("none"))
    }
}
