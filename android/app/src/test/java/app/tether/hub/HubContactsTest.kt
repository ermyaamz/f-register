package app.tether.hub

import android.provider.ContactsContract.CommonDataKinds.Phone as P
import app.tether.core.T
import app.tether.link.Hub
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import app.tether.screens.ScreenRunner

/**
 * The A54 hub end to end, contacts, favourites, block / mute lists and the call log: contact.add / contact.update /
 * contact.star, lists.set, calls.delete, through the real ContactsRepo, Lists and CallLogRepo over SQLite providers.
 */
@RunWith(ScreenRunner::class)
class HubContactsTest {
    private val app get() = Phone.app

    @Before fun setUp() = Phone.reset()
    @After fun tearDown() = Phone.tearDown()

    private fun phone(n: String, type: String = "mobile", label: String? = null) =
        JSONObject().put("n", n).put("type", type).apply { label?.let { put("label", it) } }

    @Test fun contactAddInsertsADeviceContactWithItsNumbersLabelsAndAddresses() {
        val c = FakeClient(app).connect()
        val before = app.contacts.version()
        val r = c.ask(T.CONTACT_ADD, JSONObject().put("name", "Ada Test")
            .put("phones", JSONArray().put(phone("+10000000001")).put(phone("+10000000002", "work")).put(phone("+10000000003", "other", "Satellite")))
            .put("emails", JSONArray().put("ada@example.com")), T.CONTACT_RESULT)
        assertTrue(r.b.getBoolean("ok"))
        val id = r.b.getLong("id")
        assertEquals(listOf(id), Phone.contactIds())
        assertEquals("Ada Test", Phone.nameOf(id))
        val phones = Phone.phonesOf(id)
        assertEquals(listOf("+10000000001" to P.TYPE_MOBILE, "+10000000002" to P.TYPE_WORK, "+10000000003" to P.TYPE_CUSTOM),
            phones.map { it.value to it.type })
        assertEquals("Satellite", phones[2].label)
        assertTrue(Phone.dataOf(id).any { it.value == "ada@example.com" })
        assertNotEquals("the contacts version changes, so clients re-sync", before, app.contacts.version())
        // What every client then syncs: the custom kind comes back as its label.
        val synced = app.contacts.all().single()
        assertEquals("Satellite", synced.phones.single { it.n == "+10000000003" }.label)
    }

    @Test fun contactUpdateReplacesNameAndNumbersAndKeepsACustomKindNobodyChanged() {
        val id = Phone.contact("Bob Test", listOf("+10000000002" to P.TYPE_CUSTOM, "+10000000004" to P.TYPE_HOME),
            labels = mapOf("+10000000002" to "Satellite"))
        val c = FakeClient(app).connect()
        val before = app.contacts.version()
        // An older client sends no labels: the custom kind of a number it kept stays.
        val r = c.ask(T.CONTACT_UPDATE, JSONObject().put("id", id).put("name", "Robert Test")
            .put("phones", JSONArray().put(phone("+10000000002", "other")).put(phone("+10000000005", "work"))).put("emails", JSONArray()), T.CONTACT_RESULT)
        assertTrue(r.b.toString(), r.b.getBoolean("ok")); assertEquals(id, r.b.getLong("id"))
        assertEquals("Robert Test", Phone.nameOf(id))
        val phones = Phone.phonesOf(id).associateBy { it.value }
        assertEquals(setOf("+10000000002", "+10000000005"), phones.keys)
        assertEquals("Satellite", phones.getValue("+10000000002").label)
        assertEquals(P.TYPE_WORK, phones.getValue("+10000000005").type)
        assertNotEquals(before, app.contacts.version())
    }

    @Test fun contactUpdateOfAReadOnlyContactIsRefusedWithAReason() {
        val id = Phone.contact("Read Only", listOf("+10000000006" to P.TYPE_MOBILE), readOnly = true)
        val c = FakeClient(app).connect()
        val r = c.ask(T.CONTACT_UPDATE, JSONObject().put("id", id).put("name", "Changed").put("phones", JSONArray()).put("emails", JSONArray()), T.CONTACT_RESULT)
        assertFalse(r.b.getBoolean("ok")); assertTrue(r.b.getString("err").contains("read-only"))
        assertEquals("Read Only", Phone.nameOf(id))
    }

