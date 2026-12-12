package app.tether.hub

import android.provider.CallLog
import app.tether.core.T
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import app.tether.screens.ScreenRunner
import org.robolectric.shadows.ShadowSystemClock

/**
 * The A54 hub end to end, link and sync: a client on an in-memory link (full handshake) asks the real hub, which reads
 * the real repositories over SQLite-backed providers (HubFixture). What every client relies on after it links.
 */
@RunWith(ScreenRunner::class)
class HubSyncTest {
    private val app get() = Phone.app

    @Before fun setUp() = Phone.reset()
    @After fun tearDown() = Phone.tearDown()

    @Test fun linkUpSendsTheCallListThenAStatusWithThisClient() {
        val c = FakeClient(app).connect()
        assertEquals(0, c.await(T.CALL_LIST).b.getJSONArray("calls").length())
        val status = c.await(T.STATUS)
        val clients = status.b.getJSONArray("clients")
        assertEquals(1, clients.length())
        assertTrue(clients.getJSONObject(0).getBoolean("self"))
        val tools = status.b.getJSONObject("tools")
        for (k in listOf("ussd", "find", "ringer", "schedule")) assertTrue(k, tools.getBoolean(k))
        assertTrue(status.b.has("helper")); assertTrue(status.b.has("sims")); assertTrue(status.b.has("ringer"))
    }

    @Test fun pingIsAnsweredWithItsTimestamp() {
        val c = FakeClient(app).connect()
        val pong = c.ask(T.PING, JSONObject().put("ts", 1234), T.PONG)
        assertEquals(1234, pong.b.getLong("ts"))
    }

    @Test fun fullSyncSendsEverythingInOrderAndNamesTheClient() {
        val a = Phone.sms("+10000000001", "hello", read = false)
        val b = Phone.sms("+10000000001", "sent", type = 2)
        val call = Phone.call("+10000000002", CallLog.Calls.MISSED_TYPE)
        val ada = Phone.contact("Ada Test", listOf("+10000000001" to 2))
        val c = FakeClient(app).connect()
        c.clear()
        c.send(T.SYNC, JSONObject().put("sms", 0).put("calls", 0).put("contacts", "").put("codecs", JSONArray().put("opus").put("pcmu"))
            .put("client", JSONObject().put("kind", "android").put("name", "Test phone")))
        val sms = c.await(T.SMS_BATCH)
        assertEquals(listOf(a, b), ids(sms.b.getJSONArray("items")))
        assertFalse(sms.b.getBoolean("more"))
        val first = sms.b.getJSONArray("items").getJSONObject(0)
        assertEquals("+10000000001", first.getString("addr")); assertEquals("hello", first.getString("body"))
        assertEquals(1, first.getInt("box")); assertFalse(first.getBoolean("read"))
        assertEquals(listOf(call), ids(c.await(T.CALLS_BATCH).b.getJSONArray("items")))
        val contacts = c.await(T.CONTACTS_BATCH)
        assertTrue(contacts.b.getBoolean("full")); assertEquals(app.contacts.version(), contacts.b.getString("version"))
        val item = contacts.b.getJSONArray("items").getJSONObject(0)
        assertEquals(ada, item.getLong("id")); assertEquals("Ada Test", item.getString("name"))
        assertEquals("+10000000001", item.getJSONArray("phones").getJSONObject(0).getString("n"))
        assertEquals("mobile", item.getJSONArray("phones").getJSONObject(0).getString("type"))
        val idsMsg = c.await(T.SYNC_IDS)
        assertEquals("[[$a,$b]]", idsMsg.b.getJSONArray("sms").toString())
        assertEquals("[[$call,$call]]", idsMsg.b.getJSONArray("calls").toString())
        assertFalse(idsMsg.b.has("more"))
        val lists = c.await(T.LISTS)
        assertEquals(0, lists.b.getJSONArray("blocked").length())
        assertEquals(0, c.await(T.SMS_SCHEDULED).b.getJSONArray("items").length())
        val unread = c.await(T.SMS_UNREAD)
        assertEquals(listOf(a), (0 until unread.b.getJSONArray("ids").length()).map { unread.b.getJSONArray("ids").getLong(it) })
        assertTrue(unread.b.getBoolean("all"))
        // The order clients rely on: data pages, then what still exists, then the lists.
        val order = c.got.map { it.t }.filter { it in setOf(T.SMS_BATCH, T.CALLS_BATCH, T.CONTACTS_BATCH, T.SYNC_IDS, T.LISTS, T.SMS_SCHEDULED, T.SMS_UNREAD) }
        assertEquals(listOf(T.SMS_BATCH, T.CALLS_BATCH, T.CONTACTS_BATCH, T.SYNC_IDS, T.LISTS, T.SMS_SCHEDULED, T.SMS_UNREAD), order)
        // The client's own name and kind: in the next status's client list.
        app.hub.pushStatus()
        val me = c.await(T.STATUS) { it.b.getJSONArray("clients").getJSONObject(0).optString("name") == "Test phone" }
        assertEquals("android", me.b.getJSONArray("clients").getJSONObject(0).getString("kind"))
    }

