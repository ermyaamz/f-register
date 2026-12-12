package app.tether.helper

/**
 * What a bridged call silences on the Android phone itself (issue #2: on a Galaxy Z Fold 6 the far end heard nothing
 * of the iPhone while the downlink was fine).
 *
 * The earpiece is always silenced: that never touches the uplink. The phone's own microphone is muted automatically
 * ([autoPlan], the default setting when no redirect mode keeps the mic out, see [MicPath]) with the vendor's own
 * microphone-source key, and with Android's mic mute only on Samsung's Qualcomm phones while the voice goes in as
 * in-call music ([autoTelecom]); otherwise never with Android's mic mute: on several audio HALs that also silences the audio injected
 * into the uplink (MediaTek for certain, Qualcomm whenever the injection is not their in-call music use case, and a
 * Galaxy Z Fold 6 with it and Samsung's tx key together, issue #2). With the user's "mute" setting ([manualPlan]) the
 * vendor key where there is one, else Android's mic mute.
 *
 * A rooted Qualcomm phone without a vendor key can switch the microphones off in its codec instead ([CodecMic], the
 * `codecMic` parameters): that counts as the vendor's key here.
 *
 * Every mute is watched during the call ([UplinkCheck]) until a check on this phone model gave an answer: the mute is
 * undone when the iPhone's voice does not reach the call. Where the check cannot see the uplink at all (a blind
 * VOICE_UPLINK, [Memory.UNVERIFIED]) only a key known to keep the injected voice ([CallAudio.Silence.blindSafe]:
 * Samsung's tx control, verified on real calls on the reference phone) stays on; any other mute is left off then.
 */
object LocalMutes {
    /** What the app remembers for this phone model (wire names as in status `helper.uplink`). */
    enum class Memory(val wire: String) {
        /** The local mic mute silenced the uplink: never mute again on this phone unless the user turns it on anew. */
        BREAKS_UPLINK("muted-locally-fixed"),
        /** A check heard the iPhone's voice in the uplink with the mute on: no need to check again. */
        OK("ok"),
        /** The uplink capture heard the iPhone neither with the mute nor without it: this phone cannot be checked. */
        UNVERIFIED("unverified");

        companion object {
            fun of(wire: String?): Memory? = entries.firstOrNull { it.wire == wire }
        }
    }

    /**
     * How this call mutes the phone's microphone: through the vendor's own keys (Samsung tx control, MediaTek UL
     * mute), through Android's mic mute (Telecom, done by the app), and whether the helper checks the uplink.
     */
    data class Plan(val vendorMic: Boolean, val telecomMic: Boolean, val check: Boolean) {
        val micMuted: Boolean get() = vendorMic || telecomMic

        companion object {
            val NONE = Plan(vendorMic = false, telecomMic = false, check = false)
        }
    }

    /** App side: ask the helper to mute the phone's microphone this call? */
    fun wantMicMute(setting: Boolean, memory: Memory?): Boolean = setting && memory != Memory.BREAKS_UPLINK

    /** App side: should the helper check the uplink while the mic is muted (not when a check on this phone already saw it work)? */
    fun wantCheck(memory: Memory?): Boolean = memory != Memory.OK

    /**
     * Whether this phone has any mic mute that leaves the injected uplink alone: the vendor's key, or Android's mic mute
     * where the vendor's HAL does not mute the injected voice with it ([CallAudio.Silence.telecomMuteKillsUplink]).
     */
    fun canMute(silence: CallAudio.Silence, inject: String? = null, codecMic: Boolean = false): Boolean =
        keys(silence, codecMic) || !silence.telecomMuteKillsUplink || telecomKeepsInCallMusic(silence, inject)

    /**
     * Qualcomm's HAL mutes only the microphone device (not the whole Tx stream) while the in-call music use case plays
     * (hardware/qcom/audio voice.c: `voice_set_device_mute_flag` switches the mic mute to a Tx device mute for
     * USECASE_INCALL_MUSIC_UPLINK), and `telephony_tx` is that use case. Seen on a Galaxy A73 (SM7325, issue #13): its
     * self-test heard `telephony_tx` in VOICE_UPLINK at the same level with Android's mic mute on (tone/base 3953583 vs
     * 3953995) and the interception track at 0, so its VOICE_UPLINK tells a dead route from a live one. Used only with
     * the user's "Muted" setting and checked during the call until it held once (issue #13, #25: the far end heard an
     * echo of itself through the open microphone). The interception track (AFE proxy) is not that use case: there the
     * mute silenced the iPhone's voice (Redmi Note 8, PR #18).
     */
    fun telecomKeepsInCallMusic(silence: CallAudio.Silence, inject: String?): Boolean =
        inject == "telephony_tx" && (silence == CallAudio.Silence.QUALCOMM || silence == CallAudio.Silence.SAMSUNG_QUALCOMM)

