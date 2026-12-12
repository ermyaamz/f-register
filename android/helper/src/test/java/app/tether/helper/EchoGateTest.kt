package app.tether.helper

import kotlin.math.PI
import kotlin.math.log10
import kotlin.math.sin
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** #76: the client's own voice in the captured downlink is cut, the far end is not, and a phone without echo is left alone. */
class EchoGateTest {
    private val rate = 16000
    private val frame = rate / 50

    /** Speech-like: syllables of 80–250 ms with pauses, each a noisy tone at its own level. */
    private fun talker(seed: Int, seconds: Int, level: Double, talking: (Int) -> Boolean): ShortArray {
        val rnd = Random(seed)
        val out = ShortArray(rate * seconds)
        var t = 0
        while (t < out.size) {
            val syl = rate * (80 + rnd.nextInt(170)) / 1000
            val gap = rate * (30 + rnd.nextInt(200)) / 1000
            val amp = level * (0.3 + rnd.nextDouble() * 0.7)
            val f = 150.0 + rnd.nextInt(250)
            for (i in 0 until syl) {
                val k = t + i
                if (k >= out.size) break
                if (!talking(k / rate)) continue
                val env = sin(PI * i / syl)
                out[k] = (amp * env * (sin(2 * PI * f * k / rate) + 0.3 * (rnd.nextDouble() - 0.5))).toInt().toShort()
            }
            t += syl + gap
        }
        return out
    }

    private class Run(val gate: EchoGate, val out: ShortArray)

    /**
     * The call as the helper sees it: [up] written to the track 40 ms ahead of its playing, the capture = [far] plus
     * [echoGain] × what was played [delayMs] before; the play position reported in 10 ms steps.
     */
    private fun run(up: ShortArray, far: ShortArray, echoGain: Double, delayMs: Int, wander: (Int) -> Int = { 0 }): Run {
        val gate = EchoGate(rate)
        val d = rate * delayMs / 1000
        val ahead = rate * 40 / 1000
        var written = 0
        val out = ShortArray(far.size)
        var t = 0
        while (t + frame <= far.size) {
            val until = minOf(up.size, t + frame + ahead)
            if (until > written) { gate.reference(up.copyOfRange(written, until)); written = until }
            val dd = d + rate * wander(t) / 1000
            val buf = ShortArray(frame) { i ->
                val k = t + i
                val e = if (k - dd >= 0) echoGain * up[k - dd] else 0.0
                (far[k] + e).toInt().coerceIn(-32768, 32767).toShort()
            }
            val played = (t + frame).toLong() / (rate / 100) * (rate / 100)
            gate.process(buf, frame, played)
            buf.copyInto(out, t)
            t += frame
        }
        return Run(gate, out)
    }

    private fun db(s: ShortArray, from: Int, to: Int): Double {
        var e = 0.0; for (i in from until to) e += s[i].toDouble() * s[i]
        return 10 * log10(e / (to - from) + 1.0)
    }

    @Test fun theClientsVoiceComingBackIsCut() {
        val secs = 20
        val up = talker(1, secs, 6000.0) { it % 6 < 4 }            // the client talks 4 s of every 6
        val far = talker(2, secs, 5000.0) { it % 6 >= 4 }          // the far end answers in the other 2
        val r = run(up, far, echoGain = 0.7, delayMs = 120)
        assertTrue("found", r.gate.engaged)
        assertEquals("delay 120 ms", 12.0, r.gate.lag.toDouble(), 1.0)
        // The last client turn (12–16 s): what is left of the echo, against the echo as it came in.
        val withEcho = run(up, ShortArray(far.size), echoGain = 0.7, delayMs = 120).out
        val raw = ShortArray(far.size) { i -> if (i - 1920 >= 0) (0.7 * up[i - 1920]).toInt().toShort() else 0 }
        val cut = db(raw, rate * 12, rate * 16) - db(withEcho, rate * 12, rate * 16)
        assertTrue("echo turned down by ${"%.1f".format(cut)} dB", cut >= 15)
        // The far end's own turn (16–18 s) passes untouched apart from a few edge blocks.
        val farLeft = db(far, rate * 16, rate * 18) - db(r.out, rate * 16, rate * 18)
        assertTrue("far end kept (lost ${"%.1f".format(farLeft)} dB)", farLeft < 1.0)
    }

    @Test fun theFarEndTalkingOverTheEchoStillPasses() {
        val secs = 16
        val up = talker(3, secs, 4000.0) { true }
        val far = talker(4, secs, 12000.0) { it >= 10 }            // double talk from 10 s, far end clearly louder
        val r = run(up, far, echoGain = 0.5, delayMs = 80)
        assertTrue(r.gate.engaged)
        val kept = db(r.out, rate * 11, rate * 16) - db(far, rate * 11, rate * 16)
        assertTrue("far end over the echo kept (${"%.1f".format(kept)} dB)", kept > -3.0)
    }

    /** Underruns move the echo's delay by a few milliseconds now and then (the A05s: ~3 a second in a long call). */
    @Test fun anEchoWhoseDelayWandersIsStillCut() {
        val secs = 20
        val up = talker(10, secs, 6000.0) { it % 6 < 4 }
        val rnd = Random(11)
        val steps = IntArray(secs * 4) { rnd.nextInt(-15, 16) }
        val wander = { t: Int -> steps[t / (rate / 4)] }
        val r = run(up, ShortArray(up.size), echoGain = 0.8, delayMs = 150, wander = wander)
        assertTrue(r.gate.engaged)
        val raw = ShortArray(up.size) { i -> val dd = rate * 150 / 1000 + rate * wander(i - i % frame) / 1000; if (i - dd >= 0) (0.8 * up[i - dd]).toInt().toShort() else 0 }
        val cut = db(raw, rate * 12, rate * 16) - db(r.out, rate * 12, rate * 16)
        assertTrue("echo turned down by ${"%.1f".format(cut)} dB", cut >= 12)
    }

    @Test fun noEchoNoChange() {
        val secs = 30
        val up = talker(5, secs, 6000.0) { it % 6 < 4 }
        val far = talker(6, secs, 5000.0) { it % 6 >= 4 }
        val r = run(up, far, echoGain = 0.0, delayMs = 120)
        assertFalse("never engaged (r ${r.gate.bestR})", r.gate.engaged)
        assertEquals(0, r.gate.cutBlocks)
        assertTrue("the capture is untouched", far.contentEquals(r.out))
    }

    @Test fun bothTalkingAllTheTimeWithoutEchoIsNotAnEcho() {
        val up = talker(7, 30, 6000.0) { true }
        val far = talker(8, 30, 6000.0) { true }
        val r = run(up, far, echoGain = 0.0, delayMs = 0)
        assertFalse(r.gate.engaged)
    }

    @Test fun aTrackWithoutAPlayPositionIsLeftAlone() {
        val g = EchoGate(rate)
        val b = ShortArray(frame) { 1000 }
        g.reference(b)
        g.process(b, frame, -1)
        assertTrue(b.all { it.toInt() == 1000 })
        assertEquals(0, g.cutBlocks)
    }

    @Test fun figures() {
        val up = talker(9, 12, 6000.0) { true }
        val r = run(up, ShortArray(up.size), echoGain = 0.5, delayMs = 200)
        val j = r.gate.json()
        assertTrue(j.getBoolean("found"))
        assertEquals(200.0, j.getInt("lagMs").toDouble(), 10.0)
        assertEquals(20 * log10(0.5), j.getDouble("levelDb"), 2.0)
        assertTrue(j.getInt("cutMs") > 0)
    }
}
