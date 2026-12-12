package app.tether.screens

import android.telecom.Connection
import android.telecom.DisconnectCause
import app.tether.telecom.TestConnectionService
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The test line's `fake_end` hook with call waiting: it used to remember only the newest call, so once that one ended
 * the other could not be ended by the hook (it still said "ended"), and device-test's cleanup left a test call up.
 */
@RunWith(ScreenRunner::class)
class TestLineEndTest {
    @After fun tearDown() { while (TestConnectionService.endCurrent()) Unit }

    private fun call() = TestConnectionService.FakeConnection().apply { setActive(); TestConnectionService.track(this) }

    @Test fun fakeEndEndsTheNewestThenTheOtherThenSaysNone() {
        val first = call()
        val second = call()
        assertSame(second, TestConnectionService.current)

        assertTrue(TestConnectionService.endCurrent())
        assertEquals(Connection.STATE_DISCONNECTED, second.state)
        assertEquals(DisconnectCause.REMOTE, second.disconnectCause.code)
        assertEquals(Connection.STATE_ACTIVE, first.state)
        assertSame(first, TestConnectionService.current)

        assertTrue(TestConnectionService.endCurrent())
        assertEquals(Connection.STATE_DISCONNECTED, first.state)
        assertNull(TestConnectionService.current)
        assertFalse(TestConnectionService.endCurrent())
    }

    @Test fun aCallEndedOnTheScreenIsNoLongerTheOneTheHookEnds() {
        val first = call()
        val second = call()
        second.onDisconnect()
        assertSame(first, TestConnectionService.current)
        assertTrue(TestConnectionService.endCurrent())
        assertEquals(Connection.STATE_DISCONNECTED, first.state)
        assertFalse(TestConnectionService.endCurrent())
    }
}
