package app.tether.client

import app.tether.client.model.ClientState
import app.tether.client.model.Effects
import app.tether.client.model.LinkPort
import app.tether.client.model.Problem
import app.tether.client.model.ScheduledText
import app.tether.core.CallEntry
import app.tether.core.Phone
import app.tether.core.Sms
import app.tether.core.T
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The protocol §5 messages ClientStateTest leaves out, one by one: what each one the Android phone sends does to the
 * synced state and the notifications, and the body of each one the client's screens send.
 */
class ClientMessagesTest {
    /** Effects that keep every argument: which notifications were shown or cleared, with which names. */
    class RecordingEffects : Effects {
        var clock = 1_700_000_000_000L
        val shown = ArrayList<String>()
        val cleared = ArrayList<Long>()
        val clearedIds = ArrayList<List<Long>>()
        val timers = ArrayList<() -> Unit>()
        var saves = 0
        override fun showSms(m: Sms, from: String?, sim: String?) { shown += "sms ${m.id} $from $sim" }
        override fun showMissedCall(c: CallEntry, from: String?, sim: String?) { shown += "missed ${c.id} $from $sim" }
        override fun clearSms(thread: Long) { cleared += thread }
        override fun clearSmsIds(ids: List<Long>) { clearedIds += ids }
        override fun schedule(ms: Long, block: () -> Unit) { timers += block }
        override fun save(json: String) { saves++ }
        override fun now() = clock
    }

    private val link = ClientStateTest.FakeLink()
    private val fx = RecordingEffects()
    private val s = ClientState(link, fx)
    private val now get() = fx.clock

    private fun rx(t: String, b: JSONObject = JSONObject(), re: Int? = null) = s.received(t, b, re)
    private fun sms(id: Long, thread: Long = 7, addr: String = "+10000000001", body: String = "b$id", date: Long = now - 1000,
                    box: Int = 1, read: Boolean = false, sub: Int? = null) = Sms(id, thread, addr, body, date, box, read, sub)
    private fun batch(vararg items: Sms) = rx(T.SMS_BATCH, JSONObject().put("items", JSONArray(items.map { it.json() })).put("more", false))
    private fun call(id: Long, type: Int = 1, num: String = "+10000000003", date: Long = now - 1000, sub: Int? = null) =
        CallEntry(id, num, null, date, 0, type, sub)
    private fun calls(vararg c: CallEntry) = rx(T.CALLS_BATCH, JSONObject().put("items", JSONArray(c.map { it.json() })).put("more", false))
    private fun twoSims() = rx(T.STATUS, JSONObject().put("tools", JSONObject().put("schedule", true))
        .put("sims", JSONArray().put(JSONObject().put("slot", 0).put("sub", 3).put("name", "Work")).put(JSONObject().put("slot", 1).put("sub", 2).put("name", "Home"))))
    private fun contact(id: Long, name: String, vararg numbers: String, photo: String? = null) = JSONObject().put("id", id).put("name", name)
        .put("phones", JSONArray(numbers.map { JSONObject().put("n", it).put("type", "mobile") })).put("emails", JSONArray())
        .apply { photo?.let { put("photo", it) } }
    private fun contacts(vararg c: JSONObject) =
        rx(T.CONTACTS_BATCH, JSONObject().put("items", JSONArray(c.toList())).put("more", false).put("full", true).put("version", "v9"))

    // ------------------------------------------------------------------ net.set: data SIM, network mode, Share VPN

