package app.tether.client.screens

import android.app.Activity
import android.content.Intent
import app.tether.client.ClientApp
import app.tether.core.Message
import app.tether.core.T
import org.json.JSONArray
import org.json.JSONObject
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.android.controller.ActivityController

/**
 * Made-up data for the client's screen tests, loaded the way the client loads what it saved (`ClientState.load`): two
 * contacts, recent calls, two conversations (one with a link in a sent text, issue #34), two SIMs, a scheduled text.
 * Test numbers only (+1000000000x), no real names.
 */
object ClientFixture {
    const val ADA = "+10000000001"
    const val BOB = "+10000000002"
    const val ADA_THREAD = 7L
    const val BOB_THREAD = 8L

    val app: ClientApp get() = RuntimeEnvironment.getApplication() as ClientApp

    /** Paired with a (made-up) Android phone: the client opens on Recents, as after pairing. */
    fun paired() {
        app.identity.peerKey = ByteArray(65) { 4 }
        app.identity.peerName = "Test phone"
    }

    fun data(scheduled: Boolean = true) {
        val now = System.currentTimeMillis()
        val minute = 60_000L
        val o = JSONObject()
            .put("contacts", JSONArray()
                .put(JSONObject().put("id", 1).put("name", "Ada Test").put("starred", true)
                    .put("phones", JSONArray().put(JSONObject().put("n", ADA).put("type", "mobile"))).put("emails", JSONArray()))
                .put(JSONObject().put("id", 2).put("name", "Bob Test")
                    .put("phones", JSONArray().put(JSONObject().put("n", BOB).put("type", "work"))).put("emails", JSONArray())))
            .put("recents", JSONArray()
                .put(JSONObject().put("id", 11).put("num", ADA).put("date", now - 5 * minute).put("dur", 0).put("type", 3).put("sub", 2))
                .put(JSONObject().put("id", 12).put("num", BOB).put("date", now - 50 * minute).put("dur", 75).put("type", 2).put("sub", 3)))
            .put("sms", JSONArray()
                .put(sms(21, ADA_THREAD, ADA, "Hello from Ada, see https://example.org", now - 30 * minute, box = 1, read = true))
                .put(sms(22, ADA_THREAD, ADA, "My reply with https://example.com/x", now - 20 * minute, box = 2, read = true))
                .put(sms(23, ADA_THREAD, ADA, "Unread question?", now - 10 * minute, box = 1, read = false))
                .put(sms(24, BOB_THREAD, BOB, "Bob says hi", now - 90 * minute, box = 1, read = true)))
            .put("status", JSONObject().put("defaultSub", 2).put("sims", JSONArray()
                .put(JSONObject().put("slot", 0).put("sub", 2).put("name", "Line A").put("carrier", "Carrier A").put("signal", 3))
                .put(JSONObject().put("slot", 1).put("sub", 3).put("name", "Line B").put("carrier", "Carrier B").put("signal", 2))))
        if (scheduled) o.put("scheduled", JSONArray().put(JSONObject().put("id", "s1").put("to", BOB).put("body", "Later text")
            .put("at", now + 3600_000L).put("sub", 2)))
        app.state.load(o)
        app.changed()
    }

    private fun sms(id: Long, thread: Long, addr: String, body: String, date: Long, box: Int, read: Boolean) =
        JSONObject().put("id", id).put("thread", thread).put("addr", addr).put("body", body).put("date", date).put("box", box)
            .put("read", read).put("sub", 2)

    /** A message from the Android phone, routed as the link routes it. */
    fun receive(t: String, b: JSONObject) { app.core.message(Message(t, b)); Screens.idle() }

    fun receiveSms(id: Long, thread: Long, addr: String, body: String, box: Int = 1) {
        receive(T.SMS_NEW, JSONObject().put("item", sms(id, thread, addr, body, System.currentTimeMillis(), box, false)))
    }

    fun <A : Activity> open(cls: Class<A>, intent: Intent.() -> Unit = {}): ActivityController<A> =
        Robolectric.buildActivity(cls, Intent(app, cls).apply(intent)).setup().also { Screens.idle() }
}
