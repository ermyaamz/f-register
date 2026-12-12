package app.tether.helper

import app.tether.helper.CallForward.Decision
import app.tether.helper.CallForward.Inputs
import app.tether.helper.CallForward.OffReason
import app.tether.helper.CallForward.State
import app.tether.helper.CallForward.Switch
import app.tether.helper.CallForward.Use
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

/**
 * Samsung's call-forwarding mode: on phones without the interception API or a call-audio output (issue #34) the mode
 * moves the call's audio to where the helper can play and record it. Left on, it silences every later call on the
 * phone, so the switch-off rules matter as much as the switch-on ones.
 */
class CallForwardTest {
    // ---------------------------------------------------------------- switches

    @Test fun switchAnswersAreParsed() {
        val k = Switch.FIRST.key
        assertEquals(State.ON, CallForward.parse(k, "$k=true"))
        assertEquals(State.ON, CallForward.parse(k, "$k=1"))
        assertEquals(State.ON, CallForward.parse(k, " $k = on ;"))
        assertEquals(State.OFF, CallForward.parse(k, "$k=false"))
        assertEquals(State.OFF, CallForward.parse(k, "$k=0"))
        assertEquals(State.OFF, CallForward.parse(k, "$k=off"))
        assertEquals("a phone without the mode answers nothing", State.ABSENT, CallForward.parse(k, ""))
        assertEquals(State.ABSENT, CallForward.parse(k, null))
        assertEquals("another key's answer is not this switch", State.ABSENT, CallForward.parse(k, "call_forwarding=true"))
        assertEquals(State.ABSENT, CallForward.parse(k, "$k=maybe"))
    }

    @Test fun theSwitchKeysAreSamsungs() {
        assertEquals("g_call_forwarding_enable", Switch.FIRST.key)
        assertEquals("g_call_spectro_enable", Switch.SECOND.key)
    }

    @Test fun thePhoneHasTheModeWhenEitherSwitchAnswers() {
        assertTrue(CallForward.hasMode(State.OFF, State.ABSENT))
        assertTrue(CallForward.hasMode(State.ABSENT, State.OFF))
        assertTrue(CallForward.hasMode(State.ON, State.ON))
        assertFalse(CallForward.hasMode(State.ABSENT, State.ABSENT))
    }

    // ---------------------------------------------------------------- decision

    private fun inputs(
        manufacturer: String = "samsung", first: State = State.OFF, second: State = State.OFF,
        injectOpened: Boolean = false, memoryFirst: Boolean = false, testLine: Boolean = false,
        headset: Boolean = false, bridged: Boolean = true, allowed: Boolean = true,
    ) = Inputs(manufacturer, first, second, injectOpened, memoryFirst, testLine, headset, bridged, allowed)

    @Test fun neverWithoutTheOwnersSetting() {
        // Off by default: a phone whose owner never turned it on (the reference phone) never has the keys written.
        for (phase in Decision.Phase.entries) {
            val d = CallForward.decide(inputs(allowed = false, memoryFirst = true), phase)
            assertEquals(phase.name, Use.SKIP, d.use)
            assertTrue(d.why, d.why.contains("Settings"))
        }
        assertFalse("Inputs default to not allowed", Inputs("samsung", State.OFF, State.OFF, false, false, false, false, true).allowed)
    }

    @Test fun theStartFieldSaysWhetherItIsAllowed() {
        assertTrue(CallForward.allows("allow"))
        assertTrue(CallForward.allows("first"))
        assertFalse("an app without the setting sends nothing", CallForward.allows(null))
        assertFalse(CallForward.allows(""))
        assertFalse(CallForward.allows("never"))
    }

