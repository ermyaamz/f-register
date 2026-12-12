package app.tether.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Best-effort translations (Turkish, #39): a missing string is fine, it shows in English, but a string that is there
 * must take the same placeholders as the English one (a wrong one crashes String.format), and there must be no key
 * English does not have. App names are never translated.
 */
class TranslationsTest {
    private val res = File("src/main/res")
    private val placeholder = Regex("""%%|%(?:\d+\$)?[-#+ 0,(]*\d*(?:\.\d+)?[sdfxc]""")

    private fun strings(dir: String): Map<String, String> =
        Regex("""<string name="([^"]+)"[^>]*>(.*?)</string>""", RegexOption.DOT_MATCHES_ALL)
            .findAll(File(res, "$dir/strings.xml").readText()).associate { it.groupValues[1] to it.groupValues[2] }

    @Test fun turkishMatchesEnglish() {
        val en = strings("values")
        val tr = strings("values-tr")
        assertTrue("values-tr has no strings", tr.isNotEmpty())
        assertEquals("keys English does not have", emptySet<String>(), tr.keys - en.keys)
        assertTrue("app names stay untranslated", "app_name" !in tr && "dialer_label" !in tr)
        for ((key, text) in tr) {
            assertEquals("placeholders of $key", placeholder.findAll(en.getValue(key)).map { it.value }.sorted().toList(),
                placeholder.findAll(text).map { it.value }.sorted().toList())
        }
    }
}
