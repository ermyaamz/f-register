package app.tether.helper

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Installs, checks and removes [IncallMusicModule] with Magisk, for the app's "fix call audio" button (helper frame
 * MODULE). Magisk only: other root tools are not offered it.
 *
 * `state` (wire): `not-needed` (the mixer configuration has the path, or the phone is no legacy Qualcomm one),
 * `no-root` (needed, but no su answering as root), `no-magisk` (needed, but root is not Magisk), `not-for` (needed, but its files are not the kind the module is
 * for: `why`), `available`, `pending` (installed, active after a reboot), `active` (on, and the phone's files show it),
 * `inactive` (installed but its files do not show: disabled in Magisk, or not mounted), `removing` (removed at the next
 * reboot).
 *
 * `su` is never run until the user taps Install, Remove or Restart in the card ([ASKED] remembers that tap): before it,
 * the state comes from files any shell can read ([preRootState]), so opening Settings never brings up Magisk's root
 * prompt, and a phone where a route into the call works ([CallAudio.uplinkUnwired] false, every Samsung) is never
 * offered the module.
 */
object MagiskModule {
    private const val ID = IncallMusicModule.ID
    private const val ZIP = "/data/local/tmp/$ID.zip"
    /** Written when the user first taps Install, Remove or Restart: from then on the state may ask `su`. */
    private const val ASKED = "/data/local/tmp/$ID.asked"
    /** In the mixer paths the module writes ([IncallMusicModule.build]): its files are mounted. */
    private const val MARK = "Tether (IncallMusicModule)"

    /**
     * The state without `su` (pure: tested), or null when `su` may be asked: [needed] (nothing reaches the call on this
     * phone, [CallAudio.uplinkUnwired]), [ours] (the module's files are mounted), [asked] (the user has tapped one of the
     * card's buttons on this phone), [suFound] (an `su` on the shell's PATH).
     */
    fun preRootState(needed: Boolean, ours: Boolean, asked: Boolean, suFound: Boolean): String? = when {
        !needed && !ours -> "not-needed"
        asked -> null
        ours -> "active"
        !suFound -> "no-root"
        else -> "available"
    }

    /** The state from what was found (pure: tested). */
    fun stateOf(root: Boolean, magisk: Boolean, update: Boolean, installed: Boolean, remove: Boolean, disable: Boolean,
                afeProxyMissing: Boolean, buildError: String?): Pair<String, String?> = when {
        !root -> (if (afeProxyMissing) "no-root" else "not-needed") to null
        !magisk -> (if (afeProxyMissing) "no-magisk" else "not-needed") to null
        remove -> "removing" to null
        update -> "pending" to null
        installed && !disable && !afeProxyMissing -> "active" to null
        installed -> "inactive" to (if (disable) "disabled in Magisk" else "its files are not in place: reboot the phone")
        !afeProxyMissing -> "not-needed" to null
        buildError != null -> "not-for" to buildError
        else -> "available" to null
    }

    fun state(full: Boolean = File(ASKED).exists()): JSONObject {
        val qualcomm = CallAudio.silence == CallAudio.Silence.QUALCOMM || CallAudio.silence == CallAudio.Silence.SAMSUNG_QUALCOMM
        if (!qualcomm) return JSONObject().put("state", "not-needed")
        val mixer = vendorFiles("mixer_paths").values.toList()
        preRootState(CallAudio.uplinkUnwired, mixer.any { MARK in it }, full, suFound())?.let { return JSONObject().put("state", it) }
        val missing = UplinkRoutes.afeProxyMissing(mixer)
        // The first time, Magisk asks the user to allow root for Shell: time to answer its prompt.
        val root = Root.ok(waitS = 30)
        val magisk = root && Root.run("magisk -V")?.trim()?.toIntOrNull() != null
        val flags = if (magisk) Root.run("for f in /data/adb/modules_update/$ID /data/adb/modules/$ID /data/adb/modules/$ID/remove " +
            "/data/adb/modules/$ID/disable; do [ -e \$f ] && echo \$f; done; true").orEmpty() else ""
        val installed = flags.lines().any { it == "/data/adb/modules/$ID" }
        val buildError = if (magisk && missing && !installed) runCatching { built(); null }.getOrElse { it.message ?: "$it" } else null
        val (s, why) = stateOf(root, magisk, flags.contains("modules_update/$ID"), installed, flags.contains("$ID/remove"),
            flags.contains("$ID/disable"), missing, buildError)
        return JSONObject().put("state", s).apply { why?.let { put("why", it) } }
    }

    private fun built(): IncallMusicModule.Built {
        val pcm = Root.run("cat /proc/asound/pcm") ?: throw IncallMusicModule.NotFor("cannot read /proc/asound/pcm")
        val card = Root.run("tinymix", 10)?.let { IncallMusicModule.controlNames(it) }.orEmpty()
        return IncallMusicModule.build(vendorFiles("mixer_paths"), vendorFiles("audio_platform_info"), pcm, card)
    }

    /** An `su` the helper could start (`Root` runs it from the PATH), looked for without running it. */
    private fun suFound(): Boolean = (System.getenv("PATH").orEmpty().split(':') + listOf("/system/bin", "/system/xbin", "/sbin"))
        .filter { it.isNotEmpty() }.any { runCatching { File(it, "su").exists() }.getOrDefault(false) }

    /** The user tapped one of the card's buttons: `su` may be asked from now on (best effort: else the next tap again). */
    private fun markAsked() { runCatching { File(ASKED).writeText("1") } }

    /** The user has tapped one of the card's root buttons: from then on other root uses ([CodecMic]) may ask `su` too. */
    fun asked(): Boolean = runCatching { File(ASKED).exists() }.getOrDefault(false)

    /** `/vendor/etc/<prefix>*.xml` by path without the leading slash (`vendor/etc/mixer_paths_tavil.xml`). */
    private fun vendorFiles(prefix: String): Map<String, String> =
        File("/vendor/etc").listFiles { f -> f.name.startsWith(prefix) && f.name.endsWith(".xml") }.orEmpty()
            .mapNotNull { f -> runCatching { "vendor/etc/${f.name}" to f.readText() }.getOrNull() }.toMap()

    /** Builds the module from this phone's files and installs it with Magisk; then the state (`pending` when it worked). */
    fun install(): JSONObject {
        markAsked()
        val s = state(full = true)
        if (s.optString("state") != "available") return s.put("error", "not available: ${s.optString("state")}")
        return try {
            val b = built()
            File(ZIP).writeBytes(IncallMusicModule.zip(b))
            val out = Root.run("magisk --install-module $ZIP && echo TETHER_INSTALL_OK", waitS = 90)
            ShellEnv.log("module install: ${out?.lines()?.lastOrNull { it.isNotBlank() } ?: "no answer"}")
            val r = state(full = true)
            if (out?.contains("TETHER_INSTALL_OK") != true) r.put("error", "Magisk did not install it" + (out?.let { ": " + it.trim().lines().takeLast(3).joinToString(" / ") } ?: ""))
            r.put("notes", JSONArray(b.notes))
        } catch (e: IncallMusicModule.NotFor) {
            state(full = true).put("error", e.message)
        } finally { File(ZIP).delete() }
    }

    /** Marks it for removal (a pending install is dropped at once); the phone's own files are back after a reboot. */
    fun remove(): JSONObject {
        markAsked()
        Root.run("rm -rf /data/adb/modules_update/$ID; [ -d /data/adb/modules/$ID ] && touch /data/adb/modules/$ID/remove; true")
        return state(full = true)
    }

    /** Reboots the phone (the user asked, in the app). */
    fun reboot() { markAsked(); Root.run("svc power reboot || reboot", waitS = 10) }

    /** MODULE `{do: state|install|remove|reboot}` → INFO `{module: …}`. */
    fun handle(req: JSONObject): JSONObject = when (req.optString("do", "state")) {
        "install" -> install()
        "remove" -> remove()
        "reboot" -> { reboot(); state() }
        else -> state()
    }
}