    /**
     * Helper side: one way to mute the mic per vendor (never both: each extra mute is one more way to silence the
     * uplink): the vendor's keys where it has them, else Android's mic mute, but never where that mutes the injected
     * voice too (Qualcomm: its HAL mutes the whole Tx path, and VOICE_UPLINK may still show the voice, so a check
     * cannot be trusted): no mic mute at all then.
     */
    fun plan(silence: CallAudio.Silence, micMute: Boolean, check: Boolean, inject: String? = null, codecMic: Boolean = false): Plan =
        if (!micMute || !canMute(silence, inject, codecMic)) Plan.NONE
        else Plan(vendorMic = keys(silence, codecMic), telecomMic = !keys(silence, codecMic), check = check)

    /**
     * A mic mute at the source: the vendor's key, or the codec's microphone muxes ([CodecMic], [codecMic]: a rooted
     * Qualcomm phone where they were found). The codec mute is before the DSP that mixes the injected voice in, so it is
     * trusted like Samsung's tx key where the uplink cannot be checked.
     */
    private fun keys(silence: CallAudio.Silence, codecMic: Boolean) = silence.vendorMicKeys || codecMic

    /**
     * The automatic layer ([MicPath.Setting.AUTO] without a redirect mode): the vendor's microphone-source key, checked
     * until this phone gave an answer (on Samsung's Qualcomm phones, which have none, Android's mic mute with in-call
     * music: [autoTelecom]); nothing where the vendor has no such key, where it silenced the uplink, or where
     * the uplink cannot be checked and the key is not known to keep the injected voice. Nothing either while no uplink
     * injection is open ([injecting] false): the client's voice cannot reach the call then, and a muted mic left the far
     * end hearing nothing at all (issue #34: a Galaxy A14 4G, Exynos 850, has no Telephony Tx device and no
     * interception API, and 1.2.6–1.3.0 muted its mic through Samsung's tx key anyway); the phone's own mic is all the
     * call has then.
     */
    fun autoPlan(silence: CallAudio.Silence, memory: Memory?, injecting: Boolean = true, inject: String? = null, codecMic: Boolean = false): Plan = when {
        !injecting || memory == Memory.BREAKS_UPLINK -> Plan.NONE
        keys(silence, codecMic) ->
            if (memory == Memory.UNVERIFIED && !silence.blindSafe && !codecMic) Plan.NONE
            else Plan(vendorMic = true, telecomMic = false, check = memory == null)
        autoTelecom(silence, inject) && memory != Memory.UNVERIFIED -> Plan(vendorMic = false, telecomMic = true, check = memory == null)
        else -> Plan.NONE
    }

    /**
     * The automatic layer's mute on a Samsung phone with a Qualcomm chip, which has no microphone-source key Tether may
     * touch (its keys left the A73's PCM device busy, issue #13): Android's mic mute while the iPhone's voice goes in as
     * in-call music ([telecomKeepsInCallMusic]), checked during the call until it held once, undone and never tried again
     * on this phone when the check hears the voice leave the uplink. On a friend's Galaxy A73 (2026-12-07, One UI 8,
     * `telephony_tx`) the check heard the iPhone with the mute on in the first call, while Auto had left the phone's mic
     * open: the far end heard the room. Other Qualcomm phones keep the choice to the user's **Muted** (PR #18: the mute
     * silenced the voice where it went in another way, and no other model has shown the check on a real call yet).
     */
    fun autoTelecom(silence: CallAudio.Silence, inject: String?): Boolean =
        silence == CallAudio.Silence.SAMSUNG_QUALCOMM && telecomKeepsInCallMusic(silence, inject)

    /** The user's "mute" setting: as [plan], checked until this phone gave an answer that holds for this mute. */
    fun manualPlan(silence: CallAudio.Silence, memory: Memory?, inject: String? = null, codecMic: Boolean = false): Plan {
        val p = plan(silence, memory != Memory.BREAKS_UPLINK, check = true, inject = inject, codecMic = codecMic)
        if (!p.micMuted) return Plan.NONE
        return p.copy(check = memory == null || (memory == Memory.UNVERIFIED && !keepWhenBlind(p, silence, codecMic)))
    }

    /** After the check found VOICE_UPLINK blind (the mute already undone): put [p]'s mute back, trusting the vendor? */
    fun keepWhenBlind(p: Plan, silence: CallAudio.Silence, codecMic: Boolean = false): Boolean =
        p.vendorMic && !p.telecomMic && (silence.blindSafe || codecMic)

    /** The plan after the uplink check found the mute silencing the iPhone's voice: no mic mute of any kind. */
    fun undone(p: Plan): Plan = p.copy(vendorMic = false, telecomMic = false)

    /**
     * Status `helper.silent`: "full" with the mic muted too or out of the call ([redirected]: a redirect audio mode, see
     * [MicPath]), "earpiece" with the earpiece only, "none" when muting failed and no mode took the call off the phone.
     */
    fun silent(p: Plan, ok: Boolean, redirected: Boolean = false): String = when {
        redirected -> "full"
        !ok -> "none"
        p.micMuted -> "full"
        else -> "earpiece"
    }
}
