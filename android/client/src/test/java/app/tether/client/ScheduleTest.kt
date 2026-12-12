package app.tether.client

import app.tether.client.model.ClientState
import app.tether.client.model.ScheduleTimes
import app.tether.client.model.ScheduledText
import app.tether.core.T
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar

/** Scheduled texts on the client: asked of the Android phone, shown from its list, sent now or removed; the quick times. */
class ScheduleTest {
    private val link = ClientStateTest.FakeLink()
    private val fx = TestEffects()
    private val s = ClientState(link, fx)

    private fun canSchedule() = s.received(T.STATUS, JSONObject().put("sims", JSONArray()).put("tools", JSONObject().put("schedule", true)), null)

    @Test fun onlyWithAPhoneThatKeepsThem() {
        s.received(T.STATUS, JSONObject().put("sims", JSONArray()).put("tools", JSONObject().put("ussd", true)), null)
        assertFalse(s.canSchedule)
        assertFalse(s.schedule("+10000000001", "hi", fx.clock + 3600_000, null))
        assertTrue(link.sent.none { it.t == T.SMS_SCHEDULE })
    }

    @Test fun scheduledThenListedByThePhone() {
        canSchedule()
        assertTrue(s.schedule("+10000000001", "  Happy birthday!  ", fx.clock + 3600_000, 2, id = "a1"))
        val sent = link.last(T.SMS_SCHEDULE).b
        assertEquals("a1", sent.getString("id")); assertEquals("Happy birthday!", sent.getString("body")); assertEquals(2, sent.getInt("sub"))
        assertEquals(1, s.scheduled.size)
        // The phone's list is what counts (here: also one failed there).
        s.received(T.SMS_SCHEDULED, JSONObject().put("items", JSONArray()
            .put(ScheduledText("b2", "+10000000002", "later", fx.clock + 7200_000, null, "error 1").json())
            .put(ScheduledText("a1", "+10000000001", "Happy birthday!", fx.clock + 3600_000, 2).json())), link.last(T.SMS_SCHEDULE).id)
        assertEquals(listOf("a1", "b2"), s.scheduled.map { it.id })
        assertEquals("error 1", s.scheduled[1].err)
        assertEquals(listOf("a1"), s.scheduledFor("+1 000-000-0001").map { it.id })
    }

    @Test fun sendNowTakesItOffAndSends() {
        canSchedule()
        s.schedule("+10000000001", "hi", fx.clock + 3600_000, null, id = "a1")
        s.sendScheduledNow("a1")
        assertEquals("a1", link.last(T.SMS_UNSCHEDULE).b.getString("id"))
        assertEquals("hi", link.last(T.SMS_SEND).b.getString("body"))
        assertTrue(s.scheduled.isEmpty())
    }

    @Test fun keptAcrossARestart() {
        canSchedule()
        s.schedule("+10000000001", "hi", fx.clock + 3600_000, null, id = "a1")
        val again = ClientState(ClientStateTest.FakeLink(), TestEffects()).apply { load(s.toJson()) }
        assertEquals(listOf("a1"), again.scheduled.map { it.id })
    }

    private fun at(h: Int, m: Int = 0, day: Int = 0) = Calendar.getInstance().apply {
        set(2026, Calendar.NOVEMBER, 28 + day, h, m, 0); set(Calendar.MILLISECOND, 0) }.timeInMillis

    @Test fun quickTimesLeaveOutWhatIsTooClose() {
        assertEquals(listOf(at(18), at(21), at(9, day = 1)), ScheduleTimes.quick(at(10)).map { it.at })
        assertEquals(listOf(ScheduleTimes.Kind.TONIGHT, ScheduleTimes.Kind.TOMORROW_MORNING), ScheduleTimes.quick(at(17, 30)).map { it.kind })
        assertEquals(listOf(ScheduleTimes.Kind.TOMORROW_MORNING), ScheduleTimes.quick(at(20, 15)).map { it.kind })
    }
}
