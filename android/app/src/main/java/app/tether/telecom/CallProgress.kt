package app.tether.telecom

/**
 * Whether the far end of an outgoing call rings, for its `call.state` field `alerting` (protocol §5). Telecom says
 * "dialing" from the tap until the answer; the network's own progress comes from the helper's precise call state
 * (§6 INFO `precise`) for SIM calls, and from the debug hooks for the test line (it has no network).
 *
 * A call gets the field only once a precise state was seen for it (the helper's listener works on this phone): false
 * until ALERTING, then true for the rest of its dialing. Without any, it has none, and clients fall back to their timed
 * ringback. A precise state that arrives before Telecom shows the call (the modem can be quicker) is kept for
 * [earlyMs] and given to the next outgoing call that asks. Thread-safe.
 */
class CallProgress(private val earlyMs: Long = 3000) {
    private val seen = HashMap<String, Boolean>()
    private var early: Pair<String, Long>? = null

    /**
     * A precise foreground state ([fg]: "dialing", "alerting", …) for the outgoing call [cid]; null when Telecom shows
     * no such call yet. Only "dialing" and "alerting" count. True when the call's `alerting` changed.
     */
    @Synchronized fun note(cid: String?, fg: String, nowMs: Long): Boolean {
        if (fg != "dialing" && fg != "alerting") { if (cid == null) early = null; return false }
        if (cid == null) { early = fg to nowMs; return false }
        val before = seen[cid]
        val after = before == true || fg == "alerting"
        seen[cid] = after
        return before != after
    }

    /**
     * The `alerting` of a call's state: null unless the call is outgoing and dialing or connecting ([dialingOut]) and a
     * precise state was seen for it. [adoptEarly]: an early precise state may be its own (never for the test line).
     */
    @Synchronized fun alerting(cid: String, dialingOut: Boolean, nowMs: Long, adoptEarly: Boolean = true): Boolean? {
        if (!dialingOut) return null
        if (cid !in seen && adoptEarly) early?.let { (fg, at) ->
            early = null
            if (nowMs - at <= earlyMs) seen[cid] = fg == "alerting"
        }
        return seen[cid]
    }

    /** The call ended. */
    @Synchronized fun forget(cid: String) { seen.remove(cid) }
}