    @Test fun theSwitchesAreNotEvenReadWithoutTheSetting() {
        // The reference phone (Samsung, its usual ways work, setting off): the app sends no `callFwd`.
        assertFalse(CallForward.mayRead(null, blocked = false, testLine = false, manufacturer = "samsung"))
        assertTrue(CallForward.mayRead("allow", blocked = false, testLine = false, manufacturer = "samsung"))
        assertTrue(CallForward.mayRead("first", blocked = false, testLine = false, manufacturer = "SAMSUNG"))
        assertFalse("given up in this call", CallForward.mayRead("first", blocked = true, testLine = false, manufacturer = "samsung"))
        assertFalse("the test line", CallForward.mayRead("allow", blocked = false, testLine = true, manufacturer = "samsung"))
        assertFalse("other makers", CallForward.mayRead("allow", blocked = false, testLine = false, manufacturer = "Xiaomi"))
        assertFalse(CallForward.mayRead("allow", blocked = false, testLine = false, manufacturer = null))
    }

    @Test fun afterTheUsualWaysFailTheModeIsUsed() {
        assertEquals(Use.AFTER, CallForward.decide(inputs(), Decision.Phase.AFTER).use)
        assertEquals("not before them without memory", Use.SKIP, CallForward.decide(inputs(), Decision.Phase.BEFORE).use)
    }

    @Test fun anOpenUsualWayIsNeverReplaced() {
        // never mid-call, never instead of a usual way that opened.
        assertEquals(Use.SKIP, CallForward.decide(inputs(injectOpened = true), Decision.Phase.AFTER).use)
    }

    @Test fun rememberedPhonesStartWithTheMode() {
        assertEquals(Use.FIRST, CallForward.decide(inputs(memoryFirst = true), Decision.Phase.BEFORE).use)
        assertEquals("tried before, so not again after", Use.SKIP,
            CallForward.decide(inputs(memoryFirst = true), Decision.Phase.AFTER, triedFirst = true).use)
        assertEquals("a remembered mode that failed first still gets the usual fallback", Use.SKIP,
            CallForward.decide(inputs(memoryFirst = true, injectOpened = true), Decision.Phase.AFTER, triedFirst = true).use)
    }

    @Test fun anySamsungChipQualifies() {
        // the answer is the signal, not the chip. The manufacturer string is all the decision sees.
        for (m in listOf("samsung", "Samsung", "SAMSUNG"))
            assertEquals(m, Use.AFTER, CallForward.decide(inputs(manufacturer = m), Decision.Phase.AFTER).use)
    }

    @Test fun theModeIsSkippedWhereItMustNotRun() {
        val after = Decision.Phase.AFTER
        assertEquals(Use.SKIP, CallForward.decide(inputs(manufacturer = "Xiaomi"), after).use)
        assertEquals(Use.SKIP, CallForward.decide(inputs(first = State.ABSENT, second = State.ABSENT), after).use)
        assertEquals(Use.SKIP, CallForward.decide(inputs(testLine = true), after).use)
        assertEquals(Use.SKIP, CallForward.decide(inputs(headset = true), after).use)
        assertEquals(Use.SKIP, CallForward.decide(inputs(bridged = false), after).use)
        assertEquals("memory never overrides the safety rules", Use.SKIP,
            CallForward.decide(inputs(memoryFirst = true, testLine = true), Decision.Phase.BEFORE).use)
        assertTrue(CallForward.decide(inputs(testLine = true), after).why.contains("test line"))
    }

    @Test fun headsetsAreRecognised() {
        // Wired headset/headphones, Bluetooth SCO, USB headset, hearing aid, BLE headset.
        for (t in listOf(3, 4, 7, 22, 23, 26)) assertTrue("type $t", CallForward.isHeadset(listOf(1, 2, t)))
        assertFalse("earpiece, speaker and telephony are not headsets", CallForward.isHeadset(listOf(1, 2, 18)))
    }

    // ---------------------------------------------------------------- switching on and off

