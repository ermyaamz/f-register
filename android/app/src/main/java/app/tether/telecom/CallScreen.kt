package app.tether.telecom

import android.telecom.CallAudioState
import app.tether.core.CallInfo

/**
 * What the Android phone's own call screen (CallActivity) and its call notification show and offer, as pure rules.
 *
 * Until 1.3.0 the screen showed the first call Telecom listed, which with two calls could be the held one or one that
 * had just ended, and offered only Answer / Decline or Speaker / End: with the iPhone away there was no mute, keypad,
 * hold, call waiting or Bluetooth, and the screen stayed on at the ear (Galaxy A54, 2026-11-29).
 */
object CallScreen {
    /** Earpiece or wired headset: the "phone" route ([CallAudioState.ROUTE_WIRED_OR_EARPIECE]). */
    const val PHONE = CallAudioState.ROUTE_WIRED_OR_EARPIECE

    /**
     * A carrier / MMI code dialed like a number (`*123#`, `*#21#`, `**21*…#`). Telecom ends such a call at once
     * (`DIALED_MMI`) and the phone's telephony shows the answer itself; the call screen must not cover it.
     */
    fun isMmi(num: String): Boolean = num.length >= 2 && (num[0] == '*' || num[0] == '#') && num.endsWith("#")

    /** A dialer secret code `*#*#…#*#*`: its inner part (Android broadcasts it to the app that registered it). */
    fun secretCode(typed: String): String? = Regex("^\\*#\\*#([0-9A-Za-z]+)#\\*#\\*$").find(typed)?.groupValues?.get(1)

    private fun rank(state: String) = when (state) {
        "ringing" -> 0
        "active" -> 1
        "dialing", "connecting" -> 2
        "holding" -> 3
        else -> 9
    }

    /** Calls the screen is about: not ended, not an MMI code's short-lived call. */
    fun live(calls: List<CallInfo>): List<CallInfo> = calls.filter { it.state != "ended" && !(it.dir == "out" && isMmi(it.num)) }

    /**
     * The call the screen (and the call notification) shows: a ringing one first (call waiting: answer it or not),
     * then the active one, one being dialed, a held one. Never an ended one.
     */
    fun main(calls: List<CallInfo>): CallInfo? = live(calls).minWithOrNull(compareBy({ rank(it.state) }, { it.cid }))

    /** The other call beside [main] (held, or the active one under a waiting call), if any. */
    fun other(calls: List<CallInfo>, main: CallInfo?): CallInfo? =
        live(calls).filter { it.cid != main?.cid }.minWithOrNull(compareBy({ rank(it.state) }, { it.cid }))

    enum class Answer { ANSWER, HOLD_AND_ANSWER, END_AND_ANSWER }

    /**
     * How a ringing [main] can be answered: plainly, or (a second call while one is active: call waiting) with the
     * active call put on hold, where it can be, or ended first.
     */
    fun answers(main: CallInfo, other: CallInfo?): List<Answer> = when {
        main.state != "ringing" -> emptyList()
        other == null || other.state != "active" -> listOf(Answer.ANSWER)
        other.hold -> listOf(Answer.HOLD_AND_ANSWER, Answer.END_AND_ANSWER)
        else -> listOf(Answer.END_AND_ANSWER)
    }

    /** Swap: one call active, the other on hold; resuming the held one puts the active one on hold. */
    fun canSwap(main: CallInfo, other: CallInfo?): Boolean = main.state == "active" && other?.state == "holding"

    /** Hold / Resume for the shown call: an active call that can be held, or a held one (no swap partner). */
    fun canHold(main: CallInfo, other: CallInfo?): Boolean =
        !canSwap(main, other) && ((main.state == "active" && main.hold) || main.state == "holding")

    /**
     * The screen goes dark at the ear: a call on the phone itself (not bridged to a client), going or being dialed
     * (never while it rings: it must be answerable), with its audio on the earpiece (not the speaker, a headset or
     * Bluetooth).
     */
    fun proximity(onPhone: Boolean, state: String?, route: Int?): Boolean =
        onPhone && state in setOf("active", "dialing", "connecting", "holding") && route == CallAudioState.ROUTE_EARPIECE

    /** The routes the audio button cycles through, in order, of those Telecom offers ([mask]). */
    fun routes(mask: Int): List<Int> = listOf(PHONE, CallAudioState.ROUTE_SPEAKER, CallAudioState.ROUTE_BLUETOOTH)
        .filter { mask and it != 0 }

    /** The route a tap on the audio button picks: the next one after [current]; without Bluetooth, speaker on / off. */
    fun nextRoute(current: Int, mask: Int): Int {
        val all = routes(mask)
        if (all.isEmpty()) return PHONE
        val now = all.indexOfFirst { current and it != 0 }
        return all[(now + 1) % all.size]
    }

    /** Whether the audio button cycles through several routes (Bluetooth there) rather than turning the speaker on and off. */
    fun cycles(mask: Int): Boolean = routes(mask).size > 2
}
