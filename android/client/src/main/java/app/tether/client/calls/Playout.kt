package app.tether.client.calls

import java.util.Locale

/**
 * Playout buffer for decoded far-end audio, a port of TetherCore's PlayoutBuffer (same numbers, same tests):
 * - a short shortfall is concealed instead of dropping to silence and re-buffering: the last pitch period of the voice
 *   is repeated, held 10 ms and then faded out by 60 ms, and the audio that comes back is cross-faded in (2026-12-09:
 *   the last 10 ms looped before, a 100 Hz buzz in every gap); only ~100 ms without audio un-primes it;
 * - [target] is what must be queued when a frame comes in on time, so a frame as late as the arrival spread still finds
 *   10 ms queued (until 2026-12-09 the level just after the frame went in, 20 ms less: the owner's iPhone calls played
 *   20-30 ms under their target and concealed 0.5-3.8 % of every call without losing a frame);
 * - the level is steered in quiet frames (inaudible): above [target] a quiet frame is written short (clock drift,
 *   bursts, the delay a gap left behind); below it, while the far clock runs measurably slow, a quiet frame is written
 *   longer. Speech is never cut or stretched: after a stall (with Bluetooth tethering on, up to ~0.9 s, its frames then
 *   arriving in one burst) the backlog plays late and its delay goes in the following pauses; only a backlog over
 *   [MAX_BACKLOG_SECONDS] loses its oldest audio;
 * - [target] follows the spread of frame arrival times over the last ~10 s (up at once, down slowly), grows by 5 ms
 *   with every concealed gap (more after a real underrun) and shrinks after ~3 s clean, never below that spread.
 *   The spread is measured around the far clock's own rate (a drift line), so drift does not widen it; a stall's
 *   burst is left out of it (no buffer covers a stall, and it held the target at its maximum for ~10 s).
 * [push] runs on the decode thread, [pull] on the playback thread.
 */
class PlayoutBuffer(rate: Int, val hiPercentile: Double = 0.998) {
    private val rate = rate
    val minTarget = (rate * 0.03).toInt()     // 30 ms
    val maxTarget = (rate * 0.12).toInt()     // 120 ms
    @Volatile var target = (rate * 0.04).toInt(); private set   // start at 40 ms
    /** The most audio kept queued (samples, [MAX_BACKLOG_SECONDS]). */
    val maxBacklog = (rate * MAX_BACKLOG_SECONDS).toInt()
    private val ring = FloatArray((rate * (MAX_BACKLOG_SECONDS + 0.25)).toInt())   // the ceiling plus a frame never overwrites
    private var r = 0; private var w = 0; private var count = 0
    private val lock = Any()
    private var primed = false
    @Volatile var underruns = 0; private set
    @Volatile var trimmed = 0; private set
    /** Of [trimmed], samples that were not quiet frames (a backlog over [MAX_BACKLOG_SECONDS] cut from its oldest end). */
    @Volatile var speechTrimmed = 0; private set
    @Volatile var concealedSamples = 0; private set
    /** Samples added by writing quiet frames longer (the level was below target). */
    @Volatile var inserted = 0; private set
    private var cleanPulls = 0
    // Actual playout delay: the level at every pull once primed (playback thread).
    private var levelSum = 0.0; private var levelPulls = 0
    /** Mean samples queued when the playback thread took audio: the playout delay the listener had (beyond the output's own). */
    val meanBuffered: Double get() = synchronized(lock) { if (levelPulls > 0) levelSum / levelPulls else 0.0 }
    /** The far clock against ours from the arrival line (ppm; > 0: frames come faster than real time). */
    @Volatile var driftPpm = 0.0; private set
    /** Mean square of the quietest recent frames: what "quiet" is measured against (decode thread). */
    private var noiseFloor = 1e-6f
    // Concealment state, playback thread only: the newest 40 ms played ([hist]), and the pitch period repeated in a gap.
    private val histLen = (rate * 0.04).toInt()   // 40 ms: the longest pitch period searched (15 ms) plus a 10 ms window, and room
    private val hist = FloatArray(histLen)
    private val loop = FloatArray(histLen)
    private var period = 0; private var phase = 0
    private var concealRun = 0
    /** After an underrun the audio starts again from silence: faded in. */
    private var fadeIn = false

