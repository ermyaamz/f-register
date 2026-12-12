package app.tether.helper

import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * Samsung's call-forwarding mode (issue #34). Some Samsung phones have neither the call-audio interception API nor a
 * call-audio output, so none of the usual inject methods opens. Their audio system has its own mode instead: with
 * `g_call_forwarding_enable=true` the phone's microphone and earpiece leave the call, voice-communication audio played
 * by the helper goes to the other side, and the microphone input carries the other side's voice. Some phones keep that
 * switch off and use `g_call_spectro_enable`.
 *
 * Every decision about the mode lives here, free of Android, so it can be tested on the JVM; [CallAudio] does the I/O.
 * The mode left on would silence every later call on the phone: [switchOff], [isLeftover] and [Marker] exist for that.
 *
 * Opt-in (Settings › "Samsung call forwarding", off by default): the app's START says `callFwd` "allow" or "first" only
 * when the owner turned it on, so a phone whose usual ways work (and every phone whose owner never asked) never has
 * these keys read or written. Like Samsung's other vendor keys (the `tether-vendor-keys` marker), a switch is only ever
 * switched off when Tether's own marker says Tether switched it on: Samsung's own features may use the same keys.
 */
object CallForward {
    enum class Switch(val key: String) {
        FIRST("g_call_forwarding_enable"), SECOND("g_call_spectro_enable");
        val label: String get() = name.lowercase()
    }

    enum class State { ON, OFF, ABSENT }

    /** A switch's state from the phone's answer to `getParameters(key)`; anything but this key's own answer is ABSENT. */
    fun parse(key: String, answer: String?): State {
        for (pair in (answer ?: "").split(';')) {
            val kv = pair.split('=', limit = 2)
            if (kv.size != 2 || kv[0].trim() != key) continue
            return when (kv[1].trim().lowercase()) {
                "true", "1", "on" -> State.ON
                "false", "0", "off" -> State.OFF
                else -> State.ABSENT
            }
        }
        return State.ABSENT
    }

    const val SWITCHES_UNAVAILABLE = "this phone did not report either Samsung call-forwarding switch"

    /** The phone has the mode when either switch answers. */
    fun hasMode(first: State, second: State): Boolean = first != State.ABSENT || second != State.ABSENT

    /** Output types that take the call to a headset (wired, Bluetooth SCO, USB, hearing aid, BLE): never the mode then. */
    private val HEADSETS = setOf(3, 4, 7, 22, 23, 26)
    fun isHeadset(outputTypes: List<Int>): Boolean = outputTypes.any { it in HEADSETS }

    // ---------------------------------------------------------------- the decision

    data class Inputs(
        val manufacturer: String?, val first: State, val second: State, val injectOpened: Boolean,
        val memoryFirst: Boolean, val testLine: Boolean, val headset: Boolean, val bridged: Boolean,
        /** The owner turned the mode on in Settings (START `callFwd` "allow" or "first"). */
        val allowed: Boolean = false,
    )

    /** START `callFwd`: "first" (it carried this phone's last bridged call) or "allow" (turned on, usual ways first). */
    fun allows(startField: String?): Boolean = startField in setOf("allow", "first")

    /**
     * Whether a call may even read the switches: the owner's opt-in, not given up in this call, not the test line, a
     * Samsung phone. False on every phone whose owner never turned the setting on, whatever its usual ways do.
     */
    fun mayRead(startField: String?, blocked: Boolean, testLine: Boolean, manufacturer: String?): Boolean =
        allows(startField) && !blocked && !testLine && manufacturer.equals("samsung", ignoreCase = true)


    enum class Use { FIRST, AFTER, SKIP }

    data class Decision(val use: Use, val why: String) {
        /** BEFORE the usual openers run (only the memory can start with the mode), or AFTER they ran. */
        enum class Phase { BEFORE, AFTER }
    }

    fun decide(i: Inputs, phase: Decision.Phase, triedFirst: Boolean = false): Decision {
        val skip = when {
            !i.allowed -> "not turned on in Settings"
            !i.manufacturer.equals("samsung", ignoreCase = true) -> "not a Samsung phone"
            !hasMode(i.first, i.second) -> "the phone does not answer for the mode"
            i.testLine -> "a test line call"
            !i.bridged -> "the call is not bridged"
            i.headset -> "a headset is connected"
            else -> null
        }
        if (skip != null) return Decision(Use.SKIP, skip)
        return when (phase) {
            Decision.Phase.BEFORE ->
                if (i.memoryFirst) Decision(Use.FIRST, "it carried this phone's last bridged call")
                else Decision(Use.SKIP, "the usual ways come first")
            Decision.Phase.AFTER -> when {
                triedFirst -> Decision(Use.SKIP, "already tried before the usual ways")
                i.injectOpened -> Decision(Use.SKIP, "a usual way opened")
                else -> Decision(Use.AFTER, "every usual way failed to open")
            }
        }
    }

    // ---------------------------------------------------------------- switching

