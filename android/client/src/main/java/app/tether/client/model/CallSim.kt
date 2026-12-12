package app.tether.client.model

/**
 * Link › Calls › SIM for calls (#81): the SIM a call takes when the screen it starts from has none of its own.
 * Stored on this phone as "default", "ask" or the SIM's subscription id. Same rules as the iPhone app's CallSim.swift.
 */
sealed class CallSimSetting {
    /** What the app did before the setting: the SIM chosen in the conversation with that number, else the Android
     *  phone's own default for calls. The default, so nothing changes until the owner picks something else. */
    object PhoneDefault : CallSimSetting()
    /** A dialog lists the SIMs by name before every such call. */
    object Ask : CallSimSetting()
    /** Always this SIM (its subscription id). */
    data class Sim(val sub: Int) : CallSimSetting()

    val stored: String get() = when (this) {
        PhoneDefault -> "default"
        Ask -> "ask"
        is Sim -> sub.toString()
    }

    /** What the setting means with these SIMs (subscription ids): with one SIM there is nothing to choose, and a SIM
     *  no longer in the Android phone reads as the phone's default (it applies again if the SIM comes back). */
    fun effective(sims: List<Int>): CallSimSetting = when {
        sims.size < 2 -> PhoneDefault
        this is Sim && sub !in sims -> PhoneDefault
        else -> this
    }

    companion object {
        fun of(stored: String?): CallSimSetting = when {
            stored == "ask" -> Ask
            stored?.toIntOrNull() != null -> Sim(stored.toInt())
            else -> PhoneDefault
        }
    }
}

sealed class CallSimDecision {
    /** Dial on this SIM (null: the Android phone's own default). */
    data class Dial(val sub: Int?) : CallSimDecision()
    /** Ask which SIM first. */
    object Ask : CallSimDecision()
}

/**
 * Which SIM a call takes. A SIM chosen for this one call (a keypad SIM button, Recents calling back on the SIM the
 * call used, a missed call's Call back) never comes here. Then: "Ask every time", the setting's SIM, the SIM chosen
 * in the conversation with that number, the Android phone's default. The setting is the owner's explicit choice for
 * calls, so it wins over a SIM picked for texts in one conversation; with "Phone's default" calls behave as before.
 */
object CallSim {
    fun decide(setting: CallSimSetting, remembered: Int?, phoneDefault: Int?, sims: List<Int>): CallSimDecision =
        when (val s = setting.effective(sims)) {
            CallSimSetting.Ask -> CallSimDecision.Ask
            is CallSimSetting.Sim -> CallSimDecision.Dial(s.sub)
            CallSimSetting.PhoneDefault -> CallSimDecision.Dial(remembered?.takeIf { sims.isEmpty() || it in sims } ?: phoneDefault)
        }

    /** Where nothing can be asked (a call started in the Phone app without a SIM account): "Ask every time" reads as
     *  the phone's default. */
    fun withoutAsking(setting: CallSimSetting, remembered: Int?, phoneDefault: Int?, sims: List<Int>): Int? =
        when (val d = decide(setting, remembered, phoneDefault, sims)) {
            is CallSimDecision.Dial -> d.sub
            CallSimDecision.Ask -> decide(CallSimSetting.PhoneDefault, remembered, phoneDefault, sims).let { (it as CallSimDecision.Dial).sub }
        }
}
