package app.tether.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [SecureSession.openLenient]: what a packet transport that duplicates, loses or damages records (an iPhone 17 to a
 * OnePlus Nord N100 over L2CAP, 2026-12-05) may cost, and what it must never allow (protocol §4).
 */
class LenientSessionTest {
    private val a = ByteArray(32) { it.toByte() }
    private val b = ByteArray(32) { (it + 100).toByte() }
    private val sender = SecureSession(a, b)
    private val receiver = SecureSession(b, a)

    private fun rec(i: Int) = sender.seal(Proto.CH_CONTROL, byteArrayOf(i.toByte()))
    private fun ok(o: SecureSession.Opened) = o as SecureSession.Opened.Ok
    private fun why(o: SecureSession.Opened) = (o as SecureSession.Opened.Dropped).why

    @Test fun aDuplicateIsDroppedAndChangesNothing() {
        val r0 = rec(0); val r1 = rec(1)
        assertEquals(0L, ok(receiver.openLenient(r0)).skipped)
        assertEquals("duplicate", why(receiver.openLenient(r0)))
        assertEquals(1L, receiver.recvCounter)
        assertArrayEquals(byteArrayOf(1), ok(receiver.openLenient(r1)).payload)
    }

    @Test fun aMissingRecordIsCountedAndTheNextOneTaken() {
        val r0 = rec(0); rec(1); val r2 = rec(2)
        ok(receiver.openLenient(r0))
        val o = ok(receiver.openLenient(r2))
        assertEquals(1L, o.skipped)
        assertArrayEquals(byteArrayOf(2), o.payload)
        assertEquals(3L, receiver.recvCounter)
    }

    @Test fun aDamagedRecordIsDroppedAndTheStreamGoesOn() {
        val r0 = rec(0); val r1 = rec(1)
        val bad = Record(r0.kind, r0.body.copyOf().also { it[12] = (it[12].toInt() xor 1).toByte() })
        assertEquals("auth failed", why(receiver.openLenient(bad)))
        assertEquals("nothing advanced", 0L, receiver.recvCounter)
        assertEquals(0L, ok(receiver.openLenient(r0)).skipped)
        assertArrayEquals(byteArrayOf(1), ok(receiver.openLenient(r1)).payload)
    }

    @Test fun nothingIsEverAcceptedTwiceOrUnauthenticated() {
        val rs = (0 until 5).map { rec(it) }
        ok(receiver.openLenient(rs[4]))   // records 0-3 lost
        for (r in rs) assertEquals("replayed after a jump", "duplicate", why(receiver.openLenient(r)))
        // A forged record far ahead (a counter only, no key): rejected, and it moves nothing.
        val forged = Record(Kind.SEALED, Bytes.be64(1000) + ByteArray(40))
        assertEquals("auth failed", why(receiver.openLenient(forged)))
        assertEquals(5L, receiver.recvCounter)
        // A counter no live peer reaches: never taken.
        assertEquals("auth failed", why(receiver.openLenient(Record(Kind.SEALED, Bytes.be64(1L shl 32) + ByteArray(40)))))
        assertTrue(why(receiver.openLenient(Record(Kind.HELLO, ByteArray(40)))).contains("not sealed"))
    }

    @Test fun strictOpenIsUnchanged() {
        val r0 = rec(0); val r1 = rec(1)
        try { receiver.open(r1); throw AssertionError("a gap must fail strictly") } catch (e: SessionException) {
            assertEquals("counter mismatch: expected 0 got 1", e.message)
        }
        receiver.open(r0)
    }
}