    // Arrival statistics (decode thread only): each frame's delay against an ideal 20 ms clock, last ~10 s.
    private val delays = DoubleArray(500)
    private val times = DoubleArray(500)
    private var delayCount = 0; private var delayNext = 0; private var sinceStats = 0
    private var firstArrival = 0L
    private var startupArrivals = 100
    private var expectedSamples = 0
    // Stall detection (decode thread): the last frame's time and delay in the window, and the delay before a stall
    // while its burst is still arriving.
    private var lastNoted = 0.0; private var lastDelay = 0.0
    private var stallBase: Double? = null
    /** The previous frame's arrival (ns), and whether the frames after a restart still come as one burst. */
    private var lastArrivalAt = 0L
    private var inRestartBurst = false
    /** Arrival statistics started again after a gap of seconds (or a reset). */
    @Volatile var arrivalRestarts = 0; private set

    /** Forgets the arrival window and the drift estimate; the next frames are measured as at a call's start (shorter). */
    private fun restartArrivals() {
        firstArrival = 0; expectedSamples = 0; delayCount = 0; delayNext = 0; sinceStats = 0
        lastNoted = 0.0; lastDelay = 0.0; stallBase = null
        driftPpm = 0.0
        startupArrivals = RESTART_SETTLE_FRAMES
        inRestartBurst = true
        arrivalRestarts++
    }
    /** The target the arrival statistics ask for (samples); [target] never shrinks below it and jumps up to it. */
    @Volatile var jitterFloor = (rate * 0.03).toInt(); private set
    /** Lost frames filled in by the decoder's concealment (pushed with `concealed`). */
    @Volatile var concealedFrames = 0; private set

    /** Samples queued right now (the playout delay beyond the output's own). */
    val buffered: Int get() = synchronized(lock) { count }
    val available: Int get() = buffered

    private fun writeLocked(src: FloatArray, n: Int) {
        for (i in 0 until n) {
            ring[w] = src[i]
            w = (w + 1) % ring.size
            if (count == ring.size) r = (r + 1) % ring.size else count++
        }
    }

    private fun readLocked(dst: FloatArray, n: Int): Int {
        val k = minOf(n, count)
        for (i in 0 until k) { dst[i] = ring[r]; r = (r + 1) % ring.size }
        count -= k
        return k
    }

    private fun skipLocked(n: Int) { val k = minOf(n, count); r = (r + k) % ring.size; count -= k }

    /**
     * Bends the newest queued samples toward src[from until from + n] (fewer when less is queued): the last of them
     * becomes the source's last, so audio that followed it joins on without a jump (a splice without a click).
     */
    private fun blendTailLocked(src: FloatArray, from: Int, n: Int) {
        val k = minOf(n, count)
        if (k <= 0) return
        for (i in 0 until k) {
            val g = (i + 1).toFloat() / k.toFloat()
            val p = (w - k + i + ring.size) % ring.size
            ring[p] = ring[p] * (1 - g) + src[from + n - k + i] * g
        }
    }

    private fun writeLocked(src: FloatArray, from: Int, n: Int) {
        for (i in 0 until n) {
            ring[w] = src[from + i]
            w = (w + 1) % ring.size
            if (count == ring.size) r = (r + 1) % ring.size else count++
        }
    }

