package app.tether.helper

import java.io.File
import java.util.concurrent.TimeUnit

/**
 * The phone's own microphones (and its earpiece) switched off in the audio codec, for a rooted Qualcomm phone that has no vendor mic key.
 *
 * Android's mic mute on a Qualcomm HAL mutes the call's whole Tx stream after the DSP mixes the injected voice in, so
 * the far end hears nothing at all (see [LocalMutes.telecomKeepsInCallMusic]); the redirect audio modes may break the
 * uplink ([MicPath]). The codec's microphone input muxes sit before the DSP: set to `ZERO` they feed the call silence
 * while the injected voice (AFE proxy or in-call music, mixed in the DSP) still reaches the far end. Seen on a Xiaomi
 * Mi 8 (sdm845, WCD934x "tavil", custom Android 13, 2026-12-05): its call mic path `voice-dmic-ef` sets `DMIC MUX7` and
 * `DMIC MUX8`; with both held at `ZERO` the far end heard the iPhone and nothing of the room.
 *
 * The mixer controls need root (the shell user cannot open /dev/snd): one root shell ([script]) holds them at `ZERO`
 * while a flag file exists (the HAL sets them again whenever it re-applies the mic path, e.g. a switch to the speaker),
 * then puts back the last value the HAL had set. Used only where `su` answers as root without asking, and only once the
 * user has tapped a root button in Settings › Call audio fix (root) ([MagiskModule.asked]): never a Magisk prompt unasked.
 */
