package app.tether.telecom

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CallNoticeTest {
    @Test fun callStyleOnlyWithAFullScreenIntent() {
        // Issue #43 (Galaxy A72, Android 14): the call screen hidden while a client has the call left the CallStyle
        // notification without a full-screen intent; Android refused it with an exception that ended the app.
        for (sdk in 31..37) {
            assertFalse("$sdk", CallNotice.usesCallStyle(sdk, fullScreen = false))
            assertTrue("$sdk", CallNotice.usesCallStyle(sdk, fullScreen = true))
        }
        assertFalse("no CallStyle before Android 12", CallNotice.usesCallStyle(30, fullScreen = true))
    }
}