    @Test fun incrementalSyncSendsOnlyNewerRowsAndContactsOnlyWhenChanged() {
        val old = Phone.sms("+10000000001", "old")
        val oldCall = Phone.call("+10000000002")
        Phone.contact("Ada Test", listOf("+10000000001" to 2))
        val c = FakeClient(app).connect()
        val newer = Phone.sms("+10000000001", "new")
        c.clear()
        c.send(T.SYNC, JSONObject().put("sms", old).put("calls", oldCall).put("contacts", app.contacts.version()))
        assertEquals(listOf(newer), ids(c.await(T.SMS_BATCH).b.getJSONArray("items")))
        assertEquals(0, c.await(T.CALLS_BATCH).b.getJSONArray("items").length())
        c.await(T.SMS_UNREAD)
        assertTrue("contacts unchanged: not sent again", c.all(T.CONTACTS_BATCH).isEmpty())
        // Every existing id is still listed, so the client keeps the old rows.
        assertEquals("[[$old,$newer]]", c.all(T.SYNC_IDS).single().b.getJSONArray("sms").toString())
    }

    @Test fun bigSyncsArePagedUnderTheRecordLimit() {
        val body = "x".repeat(400)   // weight 120 + 3 per character: about ten texts per 12,000 page
        val all = (1..35).map { Phone.sms("+10000000001", "$it $body") }
        val c = FakeClient(app).connect()
        c.clear()
        c.send(T.SYNC, JSONObject().put("sms", 0).put("calls", 0).put("contacts", ""))
        c.await(T.SMS_UNREAD)
        val pages = c.all(T.SMS_BATCH)
        assertTrue("several pages: ${pages.size}", pages.size >= 3)
        assertEquals(listOf(true) * (pages.size - 1) + false, pages.map { it.b.getBoolean("more") })
        assertEquals(all, pages.flatMap { ids(it.b.getJSONArray("items")) })
        for (p in pages) assertTrue(p.toJson().size < 65_000)
    }

    @Test fun gattRingOvertakesQueuedSyncAndThePagesResumeInOrder() {
        val ids = (1..12).map { Phone.sms("+10000000001", "$it ${"x".repeat(400)}") }
        val c = FakeClient(app, transportLabel = "gatt").connect()
        c.await(T.STATUS)
        c.clear()
        Phone.hubHearsCalls()
        val firstWrite = CountDownLatch(1)
        val release = CountDownLatch(1)
        c.pipe.beforeWrite = {
            c.pipe.beforeWrite = null
            firstWrite.countDown()
            check(release.await(5, TimeUnit.SECONDS))
        }

        try {
            c.send(T.SYNC, JSONObject().put("contacts", app.contacts.version()))
            assertTrue("the first SMS page is in the transport", firstWrite.await(5, TimeUnit.SECONDS))
            Phone.ring("+10000000002")
            // A slow first record should not consume the call's head start.
            ShadowSystemClock.advanceBy(Duration.ofSeconds(1))
            release.countDown()

            c.await(T.CALL_STATE) { it.b.optString("state") == "ringing" }
            assertTrue("bulk pages wait while the call starts", c.none(T.LISTS, ms = 80))
            assertEquals(listOf(T.SMS_BATCH, T.CALL_STATE), c.got.map { it.t }.filter { it in setOf(T.SMS_BATCH, T.CALL_STATE) })

            ShadowSystemClock.advanceBy(Duration.ofSeconds(1))
            c.await(T.SMS_UNREAD)
            val pages = c.all(T.SMS_BATCH)
            assertEquals("the GATT budget splits these texts into one per page", ids.size, pages.size)
            assertEquals(ids, pages.flatMap { ids(it.b.getJSONArray("items")) })
            assertEquals(List(pages.size - 1) { true } + false, pages.map { it.b.getBoolean("more") })
        } finally {
            release.countDown()
        }
    }

    @Test fun gattPagesSparseHistoryIdsWithoutDroppingEitherList() {
        val smsIds = (1..65).map {
            val kept = Phone.sms("+10000000001", "keep $it")
            val gone = Phone.sms("+10000000001", "remove $it")
            Phone.db.delete("sms", "_id = ?", arrayOf(gone.toString()))
            kept
        }
        val call = Phone.call("+10000000002")
        val c = FakeClient(app, transportLabel = "gatt").connect()
        c.send(T.SYNC, JSONObject().put("sms", smsIds.last()).put("calls", call).put("contacts", app.contacts.version()))
        c.await(T.SMS_UNREAD)

        val pages = c.all(T.SYNC_IDS).map { it.b }
        assertEquals(listOf(32, 32, 1), pages.map { it.getJSONArray("sms").length() })
        assertEquals(listOf(true, true, false), pages.map { it.optBoolean("more") })
        assertEquals(smsIds.map { "[$it,$it]" }, pages.flatMap { page ->
            val sms = page.getJSONArray("sms")
            (0 until sms.length()).map { sms.getJSONArray(it).toString() }
        })
        assertEquals(listOf("[[$call,$call]]", "[]", "[]"), pages.map { it.getJSONArray("calls").toString() })
    }

