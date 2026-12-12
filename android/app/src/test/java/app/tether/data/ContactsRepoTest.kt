package app.tether.data

import android.provider.ContactsContract.CommonDataKinds.Phone as PhoneKind
import app.tether.core.Phone as PhoneEntry
import app.tether.hub.Phone
import app.tether.screens.ScreenRunner
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(ScreenRunner::class)
class ContactsRepoTest {
    private lateinit var repo: ContactsRepo

    @Before fun setUp() {
        Phone.reset()
        repo = ContactsRepo(Phone.app)
    }

    @After fun tearDown() {
        Phone.tearDown()
    }

    @Test fun allGroupsDuplicateNumbersByNumberKeyAndFormatsLabels() {
        Phone.contact(
            name = "Sara Test",
            phones = listOf(
                "+10000000001" to PhoneKind.TYPE_MOBILE,
                "10000000001" to PhoneKind.TYPE_WORK,
                "+10000000002" to PhoneKind.TYPE_CUSTOM,
            ),
            emails = listOf("sara@example.com", "sara@example.com"),
            starred = true,
            labels = mapOf("+10000000002" to "Desk"),
        )
        val all = repo.all(withPhotos = false)
        assertEquals(1, all.size)
        val c = all.single()
        assertEquals("Sara Test", c.name)
        assertTrue(c.starred)
        assertEquals(listOf("sara@example.com"), c.emails)
        assertEquals(2, c.phones.size)
        assertEquals("mobile", c.phones[0].type)
        assertEquals("Desk", c.phones[1].label)
        assertEquals("Sara Test", repo.nameFor("+10000000001"))
    }

    @Test fun addAndUpdateAndDryRunAndReadOnlyGuards() {
        val v0 = repo.version()
        assertTrue(repo.add("Dry", listOf(PhoneEntry("+10000000001", "mobile")), emptyList(), dryRun = true) < 0)
        assertTrue(Phone.contactIds().isEmpty())

        val cid = repo.add("Ali Test", listOf(PhoneEntry("+10000000001", "mobile")), listOf("a@example.com"))
        assertTrue(cid > 0)
        assertNotEquals(v0, repo.version())

        val v1 = repo.version()
        assertNull(repo.update(cid, "Ali Edited", listOf(PhoneEntry("+10000000001", "work"), PhoneEntry("+10000000002", "home")), listOf("b@example.com"), dryRun = true))
        assertEquals("Ali Test", Phone.nameOf(cid))

        assertNull(repo.update(cid, "Ali Edited", listOf(PhoneEntry("+10000000001", "work"), PhoneEntry("+10000000002", "home")), listOf("b@example.com")))
        assertEquals("Ali Edited", Phone.nameOf(cid))
        assertEquals(2, Phone.phonesOf(cid).size)
        assertNotEquals(v1, repo.version())

        val ro = Phone.contact("ReadOnly", listOf("+10000000003" to PhoneKind.TYPE_MOBILE), readOnly = true)
        assertTrue(repo.update(ro, "Changed", emptyList(), emptyList())!!.contains("read-only"))
        assertEquals("missing contact or name", repo.update(cid, "  ", emptyList(), emptyList()))
    }

    @Test fun starToggleAndTestContactDeletionGuards() {
        val testCid = Phone.contact("Throwaway", listOf("+10000000005" to PhoneKind.TYPE_MOBILE))
        val realCid = Phone.contact("Real Person", listOf("+15551234567" to PhoneKind.TYPE_MOBILE))

        assertEquals(false, repo.isStarred(testCid))
        assertEquals(1, repo.setStarred(testCid, true))
        assertEquals(true, repo.isStarred(testCid))
        assertEquals(0, repo.setStarred(testCid, false, dryRun = true))
        assertEquals(true, repo.isStarred(testCid))

        assertTrue(repo.deleteTestContact(realCid).startsWith("refused"))
        assertTrue(realCid in Phone.contactIds())

        assertTrue(repo.deleteTestContact(testCid).startsWith("deleted"))
        assertFalse(testCid in Phone.contactIds())
        assertEquals("not found", repo.deleteTestContact(testCid))
    }
}
