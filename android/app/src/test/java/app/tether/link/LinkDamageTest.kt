package app.tether.link

import app.tether.core.Bytes
import app.tether.core.Kind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** [LinkDamage]'s pure rules: which record headers can start a record of this session, the drop budget, log pacing. */
class LinkDamageTest {
    private fun head(len: Int, kind: Int, ctr: Long) = byteArrayOf((len ushr 8).toByte(), len.toByte(), kind.toByte()) + Bytes.be64(ctr)

    @Test fun plausibleHeadersAreSealedLongEnoughAndNearTheExpectedCounter() {
        val d = LinkDamage()
        assertTrue(d.plausible(head(26, Kind.SEALED, 1000), 1000))
        assertTrue(d.plausible(head(200, Kind.SEALED, 1000 - LinkDamage.AHEAD), 1000))
        assertTrue(d.plausible(head(200, Kind.SEALED, 1000 + LinkDamage.AHEAD), 1000))
        assertFalse("too far behind", d.plausible(head(200, Kind.SEALED, 1000 - LinkDamage.AHEAD - 1), 1000))
        assertFalse("too far ahead", d.plausible(head(200, Kind.SEALED, 1000 + LinkDamage.AHEAD + 1), 1000))
        assertFalse("no room for a counter and a tag", d.plausible(head(25, Kind.SEALED, 1000), 1000))
        assertFalse("not sealed", d.plausible(head(200, Kind.HELLO, 1000), 1000))
        assertFalse("fewer than HEAD bytes", d.plausible(head(200, Kind.SEALED, 1000).copyOf(LinkDamage.HEAD - 1), 1000))
    }

    @Test fun aCounterWithItsTopBitSetIsNeverPlausible() {
        // Read as a signed Long it is negative, so near the start of a session it used to pass `>= expected - AHEAD`.
        val d = LinkDamage()
        assertFalse(d.plausible(head(200, Kind.SEALED, -1), 0))
        assertFalse(d.plausible(head(200, Kind.SEALED, -200), 10))
        assertTrue(d.plausible(head(200, Kind.SEALED, 0), 10))
    }

    @Test fun theBudgetCountsDropsWithinTheWindowOnly() {
        val d = LinkDamage(budget = 3, windowMs = 1000)
        assertTrue(d.drop(0, damaged = true)); assertTrue(d.drop(10, damaged = false)); assertTrue(d.drop(20, damaged = true))
        assertFalse("a fourth within the window ends the session", d.drop(30, damaged = true))
        val e = LinkDamage(budget = 3, windowMs = 1000)
        for (t in listOf(0L, 10L, 20L)) e.drop(t, damaged = true)
        assertTrue("the first ones left the window", e.drop(1500, damaged = true))
        assertEquals(4, e.dropped)
    }

    @Test fun aDuplicateDoesNotResyncAndAnAuthenticRecordEndsTheResync() {
        val d = LinkDamage()
        d.drop(0, damaged = false)
        assertFalse(d.resyncing)
        d.drop(1, damaged = true)
        assertTrue(d.resyncing)
        d.ok(2)
        assertFalse(d.resyncing)
        assertEquals(2L, d.lost)
        assertEquals(1, d.gaps)
    }

    @Test fun lossLinesArePacedLikeDropLines() {
        val d = LinkDamage()
        val logged = (1..60).count { d.ok(1); d.logsLoss() }
        assertEquals("the first three, then the 20th, 40th and 60th", 6, logged)
        d.ok(0)
        assertEquals("a record without a gap is not a gap", 60, d.gaps)
    }
}
