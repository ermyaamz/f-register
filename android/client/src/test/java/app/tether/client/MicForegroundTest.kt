package app.tether.client

import app.tether.client.calls.MicForeground
import app.tether.client.calls.MicForeground.State
import org.junit.Assert.*
import org.junit.Test

class MicForegroundTest {
    @Test fun rejectedServiceStartAndPromotionCanRecover() {
        val mic = MicForeground(required = true)
        assertTrue(mic.complete(mic.request(visible = false)!!, State.START_REJECTED))
        assertEquals(State.START_REJECTED, mic.state)
        assertFalse(mic.canStart(true, true, false))
        assertTrue(mic.complete(mic.request(visible = false)!!, State.PROMOTION_REJECTED))
        assertEquals(State.PROMOTION_REJECTED, mic.state)
        assertFalse(mic.canStart(true, true, false))
        assertTrue(mic.complete(mic.request(visible = true)!!, State.ACTIVE))
        assertTrue(mic.canStart(true, true, false))
    }

    @Test fun grantingPermissionDuringACallStillRequiresSuccessfulPromotion() {
        val mic = MicForeground(required = true)
        assertTrue(mic.complete(mic.request(visible = false)!!, State.PERMISSION_MISSING))
        assertEquals(State.PERMISSION_MISSING, mic.state)
        assertFalse(mic.canStart(true, true, false))
        val granted = mic.request(visible = true)!!
        assertEquals(State.REQUESTED, mic.state)
        assertFalse(mic.canStart(true, true, false))
        assertTrue(mic.complete(granted, State.ACTIVE))
        assertTrue(mic.canStart(true, true, false))
        assertFalse(mic.canStart(true, false, false))
    }

    @Test fun visibleRequestSupersedesPendingBackgroundRequest() {
        val mic = MicForeground(required = true)
        val background = mic.request(visible = false)!!
        assertNull(mic.request(visible = false))
        val visible = mic.request(visible = true)!!
        assertFalse(mic.complete(background, State.ACTIVE))
        assertTrue(mic.complete(visible, State.ACTIVE))
        assertFalse(mic.complete(visible, State.PROMOTION_REJECTED))
    }

    @Test fun repeatedRequestsPreserveAnAlreadyFunctioningRecorder() {
        val mic = MicForeground(required = true)
        assertTrue(mic.complete(mic.request(visible = true)!!, State.ACTIVE))
        assertNull(mic.request(visible = true))
        assertNull(mic.request(visible = false))
        assertEquals(State.ACTIVE, mic.state)
        assertFalse(mic.canStart(true, true, recorderOccupied = true))
        assertTrue(mic.canStart(true, true, recorderOccupied = false))
    }

    @Test fun callEndAndServiceStopInvalidateCallbacksBeforeReconnect() {
        val mic = MicForeground(required = true)
        val ended = mic.request(visible = true)!!
        mic.reset()
        assertFalse(mic.complete(ended, State.ACTIVE))
        val restarted = mic.request(visible = true)!!
        mic.reset(State.SERVICE_STOPPED)
        assertEquals(State.SERVICE_STOPPED, mic.state)
        assertFalse(mic.complete(restarted, State.ACTIVE))
        val reconnected = mic.request(visible = true)!!
        assertFalse(mic.complete(restarted, State.ACTIVE))
        assertTrue(mic.complete(reconnected, State.ACTIVE))
        assertFalse(mic.canStart(false, true, false))
        assertTrue(mic.canStart(true, true, false))
    }

    @Test fun backgroundAudioRestrictionAndLegacyServiceAreDistinct() {
        val modern = MicForeground(required = true)
        assertTrue(modern.complete(modern.request(visible = false)!!, State.NEEDS_VISIBLE_ACTIVITY))
        assertFalse(modern.canStart(true, true, false))
        val legacy = MicForeground(required = false)
        assertTrue(legacy.complete(legacy.request(visible = false)!!, State.LEGACY))
        assertEquals(State.LEGACY, legacy.state)
        assertTrue(legacy.canStart(true, true, false))
        assertFalse(legacy.canStart(true, false, false))
    }
}
