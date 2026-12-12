package app.tether.client

import app.tether.client.calls.CallTracker
import app.tether.client.model.AudioPort
import app.tether.client.model.ClientCore
import app.tether.client.model.ClientHello
import app.tether.client.model.ClientState
import app.tether.client.model.Problem
import app.tether.core.AudioFrame
import app.tether.core.Message
import app.tether.core.T
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ClientCore's routing of the call and call-audio messages (protocol §5: audio.start / audio.stop, call.dialed,
 * call.list, call.state) and of everything else to the synced state, without a session.
 */
class ClientCoreTest {
    class Audio : AudioPort {
        val events = ArrayList<String>()
        val frames = ArrayList<Int>()
        override fun configure(codec: String, rate: Int, bitrate: Int) { events += "start $codec $rate $bitrate" }
        override fun remoteStopped() { events += "stop" }
        override fun frame(f: AudioFrame) { frames += f.seq }
        override fun remoteUplink(on: Boolean) { events += "uplink $on" }
    }

    private val link = ClientStateTest.FakeLink()
    private val fx = TestEffects()
    private val state = ClientState(link, fx)
    private val sink = RecordingSink()
    private val calls = CallTracker(link, sink, now = { 1_000L })
    private val audio = Audio()
    private val core = ClientCore(state, calls, audio, ClientHello("android", "Test phone", listOf("opus", "pcmu")))

    private fun rx(t: String, b: JSONObject = JSONObject(), re: Int? = null) = core.message(Message(t, b, null, re))
    private fun call(cid: String, state: String, dir: String = "in") = JSONObject().put("cid", cid).put("num", "+10000000001")
        .put("state", state).put("dir", dir).put("hold", true)

    @Test fun audioStartConfiguresTheCodecAndStopEndsIt() {
        rx(T.AUDIO_START, JSONObject().put("codec", "opus").put("rate", 16000).put("ms", 20).put("up", true).put("bitrate", 24000))
        rx(T.AUDIO_STOP)
        // An Android phone from before bitrate / codec: G.711 at 8 kHz, the uplink at 32 kbit/s.
        rx(T.AUDIO_START, JSONObject())
        rx(T.AUDIO_START, JSONObject().put("codec", "pcmu").put("rate", 8000))
        assertEquals(listOf("start opus 16000 24000", "stop", "start pcmu 8000 32000", "start pcmu 8000 32000"), audio.events)
        core.audio(AudioFrame(AudioFrame.OPUS, 7, ByteArray(10)))
        assertEquals(listOf(7), audio.frames)
        assertNull("call audio is not the state's business", state.problem)
    }

    /** audio.uplink (#64): the SIM phone says whether it takes this phone's voice; a body without `on` means on. */
    @Test fun audioUplinkReachesTheCallAudio() {
        rx(T.AUDIO_UPLINK, JSONObject().put("on", false))
        rx(T.AUDIO_UPLINK, JSONObject().put("on", true).put("future", 1))
        rx(T.AUDIO_UPLINK, JSONObject())
        assertEquals(listOf("uplink false", "uplink true", "uplink true"), audio.events)
        assertNull(state.problem)
    }

    @Test fun aRefusedDialSaysWhyAndEndsTheDial() {
        calls.performStart("L1", "+10000000003", null)
        assertTrue(sink.ringback)
        rx(T.CALL_DIALED, JSONObject().put("ok", false).put("err", "no service"), re = link.last(T.CALL_DIAL).id)
        assertEquals(Problem(Problem.CALL_FAILED, "no service"), state.problem)
        assertFalse(sink.ringback)
        assertTrue(sink.events.toString(), "ended FAILED" in sink.events)
    }

    @Test fun anAcceptedDialWaitsForTheCall() {
        calls.performStart("L1", "+10000000003", 2)
        rx(T.CALL_DIALED, JSONObject().put("ok", true), re = link.last(T.CALL_DIAL).id)
        assertNull(state.problem)
        assertTrue("still ringing back until the call shows up", sink.ringback)
        rx(T.CALL_STATE, call("out1", "dialing", dir = "out"))
        assertEquals("L1", calls.localOf("out1"))
    }

    @Test fun callListStartsEveryLiveCallAndEndsTheGoneOnes() {
        rx(T.CALL_STATE, call("a", "ringing"))
        rx(T.CALL_STATE, call("b", "active"))
        // After a reconnect: only "b" is still live, and a new call "c" is on hold.
        rx(T.CALL_LIST, JSONObject().put("calls", JSONArray().put(call("b", "active")).put(call("c", "holding"))))
        assertEquals(listOf("b", "c"), calls.calls.mapNotNull { it.cid }.sorted())
        assertTrue(sink.events.any { it.startsWith("ended") })
        rx(T.CALL_LIST, JSONObject().put("calls", JSONArray()))
        assertFalse(calls.hasCalls)
    }

    @Test fun everythingElseGoesToTheSyncedState() {
        rx(T.STATUS, JSONObject().put("battery", 40))
        assertEquals(40, state.status!!.getInt("battery"))
        rx(T.ERROR, JSONObject().put("msg", "bad request"))
        assertEquals(Problem(Problem.OTHER, "bad request"), state.problem)
        // Without extensions an x. message is not ours, and changes nothing.
        rx("x.example.thing", JSONObject().put("a", 1))
        assertEquals(Problem(Problem.OTHER, "bad request"), state.problem)
    }

    @Test fun linkUpSyncsAndLinkDownEndsTheCalls() {
        core.linkUp()
        val sync = link.last(T.SYNC).b
        assertEquals(listOf("opus", "pcmu"), (0 until 2).map { sync.getJSONArray("codecs").getString(it) })
        assertEquals("Test phone", sync.getJSONObject("client").getString("name"))
        rx(T.CALL_STATE, call("a", "active"))
        core.linkDown()
        assertFalse("a lost link ends the calls here", calls.hasCalls)
        assertEquals("ended FAILED", sink.events.last { it.startsWith("ended") })
        core.requestSync(full = true)
        assertEquals(0L, link.last(T.SYNC).b.getLong("sms"))
    }
}
