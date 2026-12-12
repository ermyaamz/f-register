package app.tether.audio

import org.json.JSONObject

/**
 * What this phone model remembers of Samsung's call-forwarding mode, stored as
 * `call_fwd:<Build.MODEL>` = `ok` | `failed` next to the other call-audio memories. Only real bridged calls change it.
 */
object CallForwardMemory {
    enum class Value(val wire: String) {
        OK("ok"), FAILED("failed");
        companion object { fun of(s: String?): Value? = entries.firstOrNull { it.wire == s } }
    }

    fun key(model: String): String = "call_fwd:$model"

    /**
     * START `callFwd`: nothing unless the owner turned the mode on in Settings ([allowed]); then "first" when it carried
     * this phone's last bridged call, nothing when it failed here (turning the setting off and on tries it again), else
     * "allow" (only when every usual inject method failed to open).
     */
    fun startField(allowed: Boolean, v: Value?): String? = when {
        !allowed -> null
        v == Value.OK -> "first"
        v == Value.FAILED -> null
        else -> "allow"
    }

    /**
     * Whether the mode may be left on after a `callFwd` report: true once it went on, false once it went off with both
     * switches reading off (or never took), null when this report says nothing new (off with a switch still on).
     */
    fun maybeOn(info: JSONObject): Boolean? = when (info.optString("state")) {
        "on" -> true
        "failed" -> false
        "off" -> if (info.optBoolean("clean", true)) false else null
        else -> null
    }

    /**
     * The memory after a call, from the helper's `callFwd` INFO at its end; null leaves it as it is (a short call, a
     * headset, a test-line call).
     */
    fun after(info: JSONObject?, testLine: Boolean): Value? {
        if (testLine || info == null) return null
        if (info.optBoolean("carriedBoth")) return Value.OK
        return when {
            info.optString("state") == "failed" -> Value.FAILED
            info.optString("state") == "off" && info.optString("offReason") == "voice-missing" -> Value.FAILED
            else -> null
        }
    }

    enum class Restore { NONE, ADB, NOTICE }

    /**
     * when a call starts on the phone itself and no helper runs, a phone that has used the mode switches it off
     * through the app's adb connection (`HelperMain callfwd off`); without adb, the main screen says what to do.
     */
    fun restoreAction(helperRunning: Boolean, ownCall: Boolean, usedHere: Boolean, adbReady: Boolean): Restore = when {
        helperRunning || !ownCall || !usedHere -> Restore.NONE
        adbReady -> Restore.ADB
        else -> Restore.NOTICE
    }
}
