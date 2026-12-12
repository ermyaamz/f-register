package app.tether.hub

import android.media.AudioManager
import android.telecom.Call
import app.tether.core.Ext
import app.tether.core.T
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

/**
 * The A54 hub end to end, the Link tab and phone tools: net.get / net.set through a fake shell helper (FakeHelper),
 * Share VPN, airplane mode and what it restores, ussd.*, phone.find, ringer.set, selftest, audio.set, unpair, extension
 * messages and unknown types; and what a test client may never do with them.
 */
@RunWith(ScreenRunner::class)
class HubToolsTest {
    private val app get() = Phone.app
    private var helper: FakeHelper? = null

    @Before fun setUp() = Phone.reset()
    @After fun tearDown() { helper?.stop(); Phone.tearDown() }

    private fun helper() = FakeHelper(app).start().also { helper = it }
    private fun net(what: String, on: Boolean = true) = JSONObject().put("what", what).put("on", on)

    // ------------------------------------------------------------------ network switches (protocol §5.3)

    @Test fun netGetReadsTheHelpersStateWithShareVpn() {
        val h = helper()
        val c = FakeClient(app).connect()
        val st = c.ask(T.NET_GET, JSONObject(), T.NET_STATE, 15_000)
        assertTrue(st.b.toString(), st.b.getBoolean("data")); assertFalse(st.b.getBoolean("share")); assertTrue(st.b.has("proxy"))
        assertTrue("a read asks for no change", h.changes().isEmpty())
    }

    @Test fun netSetFlipsExactlyTheAskedSwitch() {
        val h = helper()
        val c = FakeClient(app).connect()
        val st = c.ask(T.NET_SET, net("data", false), T.NET_STATE, 15_000)
        assertFalse(st.b.getBoolean("data"))
        assertEquals("data", h.changes().single().getString("what")); assertFalse(h.changes().single().getBoolean("on"))
        c.ask(T.NET_SET, net("hotspot"), T.NET_STATE, 15_000)
        c.ask(T.NET_SET, net("bt"), T.NET_STATE, 15_000)
        assertEquals(listOf("data", "hotspot", "bt"), h.changes().map { it.getString("what") })
    }

    @Test fun theDataSimMustBeAnActiveSimAndTheNetworkModeAKnownOne() {
        val h = helper()
        val c = FakeClient(app).connect()
        assertEquals(Phone.SUB_B, c.ask(T.NET_SET, net("dataSub").put("sub", Phone.SUB_B), T.NET_STATE, 15_000).b.getInt("dataSub"))
        assertEquals(Phone.SUB_B, h.changes().single().getInt("sub"))
        assertEquals("unknown SIM", c.ask(T.NET_SET, net("dataSub").put("sub", 99), T.NET_STATE, 15_000).b.getString("err"))
        c.ask(T.NET_SET, net("rat").put("slot", 1).put("mode", "4G"), T.NET_STATE, 15_000)
        assertEquals("4G", h.changes().last().getString("mode")); assertEquals(1, h.changes().last().getInt("slot"))
        for (bad in listOf(JSONObject().put("slot", 2).put("mode", "4G"), JSONObject().put("slot", 0).put("mode", "6G")))
            assertEquals("unknown network mode", c.ask(T.NET_SET, net("rat").put("slot", bad.getInt("slot")).put("mode", bad.getString("mode")), T.NET_STATE, 15_000).b.getString("err"))
        assertEquals("refused requests reach no switch", 2, h.changes().size)
    }

    @Test fun shareVpnIsTethersOwnSwitchAndShowsOnEveryClient() {
        helper()
        val a = FakeClient(app).connect(name = "Test A"); val b = FakeClient(app).connect(name = "Test B")
        b.clear()
        assertTrue(a.ask(T.NET_SET, net("share"), T.NET_STATE, 15_000).b.getBoolean("share"))
        assertTrue(app.prefs.getBoolean("share_vpn", false)); assertTrue(app.hub.share.sharing)
        assertTrue(b.await(T.NET_STATE).b.getBoolean("share"))
        a.ask(T.NET_SET, net("share", false), T.NET_STATE, 15_000)
        assertFalse(app.prefs.getBoolean("share_vpn", true))
    }