    /**
     * Switches the mode on: the first switch, then the second if the first stays off. Returns the switch that reads on,
     * or null with every answering switch written back off. A switch the phone does not have is never written.
     */
    fun switchOn(read: (Switch) -> State, set: (Switch, Boolean) -> Unit): Switch? {
        for (s in Switch.entries) {
            if (read(s) == State.ABSENT) continue
            set(s, true)
            if (read(s) == State.ON) return s
            set(s, false)
        }
        return null
    }

    /** Switches every answering switch off; true when none reads on afterwards (else the marker stays for the next start). */
    fun switchOff(read: (Switch) -> State, set: (Switch, Boolean) -> Unit): Boolean {
        var clean = true
        for (s in Switch.entries) {
            if (read(s) == State.ABSENT) continue
            set(s, false)
            if (read(s) == State.ON) clean = false
        }
        return clean
    }

    /** `/data/local/tmp/tether-callfwd`: written before the mode goes on, removed once it is off. */
    data class Marker(val switch: Switch?, val callId: String?) {
        fun text(): String = "${switch?.label ?: "?"} ${callId ?: ""}".trim()
        companion object {
            fun parse(text: String?): Marker? {
                if (text == null) return null
                val parts = text.trim().split(' ', limit = 2)
                val s = Switch.entries.firstOrNull { it.label == parts[0] } ?: return Marker(null, null)
                return Marker(s, parts.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() })
            }
        }
    }

    /**
     * Tether's marker is a leftover (switch both off), unless the bridged call that switched the mode on resumes. A
     * switch reading on without the marker is not Tether's (Samsung's own call features may use it): never touched.
     */
    fun isLeftover(marker: Marker?, resuming: String?): Boolean {
        if (marker == null) return false
        if (resuming != null && marker.callId == resuming) return false
        return true
    }

    enum class OffReason(val text: String) {
        CALL_END("call-end"), MOVED_TO_PHONE("moved-to-phone"), HOLD("hold"), HEADSET("headset"),
        VOICE_MISSING("voice-missing"), HELPER_STOP("helper-stop"), LEFTOVER("leftover"), SELFTEST_END("selftest-end");
        companion object {
            /** The reason an app's STOP gives; an app that names none (or an unknown one) ended the call. */
            fun of(text: String?): OffReason = entries.firstOrNull { it.text == text } ?: CALL_END
        }
    }

    // ---------------------------------------------------------------- the voice reaching the call

    /** True when the client's voice is reaching the call: the uplink check's answer, else (blind) the play head moving. */
    fun voiceOk(heard: Boolean?, playedBefore: Long, playedNow: Long): Boolean =
        heard ?: (playedBefore >= 0 && playedNow > playedBefore)

    /** Counts the seconds the client spoke while its voice was not reaching the call; [update] says when to give up. */
    class VoiceWatch(private val stallMs: Long = 5000) {
        private var bad = 0L
        private var last = -1L
        fun update(nowMs: Long, clientSpeaking: Boolean, ok: Boolean): Boolean {
            val dt = if (last < 0) 1000 else nowMs - last
            last = nowMs
            if (ok) bad = 0 else if (clientSpeaking) bad += dt
            return bad >= stallMs
        }
    }

    // ---------------------------------------------------------------- loudness

    /** Speech level the far end's voice is brought to (calls on working phones sit around here). */
    const val TARGET_DB = -24.0
    private const val MAX_GAIN_DB = 24.0
    private const val MIN_GAIN_DB = -12.0
    /** Frames under this (pauses, line noise) and more than [BELOW_SPEECH_DB] under the speech level never move the gain. */
    private const val GATE_DB = -55.0
    private const val BELOW_SPEECH_DB = 15.0
    /** Per 20 ms frame: the speech level follows within about half a second; the gain rises 12.5 dB/s, falls 25 dB/s. */
    private const val LEVEL_ALPHA = 0.05
    private const val UP_STEP_DB = 0.25
    private const val DOWN_STEP_DB = 0.5
    private const val KNEE = 16000.0
    private const val LIMIT = 32000.0

    /**
     * Brings the far end's speech to [TARGET_DB], one call at a time. The level arriving on the microphone input differs
     * a lot from call to call (about −44 dBFS on one call, −24 dBFS and louder on others): a fixed boost made the louder
     * callers sound shouted and distorted. So the gain follows the caller's speech level (from −12 to +24 dB), starts at
     * 0 dB, moves in small steps, holds during pauses, and a soft limiter above [KNEE] keeps peaks from clipping.
     */
    class Agc {
        @Volatile var gainDb = 0.0; private set
        private var levelDb = Double.NaN

        fun process(buf: ShortArray, n: Int) {
            if (n <= 0) return
            val inDb = rmsDb(buf, n)
            val speech = inDb > GATE_DB && (levelDb.isNaN() || inDb > levelDb - BELOW_SPEECH_DB)
            if (speech) {
                levelDb = if (levelDb.isNaN()) inDb else levelDb + (inDb - levelDb) * LEVEL_ALPHA
                val want = (TARGET_DB - levelDb).coerceIn(MIN_GAIN_DB, MAX_GAIN_DB)
                gainDb += (want - gainDb).coerceIn(-DOWN_STEP_DB, UP_STEP_DB)
            }
            val g = 10.0.pow(gainDb / 20)
            for (i in 0 until n) {
                val y = buf[i] * g
                val a = abs(y)
                val out = if (a <= KNEE) a else KNEE + (LIMIT - KNEE) * tanh((a - KNEE) / (LIMIT - KNEE))
                buf[i] = (if (y < 0) -out else out).toInt().toShort()
            }
        }
    }

    fun rmsDb(buf: ShortArray, n: Int): Double {
        if (n <= 0) return -99.0
        var sum = 0.0
        for (i in 0 until n) sum += buf[i].toDouble() * buf[i]
        if (sum == 0.0) return -99.0
        return 20 * log10(sqrt(sum / n) / 32768.0)
    }

    // ---------------------------------------------------------------- reports

    /** One bridged call's use of the mode ([callId] is the START id: it owns the mode and never leaves the helper). */
    class Session(val callId: String, val switch: Switch?, val onAt: Long) {
        @Volatile var offAt = -1L; private set
        @Volatile var offReason: OffReason? = null; private set
        /** Both switches read off after [off] (false: one stayed on, the marker is kept for the next helper start). */
        @Volatile var clean = true; private set
        @Volatile var downRmsDb = Double.NaN
        @Volatile var carriedBoth = false
        val on: Boolean get() = switch != null && offAt < 0
        fun off(reason: OffReason, at: Long, clean: Boolean = true) { if (offAt < 0) { offAt = at; offReason = reason; this.clean = clean } }

        /** INFO `callFwd` (contracts/helper-socket.md). */
        fun json(has: Boolean): JSONObject = JSONObject().put("has", has)
            .put("switch", switch?.label ?: JSONObject.NULL)
            .put("state", when { switch == null -> "failed"; offAt >= 0 -> "off"; else -> "on" })
            .put("onAt", onAt)
            .apply {
                if (offAt >= 0) put("offAt", offAt).put("clean", clean)
                offReason?.let { put("offReason", it.text) }
                if (!downRmsDb.isNaN()) put("downRmsDb", Math.round(downRmsDb * 10) / 10.0)
            }
            .put("carriedBoth", carriedBoth)
    }

    /** Report an unavailable mode separately from a switch that answered but failed to turn on. */
    fun unavailableSelfTestRow(first: State, second: State): JSONObject? =
        if (hasMode(first, second)) null
        else JSONObject().put("name", "inject:callfwd").put("ok", false).put("note", SWITCHES_UNAVAILABLE)

    /** The self-test's `inject:callfwd` row: ok only when a switch took and the track played, with how sure it is. */
    fun selfTestRow(switch: Switch?, played: Boolean, uplinkHeard: Boolean?, micLeftRoom: Boolean): JSONObject {
        val ok = switch != null && played && (uplinkHeard ?: micLeftRoom)
        val note = if (switch == null) "no switch took" else buildString {
            append("${switch.label} switch; ")
            append(when (uplinkHeard) {
                true -> "heard in the uplink"
                false -> "not heard in the uplink"
                null -> if (micLeftRoom) "uplink check blind, mic input left the room (unverified)"
                        else "uplink check blind, mic input still hears the room"
            })
            if (!played) append("; the track did not play")
        }
        return JSONObject().put("name", "inject:callfwd").put("ok", ok).put("note", note)
    }

    // ---------------------------------------------------------------- what the mode's reports mean

    /**
     * In the mode Android still reports the earpiece as the track's route while the track goes into the call: the
     * route says nothing about the call there.
     */
    fun trustsRoute(method: String?): Boolean = method != "callfwd"

    /**
     * In the mode the track's timestamp can run several percent slow while the mixer drains the track at full speed:
     * steering by it trims voice the call needs and runs the track dry. The play head is the measure there.
     */
    fun trustsTimestamp(method: String?): Boolean = method != "callfwd"

    /**
     * The far end's level as people hear it: frames under −55 dBFS (pauses, line noise) are left out, and of the rest
     * the 80th percentile is taken, close to an active speech level. A plain mean of every frame above the gate reads
     * many decibels lower than what people hear, because syllable tails and quiet words pull it down.
     */
    class LevelHistogram {
        private val bins = IntArray(100)   // bin i: [-100 + i, -99 + i) dBFS
        @Volatile private var n = 0
        @Volatile private var sum = 0.0
        @Synchronized fun add(db: Double) {
            if (db < GATE_DB) return
            bins[(db.coerceIn(-99.9, -0.1) + 100).toInt()]++
            n++; sum += db
        }
        @Synchronized fun reset() { bins.fill(0); n = 0; sum = 0.0 }
        fun frames(): Int = n
        fun meanDb(): Double = if (n == 0) Double.NaN else sum / n
        @Synchronized fun activeDb(): Double {
            if (n == 0) return Double.NaN
            val want = n * 0.8
            var seen = 0
            for (i in bins.indices) { seen += bins[i]; if (seen >= want) return -100.0 + i + 0.5 }
            return -0.5
        }
        companion object { const val GATE_DB = -55.0 }
    }
}