    @Test fun dataSimNetworkModeAndShareSendTheirFields() {
        s.setDataSim(2)
        val sub = link.last(T.NET_SET)
        assertEquals("dataSub", sub.b.getString("what")); assertTrue(sub.b.getBoolean("on")); assertEquals(2, sub.b.getInt("sub"))
        assertTrue("an answer is expected", sub.id > 0)
        assertEquals("dataSub", s.netPending)
        s.setNetworkMode(1, "4G")
        assertEquals("one switch at a time: the screen greys the others out", 1, link.sent.count { it.t == T.NET_SET })
        rx(T.NET_STATE, JSONObject().put("data", true).put("dataSub", 2).put("rat", JSONArray().put(JSONObject().put("slot", 1).put("mode", "3G"))), re = sub.id)
        assertNull(s.netPending); assertNull(s.netError)
        assertEquals(2, s.net!!.getInt("dataSub"))
        s.setNetworkMode(1, "4G")
        val rat = link.last(T.NET_SET).b
        assertEquals("rat", rat.getString("what")); assertTrue(rat.getBoolean("on")); assertEquals(1, rat.getInt("slot")); assertEquals("4G", rat.getString("mode"))
        assertEquals("rat1", s.netPending)
        rx(T.NET_STATE, JSONObject().put("data", true), re = link.last(T.NET_SET).id)
        s.setNet("share", true)
        val share = link.last(T.NET_SET).b
        assertEquals("share", share.getString("what")); assertTrue(share.getBoolean("on")); assertFalse(share.has("sub"))
    }

    @Test fun aSwitchRequestThatCouldNotBeSentSaysNoAnswerAtOnce() {
        val lost = object : LinkPort {
            override val isConnected = true
            override fun send(t: String, b: JSONObject, expectReply: Boolean) = 0   // the link went in the meantime
        }
        val st = ClientState(lost, fx)
        st.setNet("data", true)
        assertNull(st.netPending)
        assertEquals(Problem.NO_ANSWER, st.netError)
        assertTrue("no timer for a request that never left", fx.timers.isEmpty())
    }

    // ------------------------------------------------------------------ selftest

    @Test fun selftestAsksAgainAndKeepsTheAnswer() {
        rx(T.SELFTEST_RESULT, JSONObject().put("methods", JSONArray().put(JSONObject().put("name", "intercept").put("ok", true).put("note", "tone 9.1")))
            .put("chosen", "intercept"))
        assertEquals("intercept", s.selftest!!.getString("chosen"))
        s.runSelftest()
        assertNull("the old result goes while the new one runs", s.selftest)
        val asked = link.last(T.SELFTEST)
        assertTrue(asked.id > 0); assertEquals(0, asked.b.length())
        rx(T.SELFTEST_RESULT, JSONObject().put("methods", JSONArray()), re = asked.id)
        assertEquals(0, s.selftest!!.getJSONArray("methods").length())
    }

    // ------------------------------------------------------------------ contacts: add, update, star

    @Test fun contactAddAndUpdateSendTheirBodies() {
        s.addContact("New Test", listOf(Phone("+10000000006", "mobile"), Phone("+10000000007", "other", "Satellite")), listOf("new@example.invalid"))
        val add = link.last(T.CONTACT_ADD)
        assertTrue(add.id > 0)
        assertEquals("New Test", add.b.getString("name"))
        assertEquals("+10000000006", add.b.getJSONArray("phones").getJSONObject(0).getString("n"))
        assertFalse("no label: Android's own kind", add.b.getJSONArray("phones").getJSONObject(0).has("label"))
        assertEquals("Satellite", add.b.getJSONArray("phones").getJSONObject(1).getString("label"))
        assertEquals("new@example.invalid", add.b.getJSONArray("emails").getString(0))
        assertTrue("nothing kept here until the phone's contacts come", s.contacts.isEmpty())

        contacts(contact(5, "Old Test", "+10000000006"))
        s.updateContact(5, "Renamed Test", listOf(Phone("+10000000008", "work")), emptyList())
        assertEquals("shown at once", "Renamed Test", s.contacts.single().name)
        assertEquals("Renamed Test", s.name("+1 000 000 0008")); assertNull("the old number no longer names it", s.name("+10000000006"))
        val up = link.last(T.CONTACT_UPDATE).b
        assertEquals(5L, up.getLong("id")); assertEquals("Renamed Test", up.getString("name"))
        assertEquals("work", up.getJSONArray("phones").getJSONObject(0).getString("type"))
        assertEquals(0, up.getJSONArray("emails").length())
        val syncs = link.sent.count { it.t == T.SYNC }
        rx(T.CONTACT_RESULT, JSONObject().put("ok", true).put("id", 5), re = link.last(T.CONTACT_UPDATE).id)
        assertNull("saved: nothing to say", s.problem)
        assertEquals("the phone's version is fetched", syncs + 1, link.sent.count { it.t == T.SYNC })
    }