    @Test fun airplaneModeArmsTheFailSafeAndBringsTheHotspotBackAfterwards() {
        val h = helper()
        h.state.put("hotspot", true)
        val a = FakeClient(app).connect(name = "Test A"); val b = FakeClient(app).connect(name = "Test B")
        b.clear()
        assertTrue(a.ask(T.NET_SET, net("airplane"), T.NET_STATE, 15_000).b.getBoolean("airplane"))
        assertTrue("fail-safe armed", app.prefs.getBoolean("airplane_by_tether", false))
        b.await(T.NET_STATE)
        h.state.put("hotspot", false)   // Android switched it off with airplane mode
        val off = a.ask(T.NET_SET, net("airplane", false), T.NET_STATE, 15_000)
        assertFalse(off.b.getBoolean("airplane")); assertTrue("hotspot restored", off.b.getBoolean("hotspot"))
        assertEquals(listOf("airplane" to true, "airplane" to false, "hotspot" to true), h.changes().map { it.getString("what") to it.getBoolean("on") })
        assertFalse(app.prefs.getBoolean("airplane_by_tether", true))
    }

    @Test fun aTestClientOnlyReadsTheSwitches() {
        val h = helper()
        val t = FakeClient(app, dry = true).connect()
        for (w in listOf("data", "hotspot", "bt", "airplane", "share")) t.ask(T.NET_SET, net(w, false), T.NET_STATE, 15_000)
        t.ask(T.NET_SET, net("dataSub").put("sub", Phone.SUB_B), T.NET_STATE, 15_000)
        assertTrue("a test client changed ${h.changes()}", h.changes().isEmpty())
        assertFalse(app.prefs.getBoolean("airplane_by_tether", false)); assertFalse(app.prefs.contains("share_vpn"))
    }

    @Test fun withoutTheHelperTheAnswerSaysWhy() {
        val c = FakeClient(app).connect()
        val st = c.ask(T.NET_GET, JSONObject(), T.NET_STATE)
        assertTrue(st.b.toString(), st.b.getString("err").contains("Wi-Fi")); assertTrue(st.b.has("share"))
    }

    // ------------------------------------------------------------------ phone tools

    @Test fun carrierCodesAreCheckedAndATestClientsAreNeverSent() {
        val c = FakeClient(app).connect()
        val bad = c.ask(T.USSD_SEND, JSONObject().put("code", "123"), T.USSD_RESULT)
        assertFalse(bad.b.getBoolean("ok")); assertTrue(bad.b.getString("err").contains("carrier code"))
        val t = FakeClient(app, dry = true).connect()
        assertEquals("dry run: not sent", t.ask(T.USSD_SEND, JSONObject().put("code", "*123#"), T.USSD_RESULT).b.getString("err"))
        // A reply needs a menu the last answer left open; a cancel without one does nothing.
        val reply = c.ask(T.USSD_REPLY, JSONObject().put("text", "1"), T.USSD_RESULT)
        assertFalse(reply.b.getBoolean("ok")); assertTrue(reply.b.getString("err").contains("No carrier menu"))
        c.clear(); c.send(T.USSD_CANCEL, id = null)
        assertTrue(c.none(T.USSD_RESULT))
    }

    @Test fun ringerModeChangesAndTheStatusFollows() {
        val c = FakeClient(app).connect()
        val r = c.ask(T.RINGER_SET, JSONObject().put("mode", "vibrate"), T.RINGER_RESULT)
        assertTrue(r.b.toString(), r.b.getBoolean("ok")); assertEquals("vibrate", r.b.getString("mode"))
        assertEquals(AudioManager.RINGER_MODE_VIBRATE, app.getSystemService(AudioManager::class.java).ringerMode)
        c.await(T.STATUS) { it.b.optString("ringer") == "vibrate" }
        assertEquals("Unknown ringer mode", c.ask(T.RINGER_SET, JSONObject().put("mode", "loud"), T.RINGER_RESULT).b.getString("err"))
        val t = FakeClient(app, dry = true).connect()
        val dry = t.ask(T.RINGER_SET, JSONObject().put("mode", "normal"), T.RINGER_RESULT)
        assertFalse(dry.b.getBoolean("ok")); assertEquals("vibrate", dry.b.getString("mode"))
    }

    @Test fun findMyPhoneStopsAndATestClientNeverRingsIt() {
        val c = FakeClient(app).connect()
        val off = c.ask(T.PHONE_FIND, JSONObject().put("on", false), T.PHONE_FINDING)
        assertFalse(off.b.getBoolean("on")); assertFalse(off.b.has("err"))
        val t = FakeClient(app, dry = true).connect()
        val dry = t.ask(T.PHONE_FIND, JSONObject().put("on", true), T.PHONE_FINDING)
        assertFalse(dry.b.getBoolean("on")); assertEquals("dry run", dry.b.getString("err"))
        assertFalse(app.hub.finder.active)
    }