object CodecMic {
    /** A codec's microphone source mux: `DMIC MUX7`, `AMIC MUX8`, `TX DMIC MUX0`, `TX SMIC MUX1`. */
    private val micMux = Regex("""^(TX )?(DMIC|AMIC|SMIC) ?MUX ?\d+$""")
    /** An Rx interpolator's input mux, which feeds the earpiece amplifier: `RX INT0_1 MIX1 INP0`. */
    private val rxMux = Regex("""^RX INT\d+_\d MIX1 INP\d$""")
    private val earpiecePaths = setOf("handset", "voice-handset")
    private val comment = Regex("""<!--.*?-->""", RegexOption.DOT_MATCHES_ALL)
    private val path = Regex("""<path\s+name\s*=\s*"([^"]*)"\s*>(.*?)</path>""", RegexOption.DOT_MATCHES_ALL)
    private val ctl = Regex("""<ctl\s+name\s*=\s*"([^"]+)"\s+value\s*=\s*"([^"]*)"""")

    /**
     * The microphone source muxes the mixer configurations' microphone paths (a name with "mic": `handset-mic`,
     * `voice-dmic-ef`, `dmic3`) set to an input, in the order first seen. Empty where there are none (PAL / AudioReach
     * phones, other codecs): no codec mute there.
     */
    fun controls(mixerPaths: List<String>): List<String> = muxes(mixerPaths, micMux) { it.contains("mic", ignoreCase = true) }

    /**
     * The Rx input muxes the earpiece paths (`handset`, `voice-handset`) set to an input. Every file counts: the Mi 8's
     * `mixer_paths_overlay_static.xml` redefines `handset` on `RX INT0` where `mixer_paths_tavil.xml` has `RX INT7`, and
     * holding both at `ZERO` silences the earpiece whichever the HAL applied. The call's downlink is captured in the DSP,
     * before the codec: the iPhone still hears the far end (verified on the Mi 8, 2026-12-05).
     */
    fun earpieceControls(mixerPaths: List<String>): List<String> = muxes(mixerPaths, rxMux) { it in earpiecePaths }

    private fun muxes(mixerPaths: List<String>, mux: Regex, pathName: (String) -> Boolean): List<String> {
        val out = LinkedHashSet<String>()
        for (xml in mixerPaths) for (p in path.findAll(comment.replace(xml, ""))) {
            if (!pathName(p.groupValues[1])) continue
            for (c in ctl.findAll(p.groupValues[2])) {
                val (name, value) = c.destructured
                if (mux.matches(name) && value != "ZERO") out.add(name)
            }
        }
        return out.toList()
    }

    /**
     * The root shell's script: while [flag] exists (and at most [maxSeconds], and while the phone is in a call's audio
     * mode) every control in [ctls] is set to `ZERO` whenever it is not; the last other value seen is put back at the
     * end, only where the control still reads `ZERO`.
     */
    fun script(ctls: List<String>, flag: String, maxSeconds: Int): String = buildString {
        require(ctls.all { micMux.matches(it) || rxMux.matches(it) }) { "not a mic or earpiece mux" }
        append("end=$(( $(date +%s) + $maxSeconds ))\n")
        append("cur() { tinymix \"$1\" | sed -n 's/.*>\\([^ ]*\\).*/\\1/p'; }\n")
        // A backstop: ends on its own (and puts the controls back) once the phone is out of any call's audio mode for two
        // checks in a row, ~5 s apart, should the helper never remove the flag (a helper bug once skipped it).
        append("n=0; idle=0\n")
        append("while [ -f $flag ] && [ $(date +%s) -lt \$end ]; do\n")
        append("  n=$((n + 1)); if [ \$((n % 25)) = 0 ]; then\n")
        append("    if dumpsys audio | grep -q \"Actual mode = MODE_NORMAL\"; then idle=$((idle + 1)); else idle=0; fi\n")
        append("    [ \$idle -ge 2 ] && break\n")
        append("  fi\n")
        ctls.forEachIndexed { i, c ->
            append("  v=$(cur \"$c\"); if [ -n \"\$v\" ] && [ \"\$v\" != ZERO ]; then last$i=\$v; tinymix \"$c\" ZERO; fi\n")
        }
        append("  sleep 0.2\ndone\n")
        ctls.forEachIndexed { i, c ->
            append("[ -n \"\$last$i\" ] && [ \"$(cur \"$c\")\" = ZERO ] && tinymix \"$c\" \"\$last$i\"\n")
        }
        append("rm -f $flag\n")
    }

    // ---------------------------------------------------------------- on the phone

    /** The longest one call can hold the controls if the helper dies without removing the flag. */
    private const val MAX_SECONDS = 4 * 3600

    /** One root shell holding [ctls] at `ZERO` while its flag file exists ([script]). */
    private class Hold(name: String) {
        val flag = "/data/local/tmp/tether-codec-$name.on"
        private val file = "/data/local/tmp/tether-codec-$name.sh"
        @Volatile var ctls: List<String> = emptyList()
        private var proc: Process? = null

        @Synchronized fun start(): Boolean {
            if (ctls.isEmpty()) return false
            if (proc?.isAlive == true && File(flag).exists()) return true
            return runCatching {
                File(file).writeText(script(ctls, flag, MAX_SECONDS))
                File(flag).writeText("1")
                proc = ProcessBuilder("su", "-c", "sh $file").redirectErrorStream(true).redirectOutput(File("/dev/null")).start()
                true
            }.getOrElse { ShellEnv.log("codec hold: ${it.message}"); File(flag).delete(); false }
        }

        /** The root shell sees the flag gone, puts the HAL's values back and ends. */
        @Synchronized fun stop() {
            runCatching { File(flag).delete() }
            proc?.let { p -> runCatching { p.waitFor(2, TimeUnit.SECONDS) } }
            proc = null
        }
    }

    private val mic = Hold("mic")
    private val ear = Hold("earpiece")

    /** Whether this phone can switch its mics off in the codec (decided once, at helper start: [probe]). */
    @Volatile var ready = false
        private set

    /** Whether it can switch its earpiece off in the codec. */
    @Volatile var earpieceReady = false
        private set

    /** Why not, or which controls (for the helper's log and the self-test). */
    @Volatile var note = "not probed"
        private set

    /**
     * Decides [ready] and [earpieceReady]: a Qualcomm phone with no vendor mic key, microphone / earpiece muxes in its
     * mixer configuration, tinymix, and `su` answering as root within a few seconds (Magisk: Shell allowed; a phone
     * without `su` is never asked).
     */
    fun probe(silence: CallAudio.Silence, mixerPaths: () -> List<String>, rootAsked: () -> Boolean = { MagiskModule.asked() }) {
        ready = false; earpieceReady = false
        if (silence != CallAudio.Silence.QUALCOMM) { note = "not a Qualcomm phone without a vendor mic key"; return }
        val xml = mixerPaths()
        val mics = controls(xml); val ears = earpieceControls(xml)
        if (mics.isEmpty() && ears.isEmpty()) { note = "no microphone or earpiece mux in the mixer configuration"; return }
        // `su` only after the user tapped a root button in Settings › Call audio fix (root) (MagiskModule): a helper start
        // must never bring up Magisk's root prompt by itself.
        if (!rootAsked()) { note = "root not asked for: no root button tapped in Settings › Call audio fix (root)"; return }
        if (listOf("/system/bin/tinymix", "/vendor/bin/tinymix").none { File(it).exists() }) { note = "no tinymix"; return }
        if (!Root.ok()) { note = "no root for the shell"; return }
        mic.ctls = mics; ear.ctls = ears
        ready = mics.isNotEmpty(); earpieceReady = ears.isNotEmpty()
        note = "codec mic muxes ${mics.joinToString().ifEmpty { "none" }}; earpiece muxes ${ears.joinToString().ifEmpty { "none" }}"
    }

    /** Holds the mics off ([on]) or lets them back; true when done. */
    fun set(on: Boolean): Boolean = if (on) ready && mic.start() else { mic.stop(); true }

    /** Holds the earpiece off ([on]) or lets it back; true when done. */
    fun earpiece(on: Boolean): Boolean = if (on) earpieceReady && ear.start() else { ear.stop(); true }

    /** The call is over: mics and earpiece back. */
    fun release() { mic.stop(); ear.stop() }

    /** A starting helper: shells left by a helper that died end now, putting the controls back. */
    fun restore() { for (h in listOf(mic, ear)) runCatching { File(h.flag).delete() } }
}
