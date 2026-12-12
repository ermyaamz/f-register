package app.tether.data

import app.tether.hub.Phone
import app.tether.screens.ScreenRunner
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(ScreenRunner::class)
class ListsRepoTest {
    @Before fun setUp() {
        Phone.reset()
    }

    @After fun tearDown() {
        Phone.tearDown()
    }

    @Test fun blockAndUnblockAcrossSystemAndTetherListsAndPersist() {
        val lists = Lists(Phone.app)
        assertTrue(lists.systemAvailable())
        assertEquals("error: empty number", lists.setBlocked("   ", true))

        assertEquals("system", lists.setBlocked("+10000000001", true))
        assertTrue(lists.isBlocked("+10000000001"))
        assertTrue(lists.isBlocked("10000000001"))
        assertEquals(listOf("+10000000001"), Phone.systemBlocked())

        // Falls back to Tether's own list when the system block list is unavailable.
        Phone.systemBlockList = false
        assertFalse(lists.systemAvailable())
        assertEquals("tether", lists.setBlocked("+10000000002", true))
        assertTrue(lists.isBlocked("+10000000002"))

        // Reloading from SharedPreferences keeps Tether's list.
        val reloaded = Lists(Phone.app)
        assertTrue(reloaded.isBlocked("+10000000001"))
        assertTrue(reloaded.isBlocked("+10000000002"))

        Phone.systemBlockList = true
        assertEquals("system", reloaded.setBlocked("10000000001", false))
        assertFalse(reloaded.isBlocked("+10000000001"))
        assertTrue(Phone.systemBlocked().isEmpty())
    }

    @Test fun mutedThreadsPersistAndSerializeToJson() {
        val lists = Lists(Phone.app)
        lists.setMuted(42L, true)
        lists.setMuted(99L, true)
        lists.setMuted(42L, false)

        val reloaded = Lists(Phone.app)
        assertFalse(reloaded.isMuted(42L))
        assertTrue(reloaded.isMuted(99L))
        assertEquals(listOf(99L), reloaded.muted())

        val json = reloaded.json()
        assertEquals(1, json.getJSONArray("muted").length())
        assertEquals(99L, json.getJSONArray("muted").getLong(0))
        assertTrue(json.getBoolean("system"))
    }
}