    @Test fun selftestWithoutTheHelperSaysSo() {
        val c = FakeClient(app).connect()
        val r = c.ask(T.SELFTEST, JSONObject(), T.SELFTEST_RESULT)
        val row = r.b.getJSONArray("methods").getJSONObject(0)
        assertEquals("helper", row.getString("name")); assertFalse(row.getBoolean("ok"))
    }

    @Test fun aTestClientsSelftestDuringARealCallIsIgnored() {
        Phone.ring("+10000000001", Call.STATE_ACTIVE)
        val t = FakeClient(app, dry = true).connect()
        t.send(T.SELFTEST)
        assertTrue(t.none(T.SELFTEST_RESULT, 500))
    }

    @Test fun theMicSettingChangesAndIsAnsweredWithAStatus() {
        val c = FakeClient(app).connect()
        c.await(T.STATUS)
        c.clear(); c.send(T.AUDIO_SET, JSONObject().put("mic", "mute"), id = null)
        assertEquals("mute", c.await(T.STATUS).b.getJSONObject("helper").getString("mic"))
        c.clear(); c.send(T.AUDIO_SET, JSONObject().put("micMute", false), id = null)   // an older client's switch
        assertEquals("auto", c.await(T.STATUS).b.getJSONObject("helper").getString("mic"))
        val t = FakeClient(app, dry = true).connect()
        t.clear(); t.send(T.AUDIO_SET, JSONObject().put("mic", "open"), id = null)
        assertEquals("a test client's setting is not applied", "auto", t.await(T.STATUS).b.getJSONObject("helper").getString("mic"))
    }

    @Test fun unpairForgetsTheClientAndEndsItsLinkButNotForATestClient() {
        val t = FakeClient(app, dry = true).connect()
        t.send(T.UNPAIR, id = null)
        Thread.sleep(100)
        assertFalse(t.pipe.closed)
        t.close()
        val c = FakeClient(app).connect()
        // In-memory links never save a pairing (Connection): save this client's key as a real pairing would.
        val key = app.hub.conns.single { it.isUp }.peerKey!!
        app.keys.addCentral(key, "Test A")
        c.send(T.UNPAIR, id = null)
        waitFor { c.pipe.closed.takeIf { it } }
        assertTrue(app.keys.centrals().none { it.key.contentEquals(key) })
    }

    // ------------------------------------------------------------------ extensions, unknown types, reserved links

    @Test fun extensionsAgreedInSyncAreAnsweredAndUnknownOnesRefused() {
        val c = FakeClient(app).connect()
        c.send(T.SYNC, JSONObject().put("sms", Long.MAX_VALUE / 2).put("calls", Long.MAX_VALUE / 2).put("contacts", app.contacts.version())
            .put(Ext.CAPS, JSONArray().put("${Ext.ECHO}/1")))
        c.await(T.SMS_SCHEDULED)
        val echo = c.ask(Ext.ECHO, JSONObject().put("ts", 5).put("data", "abc"), Ext.ECHO)
        assertEquals(5, echo.b.getLong("ts")); assertEquals("abc", echo.b.getString("data")); assertEquals("memory", echo.b.getString("via"))
        val err = c.ask("x.example.nothing", JSONObject(), T.ERROR)
        assertEquals(Ext.ERR_UNKNOWN, err.b.getString("code")); assertEquals("x.example.nothing", err.b.getString("t"))
        app.hub.pushStatus()
        assertTrue(c.await(T.STATUS).b.getJSONArray(Ext.CAPS).toString().contains(Ext.ECHO))
    }

    @Test fun anUnknownCoreTypeIsIgnored() {
        val c = FakeClient(app).connect()
        c.clear(); val id = c.send("no.such.type", JSONObject().put("x", 1))
        assertTrue(c.none(T.ERROR)); assertTrue(c.got.none { it.re == id })
        assertEquals(1234, c.ask(T.PING, JSONObject().put("ts", 1234), T.PONG).b.getLong("ts"))   // the link still works
    }

    @Test fun aLinkReservedByAnOnDeviceTestTurnsOtherClientsAway() {
        val other = FakeClient.Pipe(dry = true)
        app.hub.exclusive = other
        try {
            val c = FakeClient(app)
            runCatching { c.connect() }
            waitFor { c.pipe.closed.takeIf { it } }
            assertTrue(app.hub.conns.none { it.isUp })
        } finally { app.hub.exclusive = null }
    }
}
