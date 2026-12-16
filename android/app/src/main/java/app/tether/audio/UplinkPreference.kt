package app.tether.audio

import android.content.SharedPreferences

/**
 * The first route to try when opening a call's uplink (Settings › Uplink method). The helper still tries the others
 * after it (`UplinkRoutes.fixedOrAuto`), so a manual choice that does not open never leaves a call without uplink.
 * [Method.AUTO] is what every version before this setting did: the last self-test's choice first, else the helper's
 * own order.
 */
internal class UplinkPreference(private val prefs: SharedPreferences) {
    enum class Method(val wire: String) {
        AUTO("auto"), INTERCEPT("intercept"), TELEPHONY_TX("telephony_tx"), POLICY_MIX("policy_mix");

        companion object {
            fun fromWire(value: String?): Method? = entries.firstOrNull { it.wire == value }
        }
    }

    val selection: Method
        get() = Method.fromWire(prefs.getString(OVERRIDE, null)) ?: Method.AUTO

    val preferred: Method
        get() = selection.takeUnless { it == Method.AUTO } ?: recommended() ?: Method.AUTO

    /** The self-test's method (kept), or one calls taught: that one only for [LEARNED_FOR_MS], then the helper's own
     *  order again, so one bad stretch never sets the method for good (v17: the A52s stayed on policy_mix). */
    private fun recommended(): Method? {
        val at = prefs.getLong(LEARNED_AT, 0L)
        if (at > 0L && System.currentTimeMillis() - at > LEARNED_FOR_MS) {
            prefs.edit().remove(RECOMMENDED).remove(LEARNED_AT).apply()
            return null
        }
        return Method.fromWire(prefs.getString(RECOMMENDED, null))
    }

    /** Forgets what calls and the self-test taught; a manual choice stays. */
    fun forgetLearned() {
        prefs.edit().remove(RECOMMENDED).remove(PENDING).remove(LEARNED_AT).apply()
    }

    /** A manual choice, or back to Automatic (the self-test's remembered choice is kept: Automatic works as before). */
    fun select(method: Method) {
        prefs.edit().apply {
            if (method == Method.AUTO) remove(OVERRIDE)
            else putString(OVERRIDE, method.wire)
        }.apply()
    }

    /** Forgets the manual choice and the self-test's choice: the helper's own order (`dbg.sh inject auto`). */
    fun reset() {
        prefs.edit().remove(OVERRIDE).remove(RECOMMENDED).remove(PENDING).remove(LEARNED_AT).apply()
    }

    fun rememberSelfTest(value: String?) {
        val method = Method.fromWire(value)?.takeUnless { it == Method.AUTO } ?: return
        prefs.edit().putString(RECOMMENDED, method.wire).remove(LEARNED_AT).apply()
    }

    /**
     * A call in Automatic whose injection the helper switched away from a track that was stuck or taken too slowly
     * (stats `injectSwitched` "old → new: why") to one that carried the iPhone's voice: the next calls start with that
     * one, as after a self-test (#104: a Xiaomi took `intercept` at ~14.8 kHz, the far end heard nothing).
     * v17: only after the same switch in two calls in a row: one odd call no longer sets the method for all later ones.
     */
    fun learnFromCall(stats: org.json.JSONObject) {
        val to = learned(selection, stats.optString("injectSwitched").ifEmpty { null }, stats.optString("inject").ifEmpty { null },
            stats.optInt("uplinkSpeechFrames", -1))
        when {
            to == null -> if (prefs.contains(PENDING)) prefs.edit().remove(PENDING).apply()
            prefs.getString(PENDING, null) == to.wire ->
                prefs.edit().putString(RECOMMENDED, to.wire).putLong(LEARNED_AT, System.currentTimeMillis()).remove(PENDING).apply()
            else -> prefs.edit().putString(PENDING, to.wire).apply()
        }
    }

    companion object {
        /** What [learnFromCall] remembers, or null: Automatic only, a switch to another method, the iPhone's voice heard. */
        fun learned(selection: Method, switched: String?, inject: String?, uplinkSpeechFrames: Int): Method? {
            if (selection != Method.AUTO || switched == null || uplinkSpeechFrames <= 0) return null
            val to = Method.fromWire(inject)?.takeUnless { it == Method.AUTO } ?: return null
            return to.takeUnless { switched.substringBefore(" →").trim() == inject }
        }

        private const val OVERRIDE = "inject_override"
        private const val PENDING = "inject_learning"
        private const val LEARNED_AT = "inject_learned_at"
        private const val LEARNED_FOR_MS = 3L * 24 * 60 * 60 * 1000
        // Older versions stored both their self-test and ADB preference here.
        private const val RECOMMENDED = "inject"
    }
}
