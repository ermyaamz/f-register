package app.tether.helper

import android.os.IBinder

/**
 * Really switches a SIM off or on (owner, 2026-12-13): what Samsung's SIM manager "SIM on/off" does. Off, the network
 * sees the phone as switched off on that number (callers hear "the phone is off", no SMS arrive) until it is on again.
 *
 * First the way Android's own "Use SIM" switch does it (the SIM's UICC applications, by subscription); if the SIM is
 * still active after that, the SIM card's power (by slot). Both need MODIFY_PHONE_STATE, which the shell user has.
 */
object SimPower {
    private fun service(name: String, stub: String): Any {
        val b = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java).invoke(null, name) as IBinder
        return Class.forName("$stub\$Stub").getMethod("asInterface", IBinder::class.java).invoke(null, b)!!
    }

    private fun isub() = service("isub", "com.android.internal.telephony.ISub")

    /** The active subscription ids (the SIMs that are on). */
    fun active(): IntArray? = try {
        val s = isub()
        val m = s.javaClass.methods.filter { it.name == "getActiveSubIdList" }.minByOrNull { it.parameterTypes.size }!!
        (if (m.parameterTypes.isEmpty()) m.invoke(s) else m.invoke(s, false)) as IntArray
    } catch (t: Throwable) { null }

    private fun uicc(sub: Int, on: Boolean): String? = try {
        val s = isub()
        s.javaClass.getMethod("setUiccApplicationsEnabled", Boolean::class.javaPrimitiveType, Int::class.javaPrimitiveType)
            .invoke(s, on, sub)
        null
    } catch (t: Throwable) { "uicc: " + CallAudio.describe(t) }

    /** 0 = off, 1 = on (TelephonyManager.CARD_POWER_DOWN / CARD_POWER_UP). */
    private fun power(slot: Int, on: Boolean): String? = try {
        val p = service("phone", "com.android.internal.telephony.ITelephony")
        p.javaClass.getMethod("setSimPowerStateForSlot", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
            .invoke(p, slot, if (on) 1 else 0)
        null
    } catch (t: Throwable) { "power: " + CallAudio.describe(t) }

    private fun waitFor(sub: Int, on: Boolean, ms: Long): Boolean {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) {
            val a = active() ?: return false
            if (a.contains(sub) == on) return true
            Thread.sleep(250)
        }
        return false
    }

    /** Switches the SIM [sub] in [slot]; null when it worked. */
    fun set(sub: Int, slot: Int, on: Boolean): String? {
        if (slot !in 0..1 || sub < 0) return "unknown SIM"
        if (on) {
            val e1 = uicc(sub, true)
            if (waitFor(sub, true, 8_000)) return null
            val e2 = power(slot, true)
            if (waitFor(sub, true, 15_000)) return null
            return "The SIM did not come back on" + listOfNotNull(e1, e2).joinToString("; ", " (", ")").takeIf { e1 != null || e2 != null }.orEmpty()
        }
        val e1 = uicc(sub, false)
        if (waitFor(sub, false, 8_000)) return null
        val e2 = power(slot, false)
        if (waitFor(sub, false, 10_000)) return null
        return "This phone did not let the SIM go off" + listOfNotNull(e1, e2).joinToString("; ", " (", ")").takeIf { e1 != null || e2 != null }.orEmpty()
    }
}
