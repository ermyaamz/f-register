package app.tether.link

import app.tether.core.Bytes
import app.tether.core.Kind

/**
 * What a session on a packet transport ([Transport.packets], L2CAP) does with a record that arrives damaged, twice or
 * not at all, as pure rules [Connection] applies (protocol §4).
 *
 * A Bluetooth (HCI) capture on a OnePlus Nord N100 (Android 11) linked to an iPhone 17 (2026-12-05) showed what reached
 * the phone's Bluetooth host: whole records duplicated, missing or damaged, about 11 a minute during calls (from the
 * iPhone's sending or the phone's controller: such a capture cannot tell). Each one
 * ended the session (strict counters), the iPhone linked again within half a second, and its call audio started over:
 * the far end heard the iPhone in fragments. A record is now dropped instead ([app.tether.core.SecureSession.openLenient]);
 * after one that failed (whose length may be wrong too) everything waiting is dropped, and later reads are skipped until
 * one starts like a sealed record at about the expected counter ([plausible]). More than [budget] drops within
 * [windowMs] still end the session: a link that bad gains nothing from being kept.
 */
class LinkDamage(private val budget: Int = 30, private val windowMs: Long = 10_000) {
    /** Records dropped (damaged, duplicate) and records that never arrived, this session. */
    var dropped = 0; private set
    var lost = 0L; private set
    /** True after a damaged record until a read starts like a record again. */
    var resyncing = false; private set
    private val times = ArrayDeque<Long>()

    /** A record dropped at [now] ([damaged]: anything but a duplicate, so the stream must find its place again). */
    fun drop(now: Long, damaged: Boolean): Boolean {
        dropped++
        if (damaged) resyncing = true
        times.addLast(now)
        while (times.isNotEmpty() && times.first() < now - windowMs) times.removeFirst()
        return times.size <= budget
    }

    /** Gaps seen this session (one gap may be several records: [lost]). */
    var gaps = 0; private set

    /** An authentic record arrived, [skipped] records after the last one. */
    fun ok(skipped: Long) { lost += skipped; if (skipped > 0) gaps++; resyncing = false }

    /** The link log gets the first few drops of a session, then every 20th. */
    fun logs(): Boolean = dropped <= 3 || dropped % 20 == 0

    /** The same for gaps, checked right after [ok]. */
    fun logsLoss(): Boolean = gaps <= 3 || gaps % 20 == 0

    /**
     * Whether [head] (the first [HEAD] bytes of a record) can be a sealed record of this session: a length that holds a
     * counter and a tag, the sealed kind, and a counter (never negative) within [AHEAD] of [expected] (duplicates below
     * it, lost records above it). Checked as soon as a record's first bytes are here, so a damaged length never holds up the records after
     * it, and at the start of each read while resyncing.
     */
    fun plausible(head: ByteArray, expected: Long): Boolean {
        if (head.size < HEAD) return false
        val len = ((head[0].toInt() and 0xff) shl 8) or (head[1].toInt() and 0xff)
        if (len < 1 + 8 + 16 + 1 || (head[2].toInt() and 0xff) != Kind.SEALED) return false
        val ctr = Bytes.readBe64(head, 3)
        // A counter with its top bit set reads negative: never a counter of this session (they stay below 2^32).
        return ctr >= 0 && ctr >= expected - AHEAD && ctr <= expected + AHEAD
    }

    companion object {
        /** Length, kind and counter. */
        const val HEAD = 11
        /** How far a plausible record's counter may be from the expected one (duplicates, lost records; ~5 s of audio). */
        const val AHEAD = 256L
    }
}