    @Test fun contactStarSetsAndClearsTheFavourite() {
        val id = Phone.contact("Ada Test", listOf("+10000000001" to P.TYPE_MOBILE))
        val c = FakeClient(app).connect()
        val before = app.contacts.version()
        assertTrue(c.ask(T.CONTACT_STAR, JSONObject().put("id", id).put("on", true), T.CONTACT_RESULT).b.getBoolean("ok"))
        assertTrue(Phone.isStarred(id)); assertTrue(app.contacts.all().single().starred)
        assertNotEquals(before, app.contacts.version())
        c.ask(T.CONTACT_STAR, JSONObject().put("id", id).put("on", false), T.CONTACT_RESULT)
        assertFalse(Phone.isStarred(id))
        assertFalse(c.ask(T.CONTACT_STAR, JSONObject().put("on", true), T.CONTACT_RESULT).b.getBoolean("ok"))
    }

    @Test fun blockingUsesAndroidsListAndEveryClientGetsTheLists() {
        val a = FakeClient(app).connect(name = "Test A"); val b = FakeClient(app).connect(name = "Test B")
        a.clear(); b.clear()
        val r = a.ask(T.LISTS_SET, JSONObject().put("what", "block").put("num", "+10000000009").put("on", true), T.LISTS)
        assertEquals("system", r.b.getString("where")); assertTrue(r.b.getBoolean("system"))
        assertEquals("[\"+10000000009\"]", r.b.getJSONArray("blocked").toString())
        assertEquals(listOf("+10000000009"), Phone.systemBlocked())
        assertEquals(1, b.await(T.LISTS).b.getJSONArray("blocked").length())
        // Unblocking removes the same number in another notation too.
        a.ask(T.LISTS_SET, JSONObject().put("what", "block").put("num", "+1 000-000-0009").put("on", false), T.LISTS)
        assertTrue(Phone.systemBlocked().isEmpty()); assertFalse(app.lists.isBlocked("+10000000009"))
    }

    @Test fun withoutAndroidsBlockListTetherKeepsItsOwn() {
        Phone.systemBlockList = false
        val c = FakeClient(app).connect()
        val r = c.ask(T.LISTS_SET, JSONObject().put("what", "block").put("num", "+10000000009").put("on", true), T.LISTS)
        assertEquals("tether", r.b.getString("where")); assertFalse(r.b.getBoolean("system"))
        assertTrue(app.lists.isBlocked("+10000000009"))
        assertTrue(Phone.systemBlocked().isEmpty())
    }

    @Test fun mutingAConversationAndUnknownLists() {
        val c = FakeClient(app).connect()
        val r = c.ask(T.LISTS_SET, JSONObject().put("what", "mute").put("thread", 7).put("on", true), T.LISTS)
        assertEquals("[7]", r.b.getJSONArray("muted").toString()); assertTrue(app.lists.isMuted(7))
        c.ask(T.LISTS_SET, JSONObject().put("what", "mute").put("thread", 7).put("on", false), T.LISTS)
        assertFalse(app.lists.isMuted(7))
        val bad = c.ask(T.LISTS_SET, JSONObject().put("what", "nonsense"), T.LISTS)
        assertTrue(bad.b.getString("err").startsWith("error"))
    }

    @Test fun callsDeleteRemovesRowsOrTheWholeLogAndEveryClientHearsIt() {
        val c1 = Phone.call("+10000000001"); val c2 = Phone.call("+10000000002"); val c3 = Phone.call("+10000000003")
        val a = FakeClient(app).connect(name = "Test A"); val b = FakeClient(app).connect(name = "Test B")
        val r = a.ask(T.CALLS_DELETE, JSONObject().put("ids", JSONArray().put(c1).put(c3)), T.CALLS_DELETED)
        assertTrue(r.b.getBoolean("ok")); assertFalse(r.b.getBoolean("all"))
        assertEquals(listOf(c2), Phone.callIds())
        b.await(T.CALLS_DELETED)
        a.clear()
        val all = a.ask(T.CALLS_DELETE, JSONObject().put("all", true), T.CALLS_DELETED)
        assertTrue(all.b.getBoolean("all")); assertTrue(Phone.callIds().isEmpty())
    }

    @Test fun aNewCallLogRowIsPushedToTheClients() {
        Phone.call("+10000000001")
        val c = FakeClient(app).connect()
        val m = Hub::class.java.getDeclaredMethod("pushRecentCalls").apply { isAccessible = true }
        m.invoke(app.hub)   // learns the newest row first
        c.clear()
        val fresh = Phone.call("+10000000002", android.provider.CallLog.Calls.MISSED_TYPE, account = "${Phone.SUB_B}")
        m.invoke(app.hub)
        val item = c.await(T.CALLS_BATCH).b.getJSONArray("items").getJSONObject(0)
        assertEquals(fresh, item.getLong("id")); assertEquals(3, item.getInt("type")); assertEquals(Phone.SUB_B, item.getInt("sub"))
    }

}
