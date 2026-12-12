package app.tether.helper

import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sqrt

/**
 * The client's own voice coming back in the call's downlink capture (issue #76: Galaxy A05s, Snapdragon 680,
 * capture `intercept` with injection via `telephony_tx`, the phone's mic muted and far away: the iPhone user heard their
 * own voice). There the capture records what is injected into the call's uplink too, so whatever the client says is
 * sent straight back to it.
 *
 * The gate learns whether the captured downlink follows the injected uplink: per 10 ms block, the level of what the
 * inject track played L blocks ago (L = 0–40, up to 400 ms) against the level of what was captured now, correlated
 * over blocks where the uplink carried speech. A phone without the echo shows no such correlation (in a conversation
 * the far end is mostly quiet while the client talks, and never at a fixed delay) and the gate never acts. Once one
 * delay correlates strongly ([ON_R]), a captured block that is not clearly louder than the echo expected from the
 * uplink at that delay ([MARGIN_DB]) is turned down by [CUT_DB]: the echo goes, the far end talking over it still
 * passes. Levels, not samples: the injected stream reaches the capture through the phone's mixer with underruns
 * shifting it by a few milliseconds, which a sample-exact canceller would have to re-learn each time.
 *
 * Positions: the reference is indexed by the inject track's written position, the capture by the track's play
 * position when a block is captured, so a queue that grows or shrinks does not move the delay that is learnt.
 * One thread adds the reference ([reference]), another processes the capture ([process]); both lock this object.
 */
class EchoGate(rate: Int) {
    private val block = maxOf(1, rate / 100)
    private val ring = FloatArray(RING)
    private var written = 0L          // samples of reference seen
    private var acc = 0.0             // sum of squares of the block being filled
    private var accN = 0

    private val n = DoubleArray(MAX_LAG + 1)
    private val sx = DoubleArray(MAX_LAG + 1)
    private val sy = DoubleArray(MAX_LAG + 1)
    private val sxx = DoubleArray(MAX_LAG + 1)
    private val syy = DoubleArray(MAX_LAG + 1)
    private val sxy = DoubleArray(MAX_LAG + 1)

    /** Whether the echo was found and is being cut. */
    @Volatile var engaged = false; private set
    /** The delay that correlates best, in blocks of 10 ms (-1 before any speech). */
    @Volatile var lag = -1; private set
    /** Its correlation, and how much quieter the echo is than the injected voice (dB, ≤ 0 usually). */
    @Volatile var r = 0.0; private set
    @Volatile var levelDb = 0.0; private set
    /** Blocks of the capture turned down so far, and the highest correlation seen (for the call's figures). */
    @Volatile var cutBlocks = 0; private set
    @Volatile var bestR = 0.0; private set
    private var gain = 1.0
    private var hold = 0

    /** What the inject track was given, in order (the up thread, after each write). */
    @Synchronized fun reference(s: ShortArray, len: Int = s.size) {
        for (i in 0 until len) {
            val v = s[i].toDouble(); acc += v * v
            if (++accN == block) {
                ring[((written / block) % RING).toInt()] = db(acc / block).toFloat()
                written += block; acc = 0.0; accN = 0
            }
        }
    }

    /**
     * A frame just captured (the down thread, before it is sent), [played]: the inject track's play position now
     * (-1 when the track does not report it: the gate then stays out). Changes [buf] in place when the echo is cut.
     */
    @Synchronized fun process(buf: ShortArray, len: Int, played: Long) {
        if (played < 0 || len <= 0) return
        val blocks = len / block
        for (b in 0 until blocks) {
            val off = b * block
            var e = 0.0
            for (i in off until off + block) { val v = buf[i].toDouble(); e += v * v }
            val y = db(e / block)
            // The block captured (blocks - 1 - b) blocks before the frame's end, when the track had played about this far.
            val at = played / block - (blocks - 1 - b)
            learn(at, y)
            apply(buf, off, at, y)
        }
    }

    private fun refAt(index: Long): Float? {
        val have = written / block
        if (index < 0 || index >= have || index < have - RING) return null
        return ring[(index % RING).toInt()]
    }

