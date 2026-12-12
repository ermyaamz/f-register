package app.tether.helper

import java.util.concurrent.TimeUnit

/** Commands as root through `su` (Magisk with Shell allowed); never asked on a phone without `su`. */
object Root {
    /** Runs [cmd] as root; its output, or null (no su, denied, failed, or no answer within [waitS] seconds). */
    fun run(cmd: String, waitS: Long = 5): String? = runCatching {
        val p = ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start()
        val out = StringBuilder()
        val reader = Thread { runCatching { p.inputStream.bufferedReader().forEachLine { out.appendLine(it) } } }.apply { isDaemon = true; start() }
        if (!p.waitFor(waitS, TimeUnit.SECONDS)) { p.destroy(); return null }
        reader.join(500)
        out.toString().takeIf { p.exitValue() == 0 }
    }.getOrNull()

    /** Whether `su` answers as root within [waitS] seconds (the first time, Magisk waits for the user to allow it). */
    fun ok(waitS: Long = 5): Boolean = run("id", waitS)?.contains("uid=0") == true
}
