package app.tether.client

import app.tether.client.model.CallSimDecision
import app.tether.client.model.CallSimSetting
import app.tether.client.model.ClientState
import app.tether.client.model.TextSim
import app.tether.core.Sms
import app.tether.core.T
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Link › SIM for texts and the conversation's own SIM (#97): which SIM a text takes (as the iPhone's TextSimTests). */
class TextSimTest {
    private val two = listOf(3, 2)   // subscription ids of SIM 1 and SIM 2

    private val link = ClientStateTest.FakeLink()
    private val fx = TestEffects()
    private val s = ClientState(link, fx).apply {
        received(T.STATUS, JSONObject().put("defaultSub", 3).put("sims", JSONArray()
            .put(JSONObject().put("slot", 0).put("sub", 3).put("name", "Personal"))
            .put(JSONObject().put("slot", 1).put("sub", 2).put("name", "Work"))), null)
    }
    private val now get() = fx.clock

    private fun sms(id: Long, thread: Long = 1, addr: String = "+10000000001", date: Long, sub: Int?, incoming: Boolean = true) =
        Sms(id, thread, addr, "b$id", date, if (incoming) 1 else 2, true, sub)
    private fun live(m: Sms) { s.received(T.SMS_NEW, JSONObject().put("item", m.json()), null) }
    private fun batch(vararg items: Sms) =
        s.received(T.SMS_BATCH, JSONObject().put("items", JSONArray(items.map { it.json() })).put("more", false), null)
    private fun minutesAgo(n: Int) = now - n * 60_000L

    @Test fun theSettingStoresDefaultOrASim() {
        assertNull("never set: the phone's default, as before the setting", TextSim.setting(null))
        assertNull(TextSim.setting(TextSim.PHONE_DEFAULT))
        assertNull(TextSim.setting("someday"))
        assertEquals(2, TextSim.setting("2"))
    }

    /** The conversation's SIM wins over the setting, which wins over the phone's default. */
    @Test fun orderOfChoice() {
        assertEquals(2, TextSim.resolve(conversation = 2, setting = 3, phoneDefault = 3, sims = two))
        assertEquals(2, TextSim.resolve(conversation = null, setting = 2, phoneDefault = 3, sims = two))
        assertEquals(3, TextSim.resolve(conversation = null, setting = null, phoneDefault = 3, sims = two))
        assertNull(TextSim.resolve(conversation = null, setting = null, phoneDefault = null, sims = two))
    }

    /** A SIM that is not in the Android phone is skipped; with no SIM list yet a choice stands. */
    @Test fun aSimThatIsGoneFallsThrough() {
        assertEquals(2, TextSim.resolve(conversation = 7, setting = 2, phoneDefault = 3, sims = two))
        assertEquals(3, TextSim.resolve(conversation = 7, setting = 9, phoneDefault = 3, sims = two))
        assertEquals(7, TextSim.resolve(conversation = 7, setting = null, phoneDefault = null, sims = emptyList()))
        assertEquals("a negative id names no SIM", 3, TextSim.resolve(conversation = -1, setting = null, phoneDefault = 3, sims = two))
    }

    @Test fun lastIncomingIsTheNewestTextFromTheOtherSide() {
        val texts = listOf(sms(1, date = 1000, sub = 3), sms(2, date = 3000, sub = 2),
            sms(3, date = 4000, sub = 3, incoming = false),   // our own text says nothing
            sms(4, thread = 2, addr = "+10000000002", date = 5000, sub = 3))
        assertEquals("any notation of the number, the newest text", 2, TextSim.lastIncoming(texts, "(000) 000-0001"))
        assertEquals(3, TextSim.lastIncoming(texts, "+10000000002"))
        assertNull(TextSim.lastIncoming(texts, "+10000000009"))
        assertNull(TextSim.lastIncoming(texts, ""))
        assertNull(TextSim.lastIncoming(listOf(sms(5, date = 1, sub = null), sms(6, date = 2, sub = -1)), "+10000000001"))
    }

    @Test fun noHistoryAndNoSettingTakesThePhonesDefault() {
        assertEquals(3, s.preferredSim("+10000000005"))
    }

    /** A new message to a number without history starts on the setting's SIM. */
    @Test fun theSettingDecidesForANewMessage() {
        assertEquals(2, s.preferredSim("+10000000005", setting = 2))
        assertEquals("a SIM that is not in the phone", 3, s.preferredSim("+10000000005", setting = 9))
    }

