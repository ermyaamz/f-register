package app.tether.link

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The call volume lowered for a bridged call must come back even when the process ended in between. */
class SavedVolumeTest {
    private var stored = -1
    private fun volume() = SavedVolume({ stored }, { stored = it })

    @Test fun aNewProcessPutsTheVolumeBack() {
        volume().save(5)
        // Before 1.3.1 the value lived in the old process only: the new one had nothing to put back.
        val next = volume()
        assertTrue(next.saved)
        assertEquals(5, next.takeBack())
        assertNull(next.takeBack())
        assertFalse(volume().saved)
    }

    @Test fun theFirstValueIsKept() {
        val v = volume()
        v.save(6)
        v.save(1)   // the lowered step, seen again during the call
        assertEquals(6, v.takeBack())
    }
}
