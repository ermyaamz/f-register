package app.tether.helper

import app.tether.helper.PreciseCalls.Param
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The precise call state the helper reports for the clients' ringback (protocol §6 INFO `precise`): the wire names,
 * one report per change of a SIM's foreground call, and the telephony registry's listen arguments on every Android
 * version (the registry is reached by reflection, so its parameter lists are spelled out here).
 */
class PreciseCallsTest {
    @Test fun statesHaveTheirWireNames() {
        assertEquals(listOf("idle", "active", "holding", "dialing", "alerting", "incoming", "waiting", "disconnected", "disconnecting"),
            (0..8).map(PreciseCalls::name))
        assertEquals("unknown", PreciseCalls.name(-1))
        assertEquals("unknown", PreciseCalls.name(42))
    }

    @Test fun onlyAChangeOfTheForegroundCallIsReported() {
        val t = PreciseCalls.Tracker()
        val dialing = t.change(sub = 2, fg = 3, bg = 0, ringing = 0)!!
        assertEquals(2, dialing.getInt("sub")); assertEquals("dialing", dialing.getString("fg"))
        assertEquals("idle", dialing.getString("bg")); assertEquals("idle", dialing.getString("ringing"))
        assertNull("the same foreground state again", t.change(2, 3, 0, 5))
        assertEquals("alerting", t.change(2, 4, 0, 0)!!.getString("fg"))
        assertEquals("the other SIM on its own", "dialing", t.change(3, 3, 0, 0)!!.getString("fg"))
        assertEquals("active", t.change(2, 1, 0, 0)!!.getString("fg"))
        t.forget(2)
        assertEquals("a SIM listened to again reports afresh", "active", t.change(2, 1, 0, 0)!!.getString("fg"))
    }

    @Test fun parameterKindsFromTheirTypes() {
        assertEquals(Param.BOOL, PreciseCalls.paramOf(Boolean::class.javaPrimitiveType!!))
        assertEquals(Param.INT, PreciseCalls.paramOf(Int::class.javaPrimitiveType!!))
        assertEquals(Param.STRING, PreciseCalls.paramOf(String::class.java))
        assertEquals(Param.INTS, PreciseCalls.paramOf(IntArray::class.java))
        assertEquals(Param.CALLBACK, PreciseCalls.paramOf(Runnable::class.java))
    }

    private val cb = Any()

    @Test fun android13AndLater() {
        // listenWithEventList(renounceFine, renounceCoarse, subId, pkg, featureId, callback, int[] events, notifyNow)
        val p = listOf(Param.BOOL, Param.BOOL, Param.INT, Param.STRING, Param.STRING, Param.CALLBACK, Param.INTS, Param.BOOL)
        val on = PreciseCalls.listenArgs(p, 3, "com.android.shell", cb, on = true)
        assertEquals(listOf(true, true, 3, "com.android.shell", null, cb), on.take(6))
        assertArrayEquals(intArrayOf(PreciseCalls.EVENT_PRECISE_CALL_STATE), on[6] as IntArray)
        assertEquals("notifyNow", true, on[7])
        val off = PreciseCalls.listenArgs(p, 3, "com.android.shell", cb, on = false)
        assertEquals(0, (off[6] as IntArray).size)
        assertEquals(false, off[7])
        assertEquals("location access stays renounced", listOf(true, true), off.take(2))
    }

    @Test fun android12() {
        // listenWithEventList(subId, pkg, featureId, callback, int[] events, notifyNow)
        val p = listOf(Param.INT, Param.STRING, Param.STRING, Param.CALLBACK, Param.INTS, Param.BOOL)
        val a = PreciseCalls.listenArgs(p, 2, "com.android.shell", cb, on = true)
        assertEquals(listOf(2, "com.android.shell", null, cb), a.take(4))
        assertArrayEquals(intArrayOf(12), a[4] as IntArray)
        assertEquals(true, a[5])
    }

    @Test fun android11() {
        // listenForSubscriber(subId, pkg, featureId, callback, int events, notifyNow)
        val p = listOf(Param.INT, Param.STRING, Param.STRING, Param.CALLBACK, Param.INT, Param.BOOL)
        assertEquals(listOf(2, "com.android.shell", null, cb, 0x800, true),
            PreciseCalls.listenArgs(p, 2, "com.android.shell", cb, on = true).toList())
        assertEquals(listOf(2, "com.android.shell", null, cb, 0, false),
            PreciseCalls.listenArgs(p, 2, "com.android.shell", cb, on = false).toList())
    }

    @Test fun android8To10() {
        // listenForSubscriber(subId, pkg, callback, int events, notifyNow)
        val p = listOf(Param.INT, Param.STRING, Param.CALLBACK, Param.INT, Param.BOOL)
        assertEquals(listOf(5, "com.android.shell", cb, PreciseCalls.LISTEN_PRECISE_CALL_STATE, true),
            PreciseCalls.listenArgs(p, 5, "com.android.shell", cb, on = true).toList())
    }
}
