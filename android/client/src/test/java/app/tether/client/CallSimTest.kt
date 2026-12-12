package app.tether.client

import app.tether.client.model.CallSim
import app.tether.client.model.CallSimDecision
import app.tether.client.model.CallSimSetting
import app.tether.client.model.ClientState
import app.tether.core.T
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

/** Link › SIM for calls (#81): which SIM a call takes when its screen has none of its own (as the iPhone's CallSimTests). */
class CallSimTest {
    private val two = listOf(3, 2)   // subscription ids of SIM 1 and SIM 2
    private fun dial(sub: Int?) = CallSimDecision.Dial(sub)

    @Test fun storedValuesRoundTripAndUnknownReadsAsPhoneDefault() {
        for (s in listOf(CallSimSetting.PhoneDefault, CallSimSetting.Ask, CallSimSetting.Sim(3))) assertEquals(s, CallSimSetting.of(s.stored))
        assertEquals("never set: as before the setting", CallSimSetting.PhoneDefault, CallSimSetting.of(null))
        assertEquals(CallSimSetting.PhoneDefault, CallSimSetting.of("someday"))
    }

    @Test fun phoneDefaultKeepsTheConversationSimThenThePhones() {
        assertEquals(dial(2), CallSim.decide(CallSimSetting.PhoneDefault, remembered = 2, phoneDefault = 3, sims = two))
        assertEquals(dial(3), CallSim.decide(CallSimSetting.PhoneDefault, remembered = null, phoneDefault = 3, sims = two))
        assertEquals(dial(null), CallSim.decide(CallSimSetting.PhoneDefault, remembered = null, phoneDefault = null, sims = two))
    }

    @Test fun theSettingsSimWinsOverTheConversations() {
        assertEquals(dial(3), CallSim.decide(CallSimSetting.Sim(3), remembered = 2, phoneDefault = 2, sims = two))
        assertEquals(dial(2), CallSim.decide(CallSimSetting.Sim(2), remembered = null, phoneDefault = 3, sims = two))
    }

    @Test fun askEveryTimeAsksWhateverWasRemembered() {
        assertEquals(CallSimDecision.Ask, CallSim.decide(CallSimSetting.Ask, remembered = 2, phoneDefault = 3, sims = two))
        assertEquals(CallSimDecision.Ask, CallSim.decide(CallSimSetting.Ask, remembered = null, phoneDefault = null, sims = two))
    }

    @Test fun oneSimIgnoresTheSetting() {
        assertEquals(dial(3), CallSim.decide(CallSimSetting.Ask, remembered = null, phoneDefault = 3, sims = listOf(3)))
        assertEquals(dial(3), CallSim.decide(CallSimSetting.Sim(2), remembered = null, phoneDefault = 3, sims = listOf(3)))
        assertEquals(dial(null), CallSim.decide(CallSimSetting.Ask, remembered = null, phoneDefault = null, sims = emptyList()))
    }

    @Test fun aMissingSimFallsBackToThePhonesDefault() {
        assertEquals(dial(3), CallSim.decide(CallSimSetting.Sim(7), remembered = null, phoneDefault = 3, sims = two))
        assertEquals(dial(2), CallSim.decide(CallSimSetting.Sim(7), remembered = 2, phoneDefault = 3, sims = two))
        assertEquals(dial(3), CallSim.decide(CallSimSetting.PhoneDefault, remembered = 7, phoneDefault = 3, sims = two))
        assertEquals(CallSimSetting.PhoneDefault, CallSimSetting.Sim(7).effective(two))
        assertEquals(CallSimSetting.Sim(2), CallSimSetting.Sim(2).effective(two))
    }

    /** A call started in the Phone app without a SIM account cannot ask: "Ask every time" reads as the phone's default. */
    @Test fun withoutAskingAskReadsAsThePhonesDefault() {
        assertEquals(2, CallSim.withoutAsking(CallSimSetting.Ask, remembered = 2, phoneDefault = 3, sims = two))
        assertEquals(3, CallSim.withoutAsking(CallSimSetting.Ask, remembered = null, phoneDefault = 3, sims = two))
        assertEquals(2, CallSim.withoutAsking(CallSimSetting.Sim(2), remembered = 3, phoneDefault = 3, sims = two))
    }

    /** The synced state: the Android phone's SIMs and default, and the SIM chosen in a conversation. */
    @Test fun theStateUsesItsSimsDefaultAndConversationSim() {
        val s = ClientState(ClientStateTest.FakeLink(), TestEffects())
        s.received(T.STATUS, JSONObject().put("defaultSub", 3).put("sims", JSONArray()
            .put(JSONObject().put("slot", 0).put("sub", 3).put("name", "Personal"))
            .put(JSONObject().put("slot", 1).put("sub", 2).put("name", "Work"))), null)
        s.setPreferredSim(2, "+10000000001")
        assertEquals(dial(2), s.callSim(CallSimSetting.PhoneDefault, "+1 000 000 0001"))
        assertEquals("a call from another app has no conversation", dial(3), s.callSim(CallSimSetting.PhoneDefault, null))
        assertEquals(dial(3), s.callSim(CallSimSetting.Sim(3), "+10000000001"))
        assertEquals(CallSimDecision.Ask, s.callSim(CallSimSetting.Ask, "+10000000001"))
        assertEquals(2, s.callSimWithoutAsking(CallSimSetting.Ask, "+10000000001"))
    }
}