    /** A fake audio system: [answers] holds each switch's state; `null` makes a switch refuse to change. */
    private class FakeHal(vararg start: Pair<Switch, State>, val stuckOff: Set<Switch> = emptySet(), val stuckOn: Set<Switch> = emptySet()) {
        val answers = mutableMapOf(*start)
        val writes = mutableListOf<String>()
        fun read(s: Switch): State = answers[s] ?: State.ABSENT
        fun set(s: Switch, on: Boolean) {
            writes += "${s.key}=$on"
            if (read(s) == State.ABSENT) return
            if (on && s in stuckOff) return
            if (!on && s in stuckOn) return
            answers[s] = if (on) State.ON else State.OFF
        }
    }

    @Test fun theFirstSwitchIsUsedWhenItTakes() {
        val hal = FakeHal(Switch.FIRST to State.OFF, Switch.SECOND to State.OFF)
        assertEquals(Switch.FIRST, CallForward.switchOn(hal::read, hal::set))
        assertEquals(listOf("g_call_forwarding_enable=true"), hal.writes)
    }

    @Test fun theSecondSwitchIsTriedWhenTheFirstStaysOff() {
        val hal = FakeHal(Switch.FIRST to State.OFF, Switch.SECOND to State.OFF, stuckOff = setOf(Switch.FIRST))
        assertEquals(Switch.SECOND, CallForward.switchOn(hal::read, hal::set))
        assertEquals(State.OFF, hal.read(Switch.FIRST))
        assertEquals(State.ON, hal.read(Switch.SECOND))
    }

    @Test fun neitherTakingLeavesBothOff() {
        val hal = FakeHal(Switch.FIRST to State.OFF, Switch.SECOND to State.OFF, stuckOff = setOf(Switch.FIRST, Switch.SECOND))
        assertNull(CallForward.switchOn(hal::read, hal::set))
        assertEquals(State.OFF, hal.read(Switch.FIRST))
        assertEquals(State.OFF, hal.read(Switch.SECOND))
        assertTrue("both were written back off", hal.writes.containsAll(listOf("g_call_forwarding_enable=false", "g_call_spectro_enable=false")))
    }

    @Test fun anAbsentSwitchIsNeverWritten() {
        val hal = FakeHal(Switch.SECOND to State.OFF)
        assertEquals(Switch.SECOND, CallForward.switchOn(hal::read, hal::set))
        assertFalse(hal.writes.any { it.startsWith(Switch.FIRST.key) })
    }

    @Test fun switchingOffTurnsBothOffAndReportsAStuckSwitch() {
        val hal = FakeHal(Switch.FIRST to State.ON, Switch.SECOND to State.ON)
        assertTrue(CallForward.switchOff(hal::read, hal::set))
        assertEquals(State.OFF, hal.read(Switch.FIRST)); assertEquals(State.OFF, hal.read(Switch.SECOND))
        val stuck = FakeHal(Switch.FIRST to State.ON, stuckOn = setOf(Switch.FIRST))
        assertFalse("a switch that stays on keeps the marker for the next start", CallForward.switchOff(stuck::read, stuck::set))
        val none = FakeHal()
        assertTrue("nothing to switch off on a phone without the mode", CallForward.switchOff(none::read, none::set))
        assertTrue(none.writes.isEmpty())
    }

    // ---------------------------------------------------------------- leftovers on start

    @Test fun aLeftoverIsSwitchedOffUnlessItsCallResumes() {
        assertTrue("a marker from a crashed helper", CallForward.isLeftover(CallForward.Marker(Switch.FIRST, "7"), resuming = null))
        assertTrue("an unreadable marker is still Tether's", CallForward.isLeftover(CallForward.Marker(null, null), resuming = null))
        assertFalse("the same bridged call starting again keeps it", CallForward.isLeftover(CallForward.Marker(Switch.FIRST, "7"), resuming = "7"))
        assertTrue("another call does not", CallForward.isLeftover(CallForward.Marker(Switch.FIRST, "7"), resuming = "8"))
        // A switch on without Tether's marker is Samsung's own (its own call features may use it): never switched off,
        // as with the other vendor keys (tether-vendor-keys).
        assertFalse(CallForward.isLeftover(null, resuming = null))
    }

