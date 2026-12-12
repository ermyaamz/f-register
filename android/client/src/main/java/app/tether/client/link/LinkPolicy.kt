package app.tether.client.link

/**
 * The reconnect decisions of the iPhone's TetherLink, kept pure so they are unit-tested (ClientLinkPolicyTest):
 * reconnect at once after a failure, back off only when setup keeps failing, a 12 s setup watchdog, a session
 * restarted on a Bluetooth connection that is still up (twice in a row at most), and what each REJECT means.
 * Client only (#50, not on the iPhone): the second established L2CAP session in 15 minutes that loses its stream is
 * followed by one session over GATT ([Next.RestartOnGatt]); the setup after that one prefers L2CAP again.
 */
class ClientLinkPolicy(private val now: () -> Long = System::currentTimeMillis) {
    private val failures = ArrayDeque<Long>()
    private var lastL2capFailure: Long? = null
    /** Sessions restarted in a row on a connection that stayed up (reset when a session comes up). */
    var restartsOnOpenConnection = 0; private set

    /** A session came up: forget earlier failures. */
    fun up() { failures.clear(); restartsOnOpenConnection = 0 }

    /** The app came to the foreground: connecting must take seconds, not a back-off. */
    fun forget() { failures.clear() }

    /** Transport history belongs to one pairing, and survives successful reconnects to that same phone. */
    fun forgetL2capFailures() { lastL2capFailure = null }

    /**
     * A session failed. [connectionUp]: the Bluetooth connection is still there. Returns what to do next.
     * Setup timeouts and pairing attempts always start from a fresh connection.
     */
    fun failed(reason: String, connectionUp: Boolean, pairing: Boolean, establishedL2cap: Boolean = false): Next {
        if (connectionUp && restartsOnOpenConnection < 2 && !pairing && !reason.startsWith(SETUP_TIMEOUT)) {
            restartsOnOpenConnection++
            if (establishedL2cap && (reason == L2CAP_STREAM_ENDED || reason.startsWith("framing: "))) {
                val at = now()
                val previous = lastL2capFailure
                // A fresh L2CAP session can come up successfully and then hit the same failure minutes later (#50).
                // Try GATT once. If that session later drops, try the normal transport again.
                if (previous != null && at - previous < L2CAP_FAILURE_WINDOW_MS) {
                    lastL2capFailure = null
                    return Next.RestartOnGatt
                }
                lastL2capFailure = at
            }
            return Next.RestartOnConnection
        }
        restartsOnOpenConnection = 0
        return reconnect()
    }

    /** The connection itself went (or failed to come up). */
    fun disconnected(): Next { restartsOnOpenConnection = 0; return reconnect() }

    private fun reconnect(): Next {
        val t = now()
        while (failures.isNotEmpty() && t - failures.first() >= 60_000) failures.removeFirst()
        failures.addLast(t)
        // At once for the first three failures in a minute; then a pause growing with each failure, at most 30 s.
        return if (failures.size <= 3) Next.Reconnect(0) else Next.Reconnect(minOf(30, 2 * failures.size) * 1000L)
    }

    /** What a REJECT from the Android phone means (protocol §3): [reason] is its first byte. */
    fun rejected(reason: Int, pairing: Boolean): Reject = when {
        reason == 3 && pairing -> Reject.PairingExpired
        reason == 2 -> Reject.Wait(UNKNOWN_RETRY_MS, "unknown_device")
        reason == 4 -> Reject.Wait(BUSY_RETRY_MS, null)
        else -> Reject.Fail
    }

    sealed class Reject {
        /** Pairing code expired or already used: stop this pairing attempt and forget the half-made pairing. */
        object PairingExpired : Reject()
        /** Keep the keys, try again after [ms]; [problem] is shown when not null. */
        data class Wait(val ms: Long, val problem: String?) : Reject()
        /** Anything else: an ordinary failure (reconnect rules apply). */
        object Fail : Reject()
    }

    sealed class Next {
        object RestartOnConnection : Next()
        object RestartOnGatt : Next()
        data class Reconnect(val afterMs: Long) : Next()
    }

    companion object {
        const val SETUP_TIMEOUT = "setup timed out"
        const val L2CAP_STREAM_ENDED = "L2CAP stream ended"
        private const val L2CAP_FAILURE_WINDOW_MS = 15 * 60_000L
        /** Services → PSM → L2CAP → handshake normally takes well under a second. */
        const val SETUP_WATCHDOG_MS = 12_000L
        /** No L2CAP channel within this long after the PSM read: the GATT pipe is used. */
        const val L2CAP_TIMEOUT_MS = 6_000L
        /** A connect (to a known or a scanned address) that has not completed is renewed. */
        const val CONNECT_WATCHDOG_MS = 10_000L
        /** Keep-alive ping while linked (the Android phone answers at once). */
        const val PING_MS = 25_000L
        /** A record half received for this long: the stream is stuck (a lost GATT chunk). */
        const val STALL_MS = 10_000L
        /**
         * Nothing received for this long although we ping every 25 s: the link is dead (an Android central is not
         * suspended like an iPhone app, so a silent link is not normal). A ping is sent first and the verdict waits
         * [SILENCE_GRACE_MS] more, so a CPU that slept through our timers is not taken for a dead link.
         */
        const val SILENCE_MS = 80_000L
        const val SILENCE_GRACE_MS = 10_000L

        /** REJECT 2 (the Android phone does not know us): keep the keys, try again after a minute. */
        const val UNKNOWN_RETRY_MS = 60_000L
        /** REJECT 4 (busy, e.g. a test holds the link): try again soon. */
        const val BUSY_RETRY_MS = 5_000L
    }
}

/**
 * Other Android phones running Tether nearby (#88, the same rules as the iPhone's ForeignPeripherals). The client
 * connects to any phone advertising the Tether service; one that does not know this phone refuses the handshake (2:
 * unknown device, or 3 while pairing: no pairing window open). Such a phone is left alone for a while, so the client
 * keeps trying its own phone instead of connecting to the stranger again and again.
 */
class ForeignPhones(private val now: () -> Long = System::currentTimeMillis) {
    private val until = HashMap<String, Long>()

    /** Marks [address] as a phone that refused this one. */
    fun add(address: String) { until[address] = now() + IGNORE_MS }
    /** True while [address] is ignored. */
    fun ignores(address: String): Boolean {
        val t = now()
        until.entries.removeAll { it.value <= t }
        return address in until
    }
    /** Forgets every entry (a new pairing: the user may have just opened a pairing window on that phone). */
    fun clear() = until.clear()

    enum class Verdict { STRANGER, REPORT }

    companion object {
        const val IGNORE_MS = 600_000L
        /** After the first phone refused a pairing: how long another phone has to take the code before it counts as refused. */
        const val PAIRING_GRACE_MS = 15_000L

        /**
         * What a reject means: a stranger (ignore it, keep looking) or the paired phone itself (report it as before).
         * While pairing, the first refusal may come from another Tether phone, a second one is reported; outside
         * pairing, a reject 2 from an address other than the paired phone's last one is a stranger.
         */
        fun verdict(reason: Int, from: String?, known: String?, pairing: Boolean, earlierPairingRejects: Int): Verdict = when {
            from == null -> Verdict.REPORT
            reason == 3 && pairing -> if (earlierPairingRejects == 0) Verdict.STRANGER else Verdict.REPORT
            reason == 2 && !pairing -> if (known != null && known != from) Verdict.STRANGER else Verdict.REPORT
            else -> Verdict.REPORT
        }
    }
}
