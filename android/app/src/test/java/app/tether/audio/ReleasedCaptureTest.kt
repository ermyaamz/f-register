package app.tether.audio

import app.tether.helper.CallAudio
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** A capture torn down at a call's end must not kill the helper before it restores the call audio (Xiaomi Mi 8). */
class ReleasedCaptureTest {
    @Test fun aReleasedRecordHasNoTimestampInsteadOfThrowing() {
        assertFalse(CallAudio.orFalse { throw IllegalStateException("Unable to retrieve AudioRecord pointer for getTimestamp()") })
        assertTrue(CallAudio.orFalse { true })
        assertFalse(CallAudio.orFalse { false })
    }

    @Test fun aReleasedTrackReadsAsUnknown() {
        assertEquals(-1, CallAudio.orElse(-1) { throw IllegalStateException("Unable to retrieve AudioTrack pointer for getBufferSizeInFrames()") })
        assertEquals(960, CallAudio.orElse(-1) { 960 })
        assertNull(CallAudio.orElse<String?>(null) { throw IllegalStateException("released") })
    }
}
