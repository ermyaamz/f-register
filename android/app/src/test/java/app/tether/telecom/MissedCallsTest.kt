package app.tether.telecom

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Telecom's missed-call counts for the default phone app (MissedCallReceiver). */
class MissedCallsTest {
    @Test fun noneLeftTakesTheNotificationBack() {
        assertNull(MissedCalls.plan(0, null, false))
    }

    @Test fun oneCallFromANumberCanBeCalledBack() {
        val p = MissedCalls.plan(1, "+10000000001", true)!!
        assertEquals("+10000000001", p.num)
        assertTrue(p.callBack)
    }

    @Test fun aWithheldNumberOrSeveralCallsHaveNoCallBack() {
        assertFalse(MissedCalls.plan(1, "", true)!!.callBack)
        assertFalse(MissedCalls.plan(1, "-2", true)!!.callBack)
        val many = MissedCalls.plan(3, "+10000000001", true)!!
        assertEquals(3, many.count)
        assertNull(many.num)
        assertFalse(many.callBack)
    }
}
