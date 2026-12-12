package app.tether.data

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Which way a SIM's carrier codes go: Android's background API by default, the dialer only after refusals. */
class UssdRouteTest {
    private val refused = JSONObject().put("ok", false).put("err", UssdRoute.REFUSED)
    private val answered = JSONObject().put("ok", true).put("text", "Balance: 5")
    private val noService = JSONObject().put("ok", false).put("err", "The network has no service for this code")

    @Test fun theBackgroundApiStaysTheDefault() {
        assertFalse("a SIM never refused: never dialed (it needs the screen, a locked phone may not show the answer)", UssdRoute.dial(0, adb = true))
        assertFalse("one refusal may be the network having a bad moment", UssdRoute.dial(1, adb = true))
        assertTrue(UssdRoute.dial(UssdRoute.REFUSALS, adb = true))
        assertFalse("without Tether's adb nothing can read the dialog", UssdRoute.dial(5, adb = false))
    }

    @Test fun onlyRefusalsInARowCount() {
        assertEquals(1, UssdRoute.after(0, refused))
        assertEquals(2, UssdRoute.after(1, refused))
        assertEquals("an answer starts again", 0, UssdRoute.after(1, answered))
        assertEquals("no service or a timeout say nothing about the API", 1, UssdRoute.after(1, noService))
    }

    @Test fun theClientIsToldWhatHappensNext() {
        assertTrue(UssdRoute.refusedNote(1, adb = true).startsWith(UssdRoute.REFUSED))
        assertTrue(UssdRoute.refusedNote(2, adb = true).contains("from now on"))
        assertTrue(UssdRoute.refusedNote(2, adb = false).contains("Wireless debugging"))
    }

    @Test fun eachSimHasItsOwnCount() {
        assertEquals("ussd_refused_2", UssdRoute.key(2))
        assertEquals("ussd_refused_-1", UssdRoute.key(null))
    }
}