    @Test fun contactChangesNeedTheLink() {
        contacts(contact(5, "Old Test", "+10000000006"))
        link.isConnected = false
        s.addContact("X Test", emptyList(), emptyList())
        s.updateContact(5, "Changed Test", emptyList(), emptyList())
        s.setStarred(5L, true)
        assertEquals(Problem(Problem.NOT_CONNECTED), s.problem)
        assertTrue(link.sent.isEmpty())
        assertEquals("Old Test", s.contacts.single().name); assertFalse(s.contacts.single().starred)
    }

    @Test fun contactPhotosAreFoundByNumber() {
        contacts(contact(1, "Amy Test", "+10000000001", photo = "AAAA"), contact(2, "Bob Test", "+10000000002"))
        assertEquals("AAAA", s.photo("1 000 000 0001")); assertNull(s.photo("+10000000002")); assertNull(s.photo("+10000000009"))
    }

    // ------------------------------------------------------------------ calls.delete / calls.deleted

    @Test fun clearRecentsSendsAllAndEmptiesAtOnce() {
        calls(call(1), call(2))
        s.clearRecents()
        assertTrue(link.last(T.CALLS_DELETE).b.getBoolean("all"))
        assertTrue(link.last(T.CALLS_DELETE).id > 0)
        assertTrue(s.recents.isEmpty())
        link.isConnected = false
        calls(call(3))
        s.clearRecents(); s.deleteRecents(listOf(3))
        assertEquals("kept without the link", listOf(3L), s.recents.map { it.id })
        assertEquals(Problem(Problem.NOT_CONNECTED), s.problem)
        assertEquals(1, link.sent.count { it.t == T.CALLS_DELETE })
    }

    @Test fun aRefusedCallsDeleteSaysSoAndResyncsInFull() {
        calls(call(1), call(2))
        s.deleteRecents(listOf(1))
        rx(T.CALLS_DELETED, JSONObject().put("ok", false).put("err", "no permission"))
        assertEquals(Problem(Problem.NOT_DELETED, "no permission"), s.problem)
        val sync = link.last(T.SYNC).b
        assertEquals("the full sync brings the row back", 0L, sync.getLong("calls")); assertEquals(0L, sync.getLong("sms"))
    }

    @Test fun callsBatchMergesByIdNewestFirst() {
        calls(call(1, date = now - 3000), call(2, date = now - 1000))
        calls(call(3, date = now - 2000), call(1, type = 2, date = now - 3000))
        assertEquals(listOf(2L, 3L, 1L), s.recents.map { it.id })
        assertEquals("a row sent again replaces it", 2, s.recents.last().type)
        calls(*Array(3005) { call(10L + it, date = now - 10_000_000 + it) })
        assertEquals("the newest 3000 are kept", 3000, s.recents.size)
        assertEquals(2L, s.recents.first().id)
    }

    // ------------------------------------------------------------------ sms.schedule / sms.unschedule / sms.scheduled