    @Test fun theMarkerRoundTrips() {
        val m = CallForward.Marker(Switch.SECOND, "42")
        assertEquals(m, CallForward.Marker.parse(m.text()))
        assertEquals("an unreadable marker still means a leftover", CallForward.Marker(null, null), CallForward.Marker.parse("garbage"))
        assertNull(CallForward.Marker.parse(null))
    }

    // ---------------------------------------------------------------- switch-off reasons

    @Test fun everyWayACallEndsHasItsReason() {
        assertEquals("call-end", OffReason.CALL_END.text)
        assertEquals("moved-to-phone", OffReason.MOVED_TO_PHONE.text)
        assertEquals("hold", OffReason.HOLD.text)
        assertEquals("headset", OffReason.HEADSET.text)
        assertEquals("voice-missing", OffReason.VOICE_MISSING.text)
        assertEquals("helper-stop", OffReason.HELPER_STOP.text)
        assertEquals("leftover", OffReason.LEFTOVER.text)
        assertEquals("selftest-end", OffReason.SELFTEST_END.text)
        assertEquals(OffReason.MOVED_TO_PHONE, OffReason.of("moved-to-phone"))
        assertEquals(OffReason.HOLD, OffReason.of("hold"))
        assertEquals("an app that names no reason ended the call", OffReason.CALL_END, OffReason.of(null))
        assertEquals(OffReason.CALL_END, OffReason.of("something new"))
    }

    // ---------------------------------------------------------------- voice missing

    @Test fun fiveSpokenSecondsWithoutTheVoiceSwitchTheModeOff() {
        val w = CallForward.VoiceWatch()
        var t = 0L
        repeat(4) { t += 1000; assertFalse(w.update(t, clientSpeaking = true, ok = false)) }
        t += 1000
        assertTrue(w.update(t, clientSpeaking = true, ok = false))
    }

    @Test fun silenceOnTheClientDoesNotCount() {
        val w = CallForward.VoiceWatch()
        var t = 0L
        repeat(20) { t += 1000; assertFalse(w.update(t, clientSpeaking = false, ok = false)) }
        repeat(4) { t += 1000; assertFalse(w.update(t, clientSpeaking = true, ok = false)) }
        t += 1000
        assertTrue(w.update(t, clientSpeaking = true, ok = false))
    }

    @Test fun aGoodSecondStartsAgain() {
        val w = CallForward.VoiceWatch()
        var t = 0L
        repeat(4) { t += 1000; w.update(t, clientSpeaking = true, ok = false) }
        t += 1000; assertFalse(w.update(t, clientSpeaking = true, ok = true))
        repeat(4) { t += 1000; assertFalse(w.update(t, clientSpeaking = true, ok = false)) }
    }

    @Test fun blindPhonesJudgeByThePlayHead() {
        assertTrue(CallForward.voiceOk(heard = null, playedBefore = 1000, playedNow = 17000))
        assertFalse("a stalled play head", CallForward.voiceOk(heard = null, playedBefore = 17000, playedNow = 17000))
        assertFalse("an unknown play head", CallForward.voiceOk(heard = null, playedBefore = -1, playedNow = -1))
        assertTrue("a phone that can hear the uplink trusts it", CallForward.voiceOk(heard = true, playedBefore = 5, playedNow = 5))
        assertFalse(CallForward.voiceOk(heard = false, playedBefore = 0, playedNow = 16000))
    }

    // ---------------------------------------------------------------- gain

    private fun sine(rmsDb: Double, n: Int = 16000): ShortArray {
        val amp = Math.pow(10.0, rmsDb / 20) * 32768 * Math.sqrt(2.0)
        return ShortArray(n) { (amp * sin(2 * PI * 440 * it / 16000)).toInt().toShort() }
    }

