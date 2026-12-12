package app.tether.telecom

import android.telecom.CallAudioState
import app.tether.core.CallInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The phone's own call screen with several calls, the audio route and the proximity rule (Galaxy A54, 2026-11-29). */
class CallScreenTest {
    private fun call(cid: String, state: String, hold: Boolean = true, num: String = "+10000000001", dir: String = "in") =
        CallInfo(cid, num, null, state, dir, null, null, null, hold, null)

    @Test fun theShownCallIsNeverTheHeldOrEndedOneWhileAnotherIsGoing() {
        // Before: the first call Telecom listed, here the held one or the one that had just ended.
        assertEquals("b", CallScreen.main(listOf(call("a", "holding"), call("b", "active")))?.cid)
        assertEquals("b", CallScreen.main(listOf(call("a", "ended"), call("b", "active")))?.cid)
        assertEquals("a", CallScreen.main(listOf(call("a", "holding"), call("b", "ended")))?.cid)
        assertNull(CallScreen.main(listOf(call("a", "ended"))))
    }

    @Test fun aWaitingCallIsShownWithTheActiveOneBeside() {
        val calls = listOf(call("a", "active"), call("b", "ringing"))
        val main = CallScreen.main(calls)!!
        assertEquals("b", main.cid)
        assertEquals("a", CallScreen.other(calls, main)?.cid)
        assertEquals(listOf(CallScreen.Answer.HOLD_AND_ANSWER, CallScreen.Answer.END_AND_ANSWER), CallScreen.answers(main, CallScreen.other(calls, main)))
    }

    @Test fun answersFollowWhatTheActiveCallCanDo() {
        val ringing = call("b", "ringing")
        assertEquals(listOf(CallScreen.Answer.ANSWER), CallScreen.answers(ringing, null))
        assertEquals(listOf(CallScreen.Answer.END_AND_ANSWER), CallScreen.answers(ringing, call("a", "active", hold = false)))
        // A held call stays held: answering puts nothing else on hold.
        assertEquals(listOf(CallScreen.Answer.ANSWER), CallScreen.answers(ringing, call("a", "holding")))
        assertTrue(CallScreen.answers(call("a", "active"), null).isEmpty())
    }

    @Test fun swapAndHold() {
        val active = call("a", "active"); val held = call("b", "holding")
        assertTrue(CallScreen.canSwap(active, held))
        assertFalse(CallScreen.canHold(active, held))   // Swap instead of a second Hold
        assertTrue(CallScreen.canHold(active, null))
        assertFalse(CallScreen.canHold(call("a", "active", hold = false), null))
        assertTrue(CallScreen.canHold(held, null))       // Resume
        assertFalse(CallScreen.canHold(call("a", "ringing"), null))
    }

    @Test fun mmiCodesAreNotCalls() {
        assertTrue(CallScreen.isMmi("*123#"))
        assertTrue(CallScreen.isMmi("*#21#"))
        assertTrue(CallScreen.isMmi("**21*+10000000001#"))
        assertFalse(CallScreen.isMmi("+10000000001"))
        assertFalse(CallScreen.isMmi("*123"))
        // A code dialed from another dialer: no call screen or notification over telephony's answer.
        assertNull(CallScreen.main(listOf(call("a", "connecting", num = "*123#", dir = "out"))))
        assertEquals("a", CallScreen.main(listOf(call("a", "ringing", num = "#31#"))).let { it?.cid })
    }

    @Test fun secretCodes() {
        assertEquals("4636", CallScreen.secretCode("*#*#4636#*#*"))
        assertNull(CallScreen.secretCode("*#06#"))
        assertNull(CallScreen.secretCode("*123#"))
    }

    @Test fun theScreenGoesDarkOnlyAtTheEarForACallOnThePhone() {
        val ear = CallAudioState.ROUTE_EARPIECE
        assertTrue(CallScreen.proximity(true, "active", ear))
        assertTrue(CallScreen.proximity(true, "dialing", ear))
        assertFalse(CallScreen.proximity(true, "ringing", ear))   // must stay answerable
        assertFalse(CallScreen.proximity(true, "active", CallAudioState.ROUTE_SPEAKER))
        assertFalse(CallScreen.proximity(true, "active", CallAudioState.ROUTE_BLUETOOTH))
        assertFalse(CallScreen.proximity(true, "active", CallAudioState.ROUTE_WIRED_HEADSET))
        assertFalse(CallScreen.proximity(false, "active", ear))  // bridged to a client: the phone is in a bag
        assertFalse(CallScreen.proximity(true, "active", null))
    }

    @Test fun theAudioButtonCyclesThroughWhatIsThere() {
        val phone = CallAudioState.ROUTE_EARPIECE or CallAudioState.ROUTE_SPEAKER
        assertFalse(CallScreen.cycles(phone))
        assertEquals(CallAudioState.ROUTE_SPEAKER, CallScreen.nextRoute(CallAudioState.ROUTE_EARPIECE, phone))
        assertEquals(CallScreen.PHONE, CallScreen.nextRoute(CallAudioState.ROUTE_SPEAKER, phone))
        val bt = phone or CallAudioState.ROUTE_BLUETOOTH
        assertTrue(CallScreen.cycles(bt))
        assertEquals(CallAudioState.ROUTE_SPEAKER, CallScreen.nextRoute(CallAudioState.ROUTE_EARPIECE, bt))
        assertEquals(CallAudioState.ROUTE_BLUETOOTH, CallScreen.nextRoute(CallAudioState.ROUTE_SPEAKER, bt))
        assertEquals(CallScreen.PHONE, CallScreen.nextRoute(CallAudioState.ROUTE_BLUETOOTH, bt))
        // A wired headset counts as the phone route.
        val wired = CallAudioState.ROUTE_WIRED_HEADSET or CallAudioState.ROUTE_SPEAKER
        assertEquals(CallAudioState.ROUTE_SPEAKER, CallScreen.nextRoute(CallAudioState.ROUTE_WIRED_HEADSET, wired))
    }
}
