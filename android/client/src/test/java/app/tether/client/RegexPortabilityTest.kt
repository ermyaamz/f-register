package app.tether.client

import app.tether.client.model.VerificationCode
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Android compiles regular expressions with ICU, the unit tests with the host JVM. Some JVM-only syntax compiles
 * here and throws on a phone: 1.3.4's Tether Client crashed on every conversation because of an inline `U` flag
 * (#79, #89). The instrumentation test (`VerificationCodeDeviceTest`) runs on a device only; this guard runs with the
 * unit tests and CI, over the app sources of every Android module.
 */
class RegexPortabilityTest {
    /** Inline flag groups such as `(?U)`, `(?u)`, `(?d)`: ICU knows only i, m, s, w and x. */
    private val inlineFlags = Regex("""\(\?([a-zA-Z]*)(?:-([a-zA-Z]*))?[:)]""")
    /** `Pattern` flags ICU (Android) does not support. */
    private val jvmOnlyFlags = listOf("UNICODE_CHARACTER_CLASS", "CANON_EQ")

    private fun androidRoot(): File {
        var dir: File? = File("").absoluteFile
        while (dir != null && !File(dir, "settings.gradle.kts").isFile) dir = dir.parentFile
        return checkNotNull(dir) { "settings.gradle.kts of the Android build" }
    }

    @Test fun appSourcesUseOnlyRegexSyntaxThatAndroidAccepts() {
        val sources = androidRoot().walkTopDown()
            .onEnter { it.name != "build" && it.name != ".gradle" }
            .filter { it.isFile && (it.extension == "kt" || it.extension == "java") && "/src/main/" in it.invariantSeparatorsPath }
            .toList()
        assertTrue("found the app sources", sources.size > 50)
        val findings = mutableListOf<String>()
        for (file in sources) {
            file.readLines().forEachIndexed { i, line ->
                val code = line.trim()
                if (code.startsWith("//") || code.startsWith("*") || code.startsWith("/*")) return@forEachIndexed
                for (m in inlineFlags.findAll(line)) {
                    val flags = m.groupValues[1] + m.groupValues[2]
                    if (flags.isNotEmpty() && flags.any { it !in "imswx" }) findings += "${file.name}:${i + 1}: ${m.value}"
                }
                jvmOnlyFlags.filter { it in code }.forEach { findings += "${file.name}:${i + 1}: $it" }
            }
        }
        assertEquals("JVM-only regex syntax (Android's ICU throws on it)", emptyList<String>(), findings)
    }

    @Test fun theGuardSeesTheFlagThatCrashed() {
        val crashed = """(?U)(?<![\d+*/.,])\d{4,8}"""
        assertTrue(inlineFlags.findAll(crashed).any { m -> (m.groupValues[1] + m.groupValues[2]).any { it !in "imswx" } })
        assertTrue(inlineFlags.findAll("""(?i)code(?:s)?""").none { m -> (m.groupValues[1] + m.groupValues[2]).any { it !in "imswx" } })
    }

    @Test fun anOrdinaryTextInitialisesTheExtractor() {
        assertEquals(null, VerificationCode.extract("An ordinary incoming text"))
        assertEquals("123456", VerificationCode.extract("OTP: 123 456"))
    }
}