    @Test fun syncIdsAreRangesWithTheDeletedRowsLeftOut() {
        val ids = (1..6).map { Phone.sms("+10000000001", "t$it") }
        Phone.db.delete("sms", "_id IN (${ids[2]}, ${ids[3]})", null)
        val c = FakeClient(app).connect()
        c.clear()
        c.send(T.SYNC, JSONObject().put("sms", 0).put("calls", 0).put("contacts", ""))
        assertEquals("[[${ids[0]},${ids[1]}],[${ids[4]},${ids[5]}]]", c.await(T.SYNC_IDS).b.getJSONArray("sms").toString())
    }

    @Test fun aFailedHistoryReadSkipsDeletionReconciliationUntilTheNextSync() {
        val sms = Phone.sms("+10000000001", "hello")
        val call = Phone.call("+10000000002")
        val c = FakeClient(app).connect()
        val request = JSONObject().put("sms", sms).put("calls", call).put("contacts", app.contacts.version())

        for (failure in Phone.ReadFailure.entries) {
            Phone.smsIdsFailure = failure
            c.send(T.SYNC, request)
            c.await(T.SMS_UNREAD)
            assertTrue("SMS id read failed with $failure", c.all(T.SYNC_IDS).isEmpty())
            Phone.smsIdsFailure = null
            c.clear()

            Phone.callIdsFailure = failure
            c.send(T.SYNC, request)
            c.await(T.SMS_UNREAD)
            assertTrue("Call id read failed with $failure", c.all(T.SYNC_IDS).isEmpty())
            Phone.callIdsFailure = null
            c.clear()
        }

        c.send(T.SYNC, request)
        c.await(T.SMS_UNREAD)
        val history = c.all(T.SYNC_IDS).single().b
        assertEquals("[[$sms,$sms]]", history.getJSONArray("sms").toString())
        assertEquals("[[$call,$call]]", history.getJSONArray("calls").toString())

        c.clear()
        Phone.db.delete("sms", null, null)
        Phone.db.delete("calls", null, null)
        c.send(T.SYNC, request)
        val empty = c.await(T.SYNC_IDS).b
        assertEquals(0, empty.getJSONArray("sms").length())
        assertEquals(0, empty.getJSONArray("calls").length())
    }

    @Test fun aFailedContactsReadSkipsTheFullSnapshotUntilTheNextSync() {
        Phone.contact("Ada Test", listOf("+10000000001" to 2))
        val cachedVersion = app.contacts.version()
        val newContact = Phone.contact("Test Contact", listOf("+10000000002" to 2))
        val c = FakeClient(app).connect()
        val request = JSONObject().put("contacts", cachedVersion)

        for (failure in Phone.ReadFailure.entries) {
            Phone.contactsVersionFailure = failure
            c.send(T.SYNC, request)
            c.await(T.SMS_UNREAD)
            assertTrue("Contacts version read failed with $failure", c.all(T.CONTACTS_BATCH).isEmpty())
            assertEquals(1, c.all(T.SYNC_IDS).size)
            Phone.contactsVersionFailure = null
            c.clear()

            Phone.contactsDataFailure = failure
            c.send(T.SYNC, request)
            c.await(T.SMS_UNREAD)
            assertTrue("Contacts data read failed with $failure", c.all(T.CONTACTS_BATCH).isEmpty())
            assertEquals(1, c.all(T.SYNC_IDS).size)
            Phone.contactsDataFailure = null
            c.clear()
        }

        c.send(T.SYNC, request)
        c.await(T.SMS_UNREAD)
        val synced = c.all(T.CONTACTS_BATCH).single().b
        assertTrue(newContact in ids(synced.getJSONArray("items")))

        c.clear()
        Phone.db.delete("raw_contacts", null, null)
        c.send(T.SYNC, request.put("contacts", synced.getString("version")))
        val empty = c.await(T.CONTACTS_BATCH).b
        assertTrue(empty.getBoolean("full"))
        assertFalse(empty.getBoolean("more"))
        assertEquals(0, empty.getJSONArray("items").length())
    }

    @Test fun syncAfterAReconnectReplacesTheOldLink() {
        val first = FakeClient(app).connect(name = "Test A")
        assertEquals(1, app.hub.conns.size)
        first.close()
        Thread.sleep(100)
        assertEquals(0, app.hub.conns.count { it.isUp })
        FakeClient(app).connect(name = "Test B")
        assertEquals(1, app.hub.conns.count { it.isUp })
    }

    private fun ids(a: JSONArray) = (0 until a.length()).map { a.getJSONObject(it).getLong("id") }
    private operator fun <T> List<T>.times(n: Int) = (0 until n).flatMap { this }
}