    /** Runs [seconds] of 20 ms frames of a sine at [inDb] through [agc]; returns the level of the last second. */
    private fun run(agc: CallForward.Agc, inDb: Double, seconds: Int): Double {
        val frames = seconds * 50
        var sum = 0.0; var k = 0
        for (f in 0 until frames) {
            val buf = sine(inDb, 320)
            agc.process(buf, buf.size)
            if (f >= frames - 50) { sum += CallForward.rmsDb(buf, buf.size); k++ }
        }
        return sum / k
    }

    @Test fun aQuietCallerIsBroughtToSpeechLevel() {
        val out = run(CallForward.Agc(), -48.0, 4)
        assertTrue("$out dBFS", abs(out - CallForward.TARGET_DB) <= 4.0)
        assertEquals(-24.0, CallForward.TARGET_DB, 0.0)
    }

    @Test fun aCallerAtNormalLevelIsNotBoostedIntoTheLimiter() {
        // Real calls arrived near −24 dBFS: a fixed +24 dB drove them to −0.5 dBFS, loud and distorted.
        val out = run(CallForward.Agc(), -24.0, 4)
        assertTrue("$out dBFS", abs(out - CallForward.TARGET_DB) <= 4.0)
    }

    @Test fun aLoudCallerIsTurnedDown() {
        val out = run(CallForward.Agc(), -10.0, 4)
        assertTrue("$out dBFS", abs(out - CallForward.TARGET_DB) <= 4.0)
    }

    @Test fun pausesDoNotPumpTheGainUp() {
        val agc = CallForward.Agc()
        run(agc, -20.0, 3)                    // speech: the gain settles near −4 dB
        val before = agc.gainDb
        run(agc, -70.0, 5)                    // a long pause with line noise: below the gate, the gain holds
        assertEquals(before, agc.gainDb, 0.5)
    }

    @Test fun theGainStartsLowAndNeverJumps() {
        val agc = CallForward.Agc()
        assertTrue("starts without a boost", agc.gainDb <= 0.0)
        var last = agc.gainDb
        repeat(200) {
            val buf = sine(-48.0, 320); agc.process(buf, buf.size)
            assertTrue("a step of ${agc.gainDb - last} dB", abs(agc.gainDb - last) <= 0.5)
            last = agc.gainDb
        }
    }

    @Test fun theLimiterNeverClipsOrWraps() {
        val agc = CallForward.Agc()
        run(agc, -48.0, 4)                    // the most gain it gives
        val buf = ShortArray(1000) { if (it % 2 == 0) Short.MAX_VALUE else Short.MIN_VALUE }
        agc.process(buf, buf.size)
        for (i in buf.indices) {
            if (i % 2 == 0) assertTrue("sample $i = ${buf[i]}", buf[i] > 0) else assertTrue("sample $i = ${buf[i]}", buf[i] < 0)
            assertTrue(buf[i] != Short.MAX_VALUE && buf[i] != Short.MIN_VALUE)
        }
    }

    @Test fun silenceStaysSilent() {
        val buf = ShortArray(320)
        CallForward.Agc().process(buf, buf.size)
        assertTrue(buf.all { it.toInt() == 0 })
        assertEquals(-99.0, CallForward.rmsDb(buf, buf.size), 0.0)
    }

    // ---------------------------------------------------------------- reports

