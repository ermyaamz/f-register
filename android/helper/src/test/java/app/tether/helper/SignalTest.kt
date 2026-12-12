package app.tether.helper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The measurements behind the self-test and the in-call checks: level (rms), the test tone and its detector
 * (Goertzel, the self-test's tone/base ratio), non-zero samples (the downlink "only zeros" verdict), the sample clocks
 * of the stats line and the downlink meter of the redirect guard.
 */
class SignalTest {
    @Test fun levelOfSilenceAToneAndAFullScaleSquare() {
        assertEquals(0.0, CallAudio.rms(ShortArray(320), 320), 0.0)
        assertEquals("no samples is no level, not a division by zero", 0.0, CallAudio.rms(ShortArray(0), 0), 0.0)
        val t = CallAudio.tone(1000.0, 16000, 1600, amp = 6000.0)
        assertEquals("a sine's rms is its amplitude / sqrt 2", 6000 / Math.sqrt(2.0), CallAudio.rms(t, t.size), 5.0)
        val square = ShortArray(100) { if (it % 2 == 0) 1000 else -1000 }
        assertEquals(1000.0, CallAudio.rms(square, square.size), 1e-9)
        assertEquals("only the first n samples count", 1000.0, CallAudio.rms(square + ShortArray(100), 100), 1e-9)
        assertTrue("speech level for the uplink check", CallAudio.rms(t, t.size) >= UplinkCheck.SPEECH_RMS)
    }

    @Test fun toneContinuesAcrossFrames() {
        val whole = CallAudio.tone(440.0, 16000, 640)
        val second = CallAudio.tone(440.0, 16000, 320, phase0 = 320)
        assertTrue(whole.copyOfRange(320, 640).contentEquals(second))
        assertEquals(0, CallAudio.tone(440.0, 16000, 1)[0].toInt())
    }

    @Test fun goertzelFindsTheToneAndNotOthers() {
        val rate = 16000
        val t = CallAudio.tone(1000.0, rate, 1600)
        val at = CallAudio.goertzel(t, t.size, 1000.0, rate)
        val off = CallAudio.goertzel(t, t.size, 1700.0, rate)
        assertEquals("amplitude / 2 at the tone's frequency", 3000.0, at, 30.0)
        assertTrue("the self-test calls a ratio over 20 a tone: $at / $off", at / maxOf(off, 1e-9) > 20)
        assertEquals(0.0, CallAudio.goertzel(ShortArray(1600), 1600, 1000.0, rate), 0.0)
        // In noise the tone is still found well above the noise's own share.
        val r = java.util.Random(7)
        val noisy = ShortArray(1600) { (t[it] + r.nextGaussian() * 1500).toInt().coerceIn(-32768, 32767).toShort() }
        val noise = ShortArray(1600) { (r.nextGaussian() * 1500).toInt().toShort() }
        assertTrue(CallAudio.goertzel(noisy, 1600, 1000.0, rate) > 10 * CallAudio.goertzel(noise, 1600, 1000.0, rate))
    }

    @Test fun nonZeroSamples() {
        assertEquals(0, CallAudio.nonZero(ShortArray(320), 320))
        assertEquals(2, CallAudio.nonZero(shortArrayOf(0, 1, 0, -1, 5), 4))
        assertEquals(0, CallAudio.nonZero(shortArrayOf(3), 0))
    }

    @Test fun sampleClockRate() {
        val c = HelperMain.Server.ClockRate()
        // 20 ms frames of 320 samples: 16 kHz. The first 25 marks settle; ~1 s more is needed before a figure.
        var ns = 0L; var frames = 0L
        fun mark(times: Int, step: Long = 320) = repeat(times) { ns += 20_000_000; frames += step; c.mark(ns, frames) }
        mark(75)
        assertEquals(-1.0, c.hz(), 0.0)
        mark(1)
        assertEquals(16000.0, c.hz(), 0.0)
        mark(50, step = 295)   // the clock slows down: 14750 Hz from here, the average moves
        assertTrue(c.hz() in 15000.0..15999.0)
        c.reset()
        assertEquals(-1.0, c.hz(), 0.0)
        repeat(200) { c.mark(it * 1_000_000L, -1) }
        assertEquals("an unknown position (-1) is not a mark", -1.0, c.hz(), 0.0)
    }

    @Test fun downMeterTakesASecondsWorth() {
        val m = HelperMain.DownMeter()
        m.add(320, 10); m.add(320, 0); m.add(320, 300)
        assertEquals(3 to 310, m.take())
        assertEquals("taking starts the next second from zero", 0 to 0, m.take())
    }
}