    private fun learn(at: Long, y: Double) {
        // The far end talking over the echo says nothing about it: once found, such blocks are not learnt from
        // (they would wear the correlation down and lose the echo for the quiet that follows).
        if (engaged && lag >= 0 && y >= expectedEcho(at) + MARGIN_DB) return
        var best = -1; var bestCorr = -2.0
        for (l in 0..MAX_LAG) {
            val x = refAt(at - l)?.toDouble() ?: continue
            if (x < SPEECH_DB) continue
            n[l] = n[l] * KEEP + 1; sx[l] = sx[l] * KEEP + x; sy[l] = sy[l] * KEEP + y
            sxx[l] = sxx[l] * KEEP + x * x; syy[l] = syy[l] * KEEP + y * y; sxy[l] = sxy[l] * KEEP + x * y
        }
        for (l in 0..MAX_LAG) {
            if (n[l] < MIN_BLOCKS) continue
            val c = corr(l)
            if (c > bestCorr) { bestCorr = c; best = l }
        }
        if (best < 0) return
        lag = best; r = bestCorr; levelDb = (sy[best] - sx[best]) / n[best]
        bestR = max(bestR, bestCorr)
        if (!engaged && bestCorr >= ON_R) engaged = true
        else if (engaged && bestCorr < OFF_R) engaged = false
    }

    private fun corr(l: Int): Double {
        val m = n[l]
        val cov = sxy[l] / m - (sx[l] / m) * (sy[l] / m)
        val vx = sxx[l] / m - (sx[l] / m).let { it * it }
        val vy = syy[l] / m - (sy[l] / m).let { it * it }
        // A reference that barely varies (a steady tone) says nothing about an echo.
        if (vx < MIN_VAR || vy < MIN_VAR) return 0.0
        return cov / sqrt(vx * vy)
    }

    /** The loudest the echo can be around the learnt delay (±10 ms: the play position moves in steps), in dB. */
    private fun expectedEcho(at: Long): Double {
        var x = Double.NEGATIVE_INFINITY
        for (l in maxOf(0, lag - 1)..minOf(MAX_LAG, lag + 1)) refAt(at - l)?.let { x = max(x, it.toDouble()) }
        return x + levelDb
    }

    private fun apply(buf: ShortArray, off: Int, at: Long, y: Double) {
        var target = 1.0
        if (engaged && lag >= 0) {
            val echo = expectedEcho(at)
            if (echo - levelDb >= SPEECH_DB - 10 && y < echo + MARGIN_DB) hold = HOLD_BLOCKS
            if (hold > 0) { hold--; target = CUT; cutBlocks++ }
        }
        if (target == 1.0 && gain == 1.0) return
        // A ramp across the block: no click where the cut starts or ends.
        val from = gain
        for (i in 0 until block) {
            val g = from + (target - from) * (i + 1) / block
            buf[off + i] = (buf[off + i] * g).toInt().coerceIn(-32768, 32767).toShort()
        }
        gain = target
    }

    /** For the call's figures (helper stats `echo`). */
    @Synchronized fun json(): org.json.JSONObject = org.json.JSONObject()
        .put("found", bestR >= ON_R).put("engaged", engaged).put("lagMs", lag * 10).put("r", Math.round(bestR * 100) / 100.0)
        .put("levelDb", Math.round(levelDb)).put("cutMs", cutBlocks * 10)

    companion object {
        /** Blocks of reference kept: more than [MAX_LAG] plus the frame. */
        const val RING = 64
        /** The longest delay looked at, in 10 ms blocks. */
        const val MAX_LAG = 40
        /** Injected blocks at or above this level are speech (UplinkCheck.SPEECH_RMS = 300 → 49.5 dB). */
        val SPEECH_DB = 20 * log10(UplinkCheck.SPEECH_RMS)
        /** Forgetting per speech block: about 5 s of the client talking. */
        const val KEEP = 0.998
        /** Speech blocks (weighted) before a delay is judged: about 1.5 s of the client talking. */
        const val MIN_BLOCKS = 150.0
        const val ON_R = 0.7
        /** Let go only when the echo is clearly gone (another inject path, say): far end speech is not learnt from. */
        const val OFF_R = 0.3
        /** A captured block this much louder than the expected echo is the far end talking: it passes. */
        const val MARGIN_DB = 6.0
        /** The cut: -20 dB. */
        const val CUT = 0.1
        /** The cut lasts this many blocks after the echo was last expected (its tail). */
        const val HOLD_BLOCKS = 3
        private const val MIN_VAR = 4.0
        private fun db(meanSquare: Double) = 10 * log10(meanSquare + 1.0)
    }
}
