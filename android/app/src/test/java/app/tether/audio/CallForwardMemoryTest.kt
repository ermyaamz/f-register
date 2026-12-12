package app.tether.audio

import app.tether.audio.CallForwardMemory.Value
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What the phone remembers of Samsung's call-forwarding mode: after one real bridged call carried
 * both ways by it, later calls start with it; a call where it failed forgets that; test-line calls never count.
 */
class CallForwardMemoryTest {
    private fun info(state: String, carried: Boolean = false, reason: String? = null) =
        JSONObject().put("has", true).put("state", state).put("carriedBoth", carried).apply { reason?.let { put("offReason", it) } }

    @Test fun theKeyIsPerModel() {
        assertEquals("call_fwd:SM-X000", CallForwardMemory.key("SM-X000"))
    }

    @Test fun aCallCarriedBothWaysIsRemembered() {
        assertEquals(Value.OK, CallForwardMemory.after(info("off", carried = true, reason = "call-end"), testLine = false))
    }

    @Test fun aFailedModeIsRemembered() {
        assertEquals(Value.FAILED, CallForwardMemory.after(info("failed"), testLine = false))
        assertEquals(Value.FAILED, CallForwardMemory.after(info("off", reason = "voice-missing"), testLine = false))
    }

    @Test fun shortOrInterruptedCallsChangeNothing() {
        assertNull("too short to tell", CallForwardMemory.after(info("off", reason = "call-end"), testLine = false))
        assertNull("a headset ended it, not a failure", CallForwardMemory.after(info("off", reason = "headset"), testLine = false))
        assertNull(CallForwardMemory.after(null, testLine = false))
    }

    @Test fun testLineCallsNeverCount() {
        assertNull(CallForwardMemory.after(info("off", carried = true), testLine = true))
        assertNull(CallForwardMemory.after(info("failed"), testLine = true))
    }

    @Test fun onlyAGoodMemoryStartsWithTheMode() {
        assertEquals("first", CallForwardMemory.startField(allowed = true, Value.OK))
        assertNull("failed here: not tried again until the setting is turned off and on", CallForwardMemory.startField(allowed = true, Value.FAILED))
        assertEquals("allowed, nothing known: only after every usual way failed", "allow", CallForwardMemory.startField(allowed = true, null))
    }

    @Test fun neverWithoutTheSetting() {
        // Off by default: the helper gets no `callFwd` and never reads or writes Samsung's keys (the reference phone).
        for (v in listOf(null, Value.OK, Value.FAILED)) assertNull("$v", CallForwardMemory.startField(allowed = false, v))
    }

    @Test fun theAppKnowsWhenTheModeMayBeLeftOn() {
        assertEquals(true, CallForwardMemory.maybeOn(info("on")))
        assertEquals(false, CallForwardMemory.maybeOn(info("off", reason = "call-end").put("clean", true)))
        assertNull("a switch stayed on: keep watching", CallForwardMemory.maybeOn(info("off", reason = "call-end").put("clean", false)))
        assertEquals("never took: nothing on", false, CallForwardMemory.maybeOn(info("failed")))
    }

    @Test fun storedValuesRoundTrip() {
        for (v in Value.entries) assertEquals(v, Value.of(v.wire))
        assertNull(Value.of("something else"))
        assertNull(Value.of(null))
    }

    @Test fun theLinkLogSaysWhatHappened() {
        val on = CallAudioReport.callFwdLine(JSONObject().put("has", true).put("switch", "first").put("state", "on").put("onAt", 1))
        assertTrue(on, on.contains("call forwarding on (first switch)"))
        val off = CallAudioReport.callFwdLine(info("off", carried = true, reason = "call-end").put("switch", "first").put("downRmsDb", -25.5))
        assertTrue(off, off.contains("call forwarding off (call-end)"))
        assertTrue(off, off.contains("far end -25.5 dBFS"))
        assertTrue(off, off.contains("both ways"))
        val failed = CallAudioReport.callFwdLine(info("failed"))
        assertTrue(failed, failed.contains("no switch took"))
    }

    @Test fun theReportLineHasNoPrivateData() {
        val r = CallAudioReport.callFwdReport(info("off", carried = true, reason = "call-end").put("switch", "first")
            .put("onAt", 1000).put("offAt", 31000).put("downRmsDb", -26.0), Value.OK)
        assertTrue(r, r.contains("switch first"))
        assertTrue(r, r.contains("on 30 s"))
        assertTrue(r, r.contains("remembered ok"))
        assertTrue(r, r.contains("far end -26.0 dBFS"))
        assertEquals("not used yet", CallAudioReport.callFwdReport(null, null))
    }

    @Test fun withoutTheHelperTheAppSwitchesTheModeOffItself() {
        // a call on the phone itself while no helper runs, on a phone that has used the mode.
        assertEquals(CallForwardMemory.Restore.ADB, CallForwardMemory.restoreAction(helperRunning = false, ownCall = true, usedHere = true, adbReady = true))
        assertEquals("no adb: the main screen says what to do", CallForwardMemory.Restore.NOTICE,
            CallForwardMemory.restoreAction(helperRunning = false, ownCall = true, usedHere = true, adbReady = false))
        assertEquals("a running helper cleans up by itself", CallForwardMemory.Restore.NONE,
            CallForwardMemory.restoreAction(helperRunning = true, ownCall = true, usedHere = true, adbReady = true))
        assertEquals("a phone that never used the mode", CallForwardMemory.Restore.NONE,
            CallForwardMemory.restoreAction(helperRunning = false, ownCall = true, usedHere = false, adbReady = true))
        assertEquals("no call of its own", CallForwardMemory.Restore.NONE,
            CallForwardMemory.restoreAction(helperRunning = false, ownCall = false, usedHere = true, adbReady = true))
    }

    @Test fun thePathLineSaysTheMicIsOutInTheMode() {
        // Not "phone mic open (call forwarding: … out of the call)": the mode takes the mic out itself.
        val info = JSONObject().put("capture", "callfwd").put("inject", "callfwd").put("routed", "1:phone")
            .put("routedToCall", JSONObject.NULL).put("errors", org.json.JSONArray())
            .put("mic", JSONObject().put("setting", "auto").put("note", "call forwarding: this phone's microphone is out of the call"))
        val line = CallAudioReport.pathLine(info, setting = false, memory = null)
        assertTrue(line, line.contains("phone mic out of the call (call forwarding)"))
        assertTrue(line, !line.contains("phone mic open"))
        assertTrue(line, !line.contains("NOT the call's uplink"))
    }
}