    /**
     * Decode thread. [at]: when the frame came off the link (System.nanoTime); [missing]: frames lost just before this
     * one (they never come, so they do not count as late). [concealed]: decoder concealment standing in for a lost
     * frame (fills its place, is no arrival).
     */
    fun push(pcm: ShortArray, at: Long = System.nanoTime(), missing: Int = 0, concealed: Boolean = false) {
        if (concealed) { expectedSamples += pcm.size; concealedFrames++ } else noteArrival(pcm.size, missing, at)
        val f = FloatArray(pcm.size) { pcm[it] / 32768f }
        var energy = 0f
        for (x in f) energy += x * x
        energy /= maxOf(1, f.size).toFloat()
        noiseFloor = if (energy < noiseFloor) maxOf(energy, 1e-10f) else noiseFloor * 1.01f   // falls at once, rises ~2 dB/s
        val quiet = energy < 1e-3f && (energy < 1e-5f || energy < noiseFloor * 6)
        synchronized(lock) {
            val tgt = target
            // Steering in quiet frames only (never queued speech), against [target] queued before the frame plus the
            // frame: above that + 10 ms the frame is written short. Below it - 10 ms, while the far clock runs measurably
            // slow, it is written longer by repeating its end. Each splice bends the queue's end toward what followed in
            // the frame, so the next audio joins on without a click.
            var n = f.size
            val before = count
            var add = 0
            val want = tgt + f.size
            val splice = minOf(f.size, rate / 500)   // 2 ms
            if (quiet && before + n > want + minTarget / 3) n -= minOf(before + n - want, n)
            else if (quiet && primed && driftPpm < -SLOW_CLOCK_PPM && before + n + minTarget / 3 < want) add = maxOf(0, minOf(want - before - n, f.size - splice))
            if (n > 0) writeLocked(f, n)
            // The frame's end left out (or all of it): the queue ends as the frame ended.
            if (n < f.size) blendTailLocked(f, f.size - splice, splice)
            if (add > 0) {
                // Its last `add` samples again: the queue's end first bent toward what came before them.
                blendTailLocked(f, f.size - add - splice, splice)
                writeLocked(f, f.size - add, add)
            }
            var live = before + n + add
            var skip = f.size - n
            // A backlog beyond the ceiling (a stall of most of a second, then its frames in one burst) loses its oldest
            // audio. Below it nothing is cut from speech: every word still comes, a little late; the delay goes again
            // in the next pauses (quiet frames written short, above).
            var cut = 0
            val ceiling = maxOf(tgt + maxTarget, maxBacklog)
            if (live > ceiling) { cut = live - ceiling; skipLocked(cut); skip += cut; live = ceiling }
            if (!primed && live >= tgt) primed = true
            trimmed += skip
            speechTrimmed += cut
            inserted += add
        }
    }

    /** Playback thread: fills [out] (n samples); returns how many were real audio. */
    fun pull(out: FloatArray, n: Int = out.size): Int {
        val isPrimed: Boolean; val tgt: Int
        synchronized(lock) { isPrimed = primed; tgt = target }
        if (!isPrimed) { java.util.Arrays.fill(out, 0, n, 0f); return 0 }
        var level = 0
        // After a gap keep concealing until half the target is back: frames lost (not late) would otherwise leave
        // the buffer running on empty, and every small jitter spike would be another gap.
        val got = synchronized(lock) { level = count; if (concealRun > 0 && count < tgt / 2) 0 else readLocked(out, n) }
        if (got == n) {
            if (concealRun > 0) {
                // Back from concealment: cross-fade from the repeated period into the audio over 5 ms (no click, no dip).
                val fade = minOf(got, rate / 200)
                for (i in 0 until fade) {
                    val g = (i + 1).toFloat() / (fade + 1).toFloat()
                    out[i] = out[i] * g + nextConcealed() * (1 - g)
                }
            } else if (fadeIn) {
                val fade = minOf(got, rate / 200)
                for (i in 0 until fade) out[i] *= (i + 1).toFloat() / (fade + 1).toFloat()
            }
            concealRun = 0
            fadeIn = false
            remember(out, n)
            synchronized(lock) {
                levelSum += level.toDouble(); levelPulls++
                cleanPulls++
                // ~3 s clean: shrink, but not below what the arrival statistics ask for.
                if (cleanPulls > 300 && target > maxOf(minTarget, jitterFloor)) { target = maxOf(jitterFloor, target - minTarget / 6); cleanPulls = 0 }
            }
            return got
        }
        // Shortfall: repeat the voice's last pitch period (held 10 ms, faded out by 60 ms) instead of a hard gap. A new
        // gap also deepens the buffer a little (frames over Bluetooth arrive in bursts); it shrinks again after ~3 s
        // without a gap.
        if (concealRun == 0) {
            if (got > 0) remember(out, got)
            startConcealment()
            synchronized(lock) { target = minOf(maxTarget, target + rate / 200) }
        }
        for (i in got until n) out[i] = nextConcealed()
        synchronized(lock) {
            levelSum += level.toDouble(); levelPulls++
            concealedSamples += n - got
            cleanPulls = 0
            if (concealRun > rate / 10) {
                // ~100 ms with nothing: really out of audio. Re-buffer a little deeper.
                primed = false
                underruns++
                target = minOf(maxTarget, target + minTarget / 3)
                concealRun = 0
                fadeIn = true
            }
        }
        return got
    }