    @Test fun unscheduleTakesItOffAndNeedsTheLink() {
        twoSims()
        assertTrue(s.schedule("+10000000001", "later", now + 3600_000, 3, id = "a1"))
        assertTrue(s.unschedule("a1"))
        val un = link.last(T.SMS_UNSCHEDULE)
        assertEquals("a1", un.b.getString("id")); assertTrue(un.id > 0)
        assertTrue(s.scheduled.isEmpty())
        s.schedule("+10000000001", "later", now + 3600_000, 3, id = "a2")
        link.isConnected = false
        assertFalse(s.unschedule("a2"))
        assertEquals("kept: the phone still sends it", listOf("a2"), s.scheduled.map { it.id })
        assertEquals(Problem(Problem.NOT_CONNECTED), s.problem)
    }

    @Test fun aRefusedScheduleSaysWhyAndThePhonesListWins() {
        twoSims()
        s.schedule("+10000000001", "x".repeat(10), now + 3600_000, null, id = "a1")
        rx(T.SMS_SCHEDULED, JSONObject().put("items", JSONArray()).put("err", "time over 400 days ahead"), re = link.last(T.SMS_SCHEDULE).id)
        assertEquals(Problem(Problem.OTHER, "time over 400 days ahead"), s.problem)
        assertTrue("not kept there, so not shown here", s.scheduled.isEmpty())
        // Another client's list, pushed without re, replaces this one's as well.
        rx(T.SMS_SCHEDULED, JSONObject().put("items", JSONArray().put(ScheduledText("b1", "+10000000002", "hi", now + 60_000, 2, "missed: phone was off").json())))
        assertEquals(listOf("b1"), s.scheduled.map { it.id })
        assertEquals("missed: phone was off", s.scheduled.single().err)
    }

    @Test fun schedulingTakesTheDraftAndRefusesEmptyTexts() {
        twoSims()
        s.setDraft("see you", "+10000000001")
        assertFalse(s.schedule("+10000000001", "   ", now + 3600_000, null))
        assertTrue(link.sent.none { it.t == T.SMS_SCHEDULE })
        assertEquals("see you", s.draft("+10000000001"))
        s.schedule("+10000000001", "see you", now + 3600_000, null, id = "a1")
        assertEquals("the draft went into the scheduled text", "", s.draft("+1 000 000 0001"))
        val sched = link.last(T.SMS_SCHEDULE).b
        assertEquals(now + 3600_000, sched.getLong("at")); assertFalse("no SIM chosen: the phone's default", sched.has("sub"))
        s.schedule("+10000000001", "see you at 8", now + 7200_000, null, id = "a1")
        assertEquals("the same id replaces it", listOf("see you at 8"), s.scheduled.map { it.body })
        s.sendScheduledNow("nope")
        assertTrue("an unknown id sends nothing", link.sent.none { it.t == T.SMS_UNSCHEDULE || it.t == T.SMS_SEND })
    }

    // ------------------------------------------------------------------ stars, delivery state, placeholders

    @Test fun starredTextsStayUntilTheTextIsGone() {
        batch(sms(1), sms(2), sms(3, thread = 9))
        s.setStarred(listOf(1L, 2L, 3L), true)
        assertTrue(s.isStarred(1) && s.isStarred(2) && s.isStarred(3))
        val copy = ClientState(ClientStateTest.FakeLink(), RecordingEffects()).apply { load(JSONObject(s.toJson().toString())) }
        assertTrue("kept across a restart", copy.isStarred(2))
        s.setStarred(listOf(2L), false)
        assertFalse(s.isStarred(2))
        s.deleteMessages(listOf(1))
        assertFalse("deleted here", s.isStarred(1))
        rx(T.SMS_DELETED, JSONObject().put("ok", true).put("ids", JSONArray()).put("thread", 9))
        assertFalse("its conversation deleted on another client", s.isStarred(3))
        assertTrue(s.starred.isEmpty())
    }

