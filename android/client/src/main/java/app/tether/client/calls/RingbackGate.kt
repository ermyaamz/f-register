package app.tether.client.calls

/**
 * When this phone plays its own ringback for an outgoing call: a line-by-line port of the iPhone's `RingbackGate`
 * (TetherCore, same rules, same tests in RingbackGateTest).
 *
 * A real phone is silent after the tap until the network says the far end rings (ALERTING), then plays ringback until
 * the far end is heard or answers. Telecom only says "dialing" for that whole time, so the Android phone adds `alerting`
 * to the outgoing call's `call.state` (protocol §5): false while the network has not reported ringing yet, true once it
 * has. Phones that cannot tell (older Tether builds, no precise call state, the helper not running) leave it out; then
 * the ringback starts [FALLBACK_SECONDS] after the dial, as a stand-in.
 *
 * It follows one outgoing call at a time and is idempotent for that call: once the far end was heard, or the call was
 * active, held or ended, later "dialing" updates of the same call never switch it back on; a new call starts afresh.
 * Times are seconds on any monotonic clock. Not thread-safe: [CallAudio] guards it.
 */
class RingbackGate {
    companion object {
        /**
         * Without any `alerting` from the Android phone, the ringback starts this long after the dial. Networks take
         * about 2–5 s from the dial to ALERTING, so 3 s is close to where a real phone starts; a phone that does report
         * sends `alerting: false` within a fraction of a second (its first precise state, DIALING), well inside it.
         */
        const val FALLBACK_SECONDS = 3.0
    }

    /** The Android phone's id of the call followed; null while a dial placed here has not been reported yet. */
    var cid: String? = null; private set
    /** When the dial began (placed here, or first seen); null: no outgoing call is followed. */
    var since: Double? = null; private set
    /** The latest `alerting` of the call; null: the Android phone has not said (yet). Once true it stays true. */
    var alerting: Boolean? = null; private set
    /** The far end was heard, or the call was active, held or ended: silent for the rest of this call. */
    var done = false; private set
    private var pending = false

    private fun reset() { cid = null; since = null; alerting = null; done = false; pending = false }

    /** The user placed a call on this phone; the Android phone has not reported it yet. */
    fun dialed(now: Double) {
        reset()
        since = now
        pending = true
    }

    /**
     * Every `call.state` of a call this phone shows. A dial placed here takes the first outgoing call reported (as the
     * call tracker binds it); otherwise only an outgoing call that is dialing or connecting starts to be followed.
     * Updates of other calls are ignored.
     */
    fun update(cid: String, state: String, outgoing: Boolean, alerting: Boolean?, now: Double) {
        val dialing = outgoing && (state == "dialing" || state == "connecting")
        if (cid != this.cid) {
            if (pending && outgoing) {
                pending = false
                this.cid = cid
            } else if (dialing) {
                reset()
                this.cid = cid
                since = now
            } else {
                return
            }
        }
        if (!dialing) { done = true; return }
        if (alerting == null || done) return
        if (this.alerting == true) return
        // A phone whose first report came after the fallback had already started: keep the tone (no stop and restart).
        val s = since
        if (!alerting && this.alerting == null && s != null && now - s >= FALLBACK_SECONDS) return
        this.alerting = alerting
    }

    /** The far end's audio is audible (network ringback, an announcement, the answer): the local tone stops for good. */
    fun farEndHeard() {
        if (since != null) done = true
    }

    /** The call ended or was hung up here, or the call audio stopped: nothing is followed any more. */
    fun stop() = reset()

    /** A copy (the iPhone's gate is a Swift struct, copied on assignment). */
    fun copy(): RingbackGate = RingbackGate().also { g ->
        g.cid = cid; g.since = since; g.alerting = alerting; g.done = done; g.pending = pending
    }

    /** A dial is followed and may still ring back (now or after the fallback): the far end's audio is watched. */
    val armed: Boolean get() = since != null && !done

    /** Whether the local ringback sounds at [now]. */
    fun plays(now: Double): Boolean {
        val s = since ?: return false
        if (done) return false
        alerting?.let { return it }
        return now - s >= FALLBACK_SECONDS
    }
}