    /**
     * The pitch period of the newest audio played (5-15 ms, the lag that best repeats its last 10 ms) and the loop
     * repeated in the gap: that period, its end cross-faded (a quarter period) into what came before its start, so each
     * repeat joins the next without a jump. Playback thread; once per gap.
     */
    private fun startConcealment() {
        val minP = maxOf(1, rate / 200); val maxP = minOf(rate * 15 / 1000, histLen / 2)
        val win = minOf(rate / 100, histLen - maxP)
        var best = minP; var bestScore = -Float.MAX_VALUE
        for (p in minP..maxP) {
            var xy = 0f; var yy = 0f
            for (i in histLen - win until histLen) { val y = hist[i - p]; xy += hist[i] * y; yy += y * y }
            val score = if (yy > 0) xy / kotlin.math.sqrt(yy) else 0f
            if (score > bestScore) { bestScore = score; best = p }
        }
        period = best
        for (i in 0 until period) loop[i] = hist[histLen - period + i]
        val q = period / 4
        for (i in 0 until q) {
            val g = (i + 1).toFloat() / (q + 1).toFloat()
            loop[period - q + i] = hist[histLen - q + i] * (1 - g) + hist[histLen - period - q + i] * g
        }
        phase = 0
    }

    /** The next concealed sample: the loop, at full level for 10 ms, then fading to nothing by 60 ms. */
    private fun nextConcealed(): Float {
        val hold = rate / 100; val fade = rate / 20
        val g = if (concealRun < hold) 1f else maxOf(0f, 1 - (concealRun - hold).toFloat() / fade.toFloat())
        val x = if (period > 0) loop[phase] * g else 0f
        if (period > 0) phase = (phase + 1) % period
        concealRun++
        return x
    }

