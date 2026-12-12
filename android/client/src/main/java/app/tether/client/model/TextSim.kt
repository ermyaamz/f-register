package app.tether.client.model

import app.tether.core.Sms
import app.tether.core.numberKey

/**
 * Link › Messages › SIM for texts (#97): the SIM a text takes when its conversation has no SIM of its own. Stored on
 * this phone as "default" (the Android phone's own default for texts, as before the setting) or the SIM's
 * subscription id. Same rules as the iPhone app's TextSim.swift.
 *
 * A conversation has its own SIM: the one picked with the SIM button in it, or the one its other side last wrote to,
 * whichever came last, so a reply goes out on the SIM the text came in on. That wins over the setting, which decides
 * only for a number nobody has written to or from yet. Calls are not moved by texts: SIM for calls' Phone's default
 * takes only a SIM picked in the conversation (CallSim).
 */
object TextSim {
    const val PHONE_DEFAULT = "default"

    /** The SIM a stored setting names (null: the Android phone's default). */
    fun setting(stored: String?): Int? = stored?.toIntOrNull()

    /** A SIM that is not in the Android phone (any more) is not used: the next choice applies, and the stored one
     *  applies again if the SIM comes back. With no SIM list yet (before the first status) every choice stands. */
    private fun usable(sub: Int?, sims: List<Int>): Int? = sub?.takeIf { it >= 0 && (sims.isEmpty() || it in sims) }

    /** The SIM a text takes: the conversation's, else the setting's, else the Android phone's default. */
    fun resolve(conversation: Int?, setting: Int?, phoneDefault: Int?, sims: List<Int>): Int? =
        usable(conversation, sims) ?: usable(setting, sims) ?: phoneDefault

    /** The SIM the newest text the other side sent in this conversation came in on (null: none, or it names none). */
    fun lastIncoming(texts: List<Sms>, address: String): Int? {
        val key = numberKey(address)
        if (key.isEmpty()) return null
        return texts.filter { it.incoming && (it.sub ?: -1) >= 0 && numberKey(it.addr) == key }.maxByOrNull { it.date }?.sub
    }
}
