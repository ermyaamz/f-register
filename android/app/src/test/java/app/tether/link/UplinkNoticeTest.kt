package app.tether.link

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import app.tether.screens.ScreenRunner
import org.robolectric.annotation.Config

/** `audio.uplink`: the client stops sending its microphone when this phone has no inject path (#64). */
@RunWith(ScreenRunner::class)   // org.json is Android's; ScreenRunner installs the empty AndroidKeyStore TetherApp needs
@Config(sdk = [35])
class UplinkNoticeTest {
    @Test fun readsTheInjectMethodOfTheStartInfo() {
        assertTrue(UplinkNotice.injectOpen(JSONObject().put("inject", "intercept")))
        assertFalse(UplinkNotice.injectOpen(JSONObject().put("inject", JSONObject.NULL)))
        assertFalse(UplinkNotice.injectOpen(JSONObject().put("inject", "null")))
        assertFalse(UplinkNotice.injectOpen(JSONObject()))
    }

    @Test fun toldOnlyWhenItDiffersFromWhatTheClientAssumes() {
        // Not known yet: nothing.
        assertNull(UplinkNotice.next(null, null))
        // An inject path: the client already assumes on after audio.start.
        assertNull(UplinkNotice.next(true, null))
        // None opened: off, once.
        assertEquals(false, UplinkNotice.next(false, null))
        assertNull(UplinkNotice.next(false, false))
        // A later INFO with a method (a restart found one): on again.
        assertEquals(true, UplinkNotice.next(true, false))
        assertNull(UplinkNotice.next(true, true))
    }
}