    /**
     * The delay of each frame against an ideal clock started by the first one; the spread of the last ~10 s (around a
     * drift line, from the 2nd percentile to [hiPercentile]) is how much the buffer must hold so the late frames are
     * still in time. Recomputed every 0.5 s; the target follows it up at once and down only by the clean-playout shrink.
     */
    private fun noteArrival(samples: Int, missing: Int, at: Long) {
        // No frame for seconds (a relink, a new session, the call's audio moved): a new stream as far as timing goes. The
        // old window would put a step of seconds between its halves (a huge fake drift) or leave every later frame out as
        // a stall's burst, so the arrival statistics start again (the target and the queued audio stay).
        val sinceLast = if (lastArrivalAt != 0L && at > lastArrivalAt) (at - lastArrivalAt) / 1e6 else 0.0
        lastArrivalAt = at
        if (sinceLast > RESTART_GAP_MS) { restartArrivals(); return }
        // After a restart, the burst a relink may deliver first (frames queued on the way) is no measure either.
        if (inRestartBurst) { if (sinceLast < BURST_SPACING_MS) return; inRestartBurst = false }
        // The first ~2 s are no measure of the link: the connection interval is still being shortened for the call.
        if (startupArrivals > 0) { startupArrivals--; return }
        if (firstArrival == 0L || at < firstArrival) { firstArrival = at; expectedSamples = 0; delayCount = 0; delayNext = 0; lastNoted = 0.0; stallBase = null }
        expectedSamples += missing * samples
        val t = (at - firstArrival).toDouble() / 1e6
        val d = t - expectedSamples.toDouble() * 1000 / rate.toDouble()
        expectedSamples += samples
        // A stall far longer than any buffer could cover (no frame for over STALL_MS, then its frames in one burst)
        // says nothing about the link's usual spread: its late frames are left out of the window.
        if (lastNoted > 0 && t - lastNoted > STALL_MS) stallBase = lastDelay
        lastNoted = t
        stallBase?.let { base ->
            // The burst: every frame later than the spread already covers (it ends with the first one in time).
            if (d > base + jitterFloor * 1000.0 / rate) return
            stallBase = null
        }
        lastDelay = d
        delays[delayNext] = d
        times[delayNext] = t
        delayNext = (delayNext + 1) % delays.size
        delayCount = minOf(delayCount + 1, delays.size)
        sinceStats++
        if (sinceStats < 25 || delayCount < 50) return
        sinceStats = 0
        val (spread, slope) = spread(times, delays, delayCount, hi = hiPercentile)
        driftPpm = -slope * 1e6
        val floor = minOf(maxTarget, maxOf(minTarget, ((spread + MARGIN_MS) * rate.toDouble() / 1000).toInt()))
        synchronized(lock) {
            jitterFloor = floor
            if (target < floor) target = floor
        }
    }

    /** The arrival window's residual delays (ms, around the drift line) at a few percentiles, for traces. Decode thread only. */
    fun arrivalSummary(): String {
        if (delayCount < 50) return "arrivals: $delayCount"
        val n = delayCount
        val slope = driftSlope(times, delays, n)
        val r = DoubleArray(n) { delays[it] - slope * times[it] }.also { it.sort() }
        fun p(q: Double) = r[minOf(n - 1, ((n - 1) * q).toInt())] - r[((n - 1) * 0.02).toInt()]
        return String.format(Locale.ROOT, "spread p50 %.0f p90 %.0f p99 %.0f p99.8 %.0f max %.0f ms (n %d, drift %.0f ppm)",
            p(0.5), p(0.9), p(0.99), p(0.998), p(1.0), n, -slope * 1e6)
    }

    private fun remember(out: FloatArray, n: Int) {
        val k = minOf(n, histLen)
        // Keep the newest 40 ms, in order, so concealment continues the waveform.
        if (k == histLen) System.arraycopy(out, n - k, hist, 0, k)
        else { System.arraycopy(hist, k, hist, 0, histLen - k); System.arraycopy(out, n - k, hist, histLen - k, k) }
    }

    /** Drops the queued audio and starts the arrival statistics again (decode thread). */
    fun reset() { synchronized(lock) { r = 0; w = 0; count = 0; primed = false; concealRun = 0; fadeIn = true }; restartArrivals() }