    @Test fun deliveryStateSurvivesARestart() {
        s.sendSms("+10000000002", "hi", null)
        val req = link.last(T.SMS_SEND)
        rx(T.SMS_RESULT, JSONObject().put("ok", true).put("state", "sent"), re = req.id)
        rx(T.SMS_NEW, JSONObject().put("item", sms(50, thread = 11, addr = "+10000000002", body = "hi", date = now, box = 2, read = true).json()))
        s.sendSms("+10000000002", "and you?", null)
        rx(T.SMS_RESULT, JSONObject().put("ok", true).put("state", "delivered"), re = link.last(T.SMS_SEND).id)
        val delivered = s.sms.single { it.body == "and you?" }.id
        val copy = ClientState(ClientStateTest.FakeLink(), RecordingEffects()).apply { load(JSONObject(s.toJson().toString())) }
        assertEquals("sent", copy.deliveryOf(50))
        assertEquals("delivered", copy.deliveryOf(delivered))
    }

    @Test fun aPlaceholdersConversationFollowsTheRealThread() {
        val moves = ArrayList<Pair<Long, Long>>()
        s.onThreadMoved = { from, to -> moves += from to to }
        s.sendSms("+10000000005", "first text", null)
        val placeholder = s.sms.single()
        assertTrue("a conversation that exists only here", placeholder.thread < 0)
        assertEquals(placeholder.thread, s.threadFor("+1 000 000 0005"))
        rx(T.SMS_NEW, JSONObject().put("item", sms(60, thread = 42, addr = "+10000000005", body = "first text", date = now, box = 2, read = true).json()))
        assertEquals("the open thread screen follows", listOf(placeholder.thread to 42L), moves)
        assertEquals(42L, s.threadFor("+10000000005"))
        assertEquals(listOf(60L), s.sms.map { it.id })
    }

    // ------------------------------------------------------------------ notifications: names, SIMs, clearing

    @Test fun notificationsSayWhoAndOnWhichSim() {
        twoSims()
        contacts(contact(1, "Amy Test", "+10000000001"))
        batch(sms(1))   // a first sync never notifies
        rx(T.SMS_NEW, JSONObject().put("item", sms(2, addr = "+1 000 000 0001", sub = 3).json()))
        rx(T.SMS_NEW, JSONObject().put("item", sms(3, thread = 8, addr = "+10000000004", sub = 2).json()))
        calls(call(1))   // the first call sync: history, not missed
        calls(call(2, type = 3, num = "+10000000001", sub = 2), call(3, type = 3, num = "+10000000004", sub = 3))
        assertEquals(listOf("sms 2 Amy Test Work", "sms 3 null Home", "missed 2 Amy Test Home", "missed 3 null Work"), fx.shown)
        rx(T.STATUS, JSONObject().put("sims", JSONArray().put(JSONObject().put("slot", 0).put("sub", 3).put("name", "Work"))))
        rx(T.SMS_NEW, JSONObject().put("item", sms(4, sub = 3).json()))
        assertEquals("one SIM: no SIM name", "sms 4 Amy Test null", fx.shown.last())
    }

    @Test fun deliveredNotificationsAreClearedWhenTheirTextsAreSeenOrGone() {
        batch(sms(1), sms(2), sms(3, thread = 9), sms(4, thread = 10))
        s.markRead(7)
        assertEquals(listOf(7L), fx.cleared)
        assertEquals("read up to the newest", 2L, link.last(T.SMS_READ).b.getLong("upTo"))
        rx(T.SMS_READ, JSONObject().put("thread", 9).put("upTo", 3))   // read on the phone or another client
        rx(T.LISTS, JSONObject().put("blocked", JSONArray()).put("muted", JSONArray(listOf(10L))))
        assertEquals(listOf(7L, 9L, 10L), fx.cleared)
        rx(T.SMS_DELETED, JSONObject().put("ok", true).put("ids", JSONArray(listOf(4L))))
        assertEquals(listOf(listOf(4L)), fx.clearedIds)
        batch(sms(5, thread = 11), sms(6, thread = 12))
        // Read on the phone itself: only conversations with nothing unread left lose their notification.
        rx(T.SMS_UNREAD, JSONObject().put("ids", JSONArray(listOf(6L))).put("all", true))
        assertTrue(11L in fx.cleared); assertFalse(12L in fx.cleared)
    }