    /** The contact wrote to SIM 3: the reply goes out on SIM 3, whatever the setting says. */
    @Test fun aReplyGoesOutOnTheSimTheTextCameIn() {
        live(sms(1, date = minutesAgo(1), sub = 3))
        assertEquals(3, s.preferredSim("+10000000001", setting = 2))
        assertEquals("another number keeps following the setting", 2, s.preferredSim("+10000000005", setting = 2))
    }

    /** A newer text on the other SIM moves the conversation, also over a SIM chosen in it; our own texts do not. */
    @Test fun theNewestTextWins() {
        live(sms(1, date = minutesAgo(5), sub = 2))
        s.setPreferredSim(3, "+10000000001")
        assertEquals("chosen in the conversation", 3, s.preferredSim("+10000000001"))
        live(sms(2, date = minutesAgo(1), sub = 2))
        assertEquals("the contact wrote again on SIM 2", 2, s.preferredSim("+10000000001"))
        live(sms(3, date = now, sub = 3, incoming = false))
        assertEquals("our own text does not change it", 2, s.preferredSim("+10000000001"))
    }

    /** Texts of a first sync are history: a conversation takes its SIM from its newest incoming text, and a SIM chosen
     *  in a conversation is not overwritten by it. */
    @Test fun aFirstSyncDoesNotOverwriteAChoice() {
        s.setPreferredSim(3, "+10000000002")
        s.requestSync(false, listOf("opus"), "android", "Test")
        batch(sms(1, date = 1000, sub = 3), sms(2, date = 2000, sub = 2), sms(3, thread = 2, addr = "+10000000002", date = 3000, sub = 2))
        assertEquals("newest incoming text of the conversation", 2, s.preferredSim("+10000000001"))
        assertEquals("the choice made in the conversation stands", 3, s.preferredSim("+10000000002"))
    }

    /** Texts that arrived while the link was down count as live ones, oldest first, so the newest one decides. */
    @Test fun textsMissedWhileAwayFollowTheirSim() {
        s.requestSync(false, listOf("opus"), "android", "Test")
        batch(sms(1, date = minutesAgo(60), sub = 3))
        s.setPreferredSim(3, "+10000000001")
        s.requestSync(false, listOf("opus"), "android", "Test")   // has history to build on: an incremental sync
        batch(sms(3, date = minutesAgo(2), sub = 2), sms(2, date = minutesAgo(9), sub = 3))
        assertEquals(2, s.preferredSim("+10000000001"))
    }

    @Test fun anUnnamedSimChangesNothing() {
        s.setPreferredSim(3, "+10000000001")
        live(sms(1, date = minutesAgo(1), sub = null))
        assertEquals(3, s.preferredSim("+10000000001"))
    }

    /** Texts move a conversation's texts, never its calls: with SIM for calls on Phone's default a call takes only a
     *  SIM picked in the conversation, as in 1.3.5 (#81). */
    @Test fun aTextDoesNotMoveCalls() {
        live(sms(1, date = minutesAgo(5), sub = 2))
        assertEquals("the reply goes out on SIM 2", 2, s.preferredSim("+10000000001"))
        assertEquals("nothing picked: the phone's default for calls", CallSimDecision.Dial(3), s.callSim(CallSimSetting.PhoneDefault, "+10000000001"))
        s.setPreferredSim(2, "+10000000001")
        live(sms(2, date = minutesAgo(1), sub = 3))
        assertEquals("texts follow the newest text", 3, s.preferredSim("+10000000001"))
        assertEquals("calls keep the SIM picked in the conversation", CallSimDecision.Dial(2), s.callSim(CallSimSetting.PhoneDefault, "+10000000001"))
        assertEquals(2, s.callSimWithoutAsking(CallSimSetting.Ask, "+10000000001"))
    }

    /** Saved and loaded; a state saved by 1.3.5 or older (no textSim) keeps a SIM picked in a conversation. */
    @Test fun savedStateKeepsBothAndOldStatesKeepTheirChoice() {
        s.setPreferredSim(2, "+10000000001")
        live(sms(1, date = minutesAgo(1), sub = 3))
        val json = s.toJson()
        val copy = ClientState(ClientStateTest.FakeLink(), TestEffects()).apply { load(JSONObject(json.toString())) }
        assertEquals(3, copy.preferredSim("+10000000001"))
        assertEquals(CallSimDecision.Dial(2), copy.callSim(CallSimSetting.PhoneDefault, "+10000000001"))
        json.remove("textSim")
        val old = ClientState(ClientStateTest.FakeLink(), TestEffects()).apply { load(JSONObject(json.toString())) }
        assertTrue(old.textSim.isEmpty())
        assertEquals("the pick stands until a new text", 2, old.preferredSim("+10000000001"))
        copy.wipe()
        assertTrue(copy.textSim.isEmpty() && copy.threadSim.isEmpty())
    }
}