    companion object {
        /** A far clock slower than this (ppm) is made up for in quiet frames; the 10 s estimate wanders by up to ~800 ppm. */
        const val SLOW_CLOCK_PPM = 3000.0
        /** No frame for this long (ms) is a stall, not jitter (the arrival statistics leave its burst out). */
        const val STALL_MS = 250.0
        /** No frame for this long (ms) restarts the arrival statistics: a relink or a new session, not a stall. */
        const val RESTART_GAP_MS = 2000.0
        /** Frames closer together than this (ms) right after a restart are its burst and not measured. */
        const val BURST_SPACING_MS = 8.0
        /** Frames not measured after a restart (1 s). */
        const val RESTART_SETTLE_FRAMES = 50
        /** The most audio kept queued (s): beyond it the oldest is cut, speech or not. */
        const val MAX_BACKLOG_SECONDS = 0.8
        /** Room beyond the arrival spread: the playback thread takes 10 ms at a time. */
        const val MARGIN_MS = 10.0

        /** Percentile spread of [delays] around their drift line against [times] (ms), and the line's slope. */
        internal fun spread(times: DoubleArray, delays: DoubleArray, n: Int, lo: Double = 0.02, hi: Double): Pair<Double, Double> {
            val slope = driftSlope(times, delays, n)
            val r = DoubleArray(n) { delays[it] - slope * times[it] }
            r.sort()
            return Pair(r[minOf(n - 1, ((n - 1) * hi).toInt())] - r[((n - 1) * lo).toInt()], slope)
        }

        /**
         * ms of delay per ms of time; 0 for a window shorter than ~4 s (too short to tell drift from jitter). The slope
         * comes from the early frames (10th percentile) of each half of the window: late frames and stalls do not tilt it.
         */
        internal fun driftSlope(times: DoubleArray, delays: DoubleArray, n: Int): Double {
            if (n < 100) return 0.0
            val idx = (0 until n).sortedBy { times[it] }   // stable, as Swift's sort
            val t0 = times[idx.first()]; val t1 = times[idx.last()]
            if (t1 - t0 <= 4000) return 0.0
            fun early(part: List<Int>): Pair<Double, Double> {
                val d = part.map { delays[it] }.sorted()
                var s = 0.0
                for (i in part) s += times[i]
                return Pair(s / part.size, d[d.size / 10])
            }
            val a = early(idx.subList(0, n / 2)); val b = early(idx.subList(n / 2, n))
            return if (b.first > a.first) (b.second - a.second) / (b.first - a.first) else 0.0
        }
    }
}

/**
 * What this client does with a call state for a call it already hung up (the Android phone may still send states that
 * were on their way): drop them, ask again if the Android phone still reports the call 2 s later, forget after an end.
 * Port of TetherCore's HangUpGuard.
 */
class HangUpGuard {
    enum class Verdict { PASS, DROP, DROP_AND_RESEND }
    private val hungUp = HashMap<String, Long>()

    fun hungUp(cid: String, at: Long = System.currentTimeMillis()) { hungUp[cid] = at }
    fun reset() = hungUp.clear()
    operator fun contains(cid: String) = cid in hungUp

    fun check(cid: String, ended: Boolean, now: Long = System.currentTimeMillis()): Verdict {
        val t = hungUp[cid] ?: return Verdict.PASS             // any other call, including every new one
        // The end we wanted: let it close what is left, but keep the entry: Android reverts a hang-up the network is slow
        // to confirm to active after 5 s and ends it a moment later; the revert must not show the call again (2026-12-06).
        if (ended) return Verdict.PASS
        val age = now - t
        if (age > 30_000) { hungUp.remove(cid); return Verdict.DROP }   // give up asking; never resurrect it
        if (age > 2_000) { hungUp[cid] = now; return Verdict.DROP_AND_RESEND }
        return Verdict.DROP
    }
}

/**
 * A call answered here that the Android phone still reports ringing: the call.answer may have been lost (on L2CAP the
 * Android phone drops a damaged record and re-sends its calls' states afterwards, protocol §4). Ask again once the answer
 * is more than 2 s old, at most every 2 s, for 30 s; any other state ends it. Port of TetherCore's AnswerGuard.
 */
class AnswerGuard {
    private val answeredAt = HashMap<String, Long>()

    fun answered(cid: String, at: Long = System.currentTimeMillis()) { answeredAt[cid] = at }
    fun forget(cid: String) { answeredAt.remove(cid) }
    fun reset() = answeredAt.clear()
    operator fun contains(cid: String) = cid in answeredAt

    /** Whether to send call.answer again, for a state of [cid] ([stillRinging]: ringing here, not elsewhere, not ended). */
    fun shouldResend(cid: String, stillRinging: Boolean, now: Long = System.currentTimeMillis()): Boolean {
        val t = answeredAt[cid] ?: return false
        if (!stillRinging) { answeredAt.remove(cid); return false }
        val age = now - t
        if (age > 30_000) { answeredAt.remove(cid); return false }   // give up asking
        if (age > 2_000) { answeredAt[cid] = now; return true }
        return false
    }
}