    @Test fun theSessionGoesIntoInfoWithoutPrivateData() {
        val s = CallForward.Session(callId = "3", switch = Switch.FIRST, onAt = 1000)
        s.off(OffReason.CALL_END, at = 31000)
        s.downRmsDb = -26.04
        s.carriedBoth = true
        val j = s.json(has = true)
        assertEquals(true, j.getBoolean("has"))
        assertEquals("first", j.getString("switch"))
        assertEquals("off", j.getString("state"))
        assertEquals(1000L, j.getLong("onAt")); assertEquals(31000L, j.getLong("offAt"))
        assertEquals("call-end", j.getString("offReason"))
        assertEquals(-26.0, j.getDouble("downRmsDb"), 0.0)
        assertTrue(j.getBoolean("carriedBoth"))
        assertFalse("the call id stays inside the helper", j.has("callId"))
        assertTrue("both switches read off", j.getBoolean("clean"))
        val stuck = CallForward.Session(callId = "5", switch = Switch.SECOND, onAt = 1).apply { off(OffReason.HEADSET, at = 2, clean = false) }
        assertFalse("a switch stayed on: the app keeps watching for it", stuck.json(has = true).getBoolean("clean"))
        assertFalse("still on: no clean field yet", CallForward.Session("6", Switch.FIRST, 1).json(has = true).has("clean"))
        val failed = CallForward.Session(callId = "4", switch = null, onAt = 5).json(has = true)
        assertEquals("failed", failed.getString("state"))
        assertTrue(failed.isNull("switch"))
    }

    @Test fun theSelfTestReportsWhenNeitherSamsungSwitchAnswers() {
        val row = CallForward.unavailableSelfTestRow(State.ABSENT, State.ABSENT)!!
        assertEquals("inject:callfwd", row.getString("name"))
        assertFalse(row.getBoolean("ok"))
        assertEquals("this phone did not report either Samsung call-forwarding switch", row.getString("note"))
        assertNull(CallForward.unavailableSelfTestRow(State.OFF, State.ABSENT))
        assertNull(CallForward.unavailableSelfTestRow(State.ABSENT, State.ON))
    }

    @Test fun theSelfTestRowSaysHowSureItIs() {
        val heard = CallForward.selfTestRow(Switch.FIRST, played = true, uplinkHeard = true, micLeftRoom = true)
        assertEquals("inject:callfwd", heard.getString("name"))
        assertTrue(heard.getBoolean("ok"))
        assertTrue(heard.getString("note").startsWith("first switch"))
        val blind = CallForward.selfTestRow(Switch.SECOND, played = true, uplinkHeard = null, micLeftRoom = true)
        assertTrue(blind.getBoolean("ok"))
        assertTrue(blind.getString("note").contains("unverified"))
        val dead = CallForward.selfTestRow(null, played = false, uplinkHeard = null, micLeftRoom = false)
        assertFalse(dead.getBoolean("ok"))
        assertTrue(dead.getString("note").contains("no switch"))
        assertFalse("a track that never played is no success", CallForward.selfTestRow(Switch.FIRST, played = false, uplinkHeard = null, micLeftRoom = true).getBoolean("ok"))
    }

    // ---------------------------------------------------------------- what the mode's reports mean

    @Test fun inTheModeNeitherTheRouteNorTheTimestampIsTrusted() {
        // In the mode Android reports the earpiece and a slow playback clock while the far end hears the client;
        // steering by that clock starves the track. The play head is what counts there.
        assertFalse(CallForward.trustsRoute("callfwd")); assertFalse(CallForward.trustsTimestamp("callfwd"))
        for (m in listOf("intercept", "telephony_tx", "policy_mix", null)) {
            assertTrue("$m", CallForward.trustsRoute(m)); assertTrue("$m", CallForward.trustsTimestamp(m))
        }
    }

    @Test fun theActiveSpeechLevelIgnoresPausesAndLineNoise() {
        val h = CallForward.LevelHistogram()
        repeat(600) { h.add(-62.0) }   // pauses: below the gate, never counted
        repeat(300) { h.add(-50.0) }   // quiet syllable tails
        repeat(700) { h.add(-30.0) }   // speech
        repeat(100) { h.add(-22.0) }   // loud words
        val active = h.activeDb()
        assertTrue("$active", active >= -31.0 && active <= -29.0)
        assertTrue("the old mean sat much lower", h.meanDb() < active - 3)
        assertEquals(1100, h.frames())
        assertTrue(CallForward.LevelHistogram().activeDb().isNaN())
    }
}