    // ------------------------------------------------------------------ what the client does not use, and odd answers

    @Test fun phoneToolsAnswersThisClientDoesNotUseAreIgnored() {
        // phone.finding, ringer.result and audio.stats are for clients with those screens (the iPhone): nothing changes.
        batch(sms(1))
        val before = s.toJson().toString(); val saves = fx.saves
        assertFalse(rx(T.PHONE_FINDING, JSONObject().put("on", true)))
        assertFalse(rx(T.RINGER_RESULT, JSONObject().put("ok", false).put("mode", "silent").put("err", "no Do Not Disturb access")))
        assertFalse(rx(T.AUDIO_STATS, JSONObject().put("summary", "down 900 up 900")))
        assertNull(s.problem)
        assertEquals(before, s.toJson().toString()); assertEquals(saves, fx.saves)
    }

    @Test fun aCarrierAnswerNobodyHereAskedForIsIgnored() {
        rx(T.USSD_RESULT, JSONObject().put("ok", true).put("text", "another client's balance"), re = 5)
        assertNull(s.ussdAnswer); assertNull(s.ussdPending)
        s.sendUssd("*123#", null)
        // An answer pushed without re (an older Android phone) still answers the code waiting here.
        rx(T.USSD_RESULT, JSONObject().put("ok", true).put("text", "Balance: 5"))
        assertEquals("Balance: 5", s.ussdAnswer?.text)
        assertEquals("*123#", s.ussdAnswer?.code)
    }

    @Test fun linkUpClearsTheLastProblem() {
        link.isConnected = false
        s.deleteRecents(listOf(1)); s.addContact("X", emptyList(), emptyList())
        assertEquals(Problem.NOT_CONNECTED, s.problem?.kind)
        link.isConnected = true
        s.linkUp(listOf("pcmu"), "android", "Test phone")
        assertNull(s.problem)
        assertEquals("pcmu", link.last(T.SYNC).b.getJSONArray("codecs").getString(0))
        assertFalse("no extensions: no caps", link.last(T.SYNC).b.has("caps"))
    }

    @Test fun unpairingForgetsEverythingOfTheOldPhone() {
        twoSims()
        batch(sms(1), sms(2, thread = 9))
        calls(call(1))
        contacts(contact(1, "Amy Test", "+10000000001", photo = "AAAA"))
        rx(T.LISTS, JSONObject().put("blocked", JSONArray(listOf("+10000000009"))).put("muted", JSONArray(listOf(9L))).put("system", true))
        s.schedule("+10000000001", "later", now + 3600_000, 3, id = "a1")
        s.setStarred(listOf(1L), true); s.setDraft("draft", "+10000000004"); s.setPreferredSim(2, "+10000000004"); s.markRead(7)
        rx(T.NET_STATE, JSONObject().put("data", true))
        link.isConnected = false; s.sendSms("+10000000004", "later", null)
        s.wipe()
        assertTrue(s.sms.isEmpty() && s.recents.isEmpty() && s.contacts.isEmpty() && s.scheduled.isEmpty() && s.outbox.isEmpty())
        assertTrue(s.starred.isEmpty() && s.readUpTo.isEmpty() && s.drafts.isEmpty() && s.threadSim.isEmpty())
        assertNull(s.status); assertNull(s.net); assertNull(s.smsSyncedUpTo)
        assertFalse(s.isBlocked("+10000000009")); assertFalse(s.isMuted(9)); assertFalse(s.lists.system)
        assertNull(s.name("+10000000001")); assertNull(s.photo("+10000000001"))
        assertEquals("", s.contactsVersion)
        val saved = JSONObject(s.toJson().toString())
        assertEquals(0, saved.getJSONArray("sms").length()); assertFalse(saved.has("status"))
    }
}
