package app.tether.client.screens

import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.view.View
import org.robolectric.RuntimeEnvironment
import app.tether.client.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.annotation.Config

/**
 * Every Activity the Android client's manifest declares opens, resumes, goes to the background and closes without a
 * crash, with no data at all (not paired, nothing synced, no calls, no permissions), in English, Persian (right to left) and
 * Turkish. The list comes from the manifest, so a new screen gets this check without a test of its own.
 */
@RunWith(ScreenRunner::class)
class EveryScreenOpensTest {
    private val ctx get() = RuntimeEnvironment.getApplication()

    @Before fun setUp() = Screens.fresh()

    @Test fun english() = openAll(rtl = false)
    @Test @Config(qualifiers = "fa") fun persian() = openAll(rtl = true)
    @Test @Config(qualifiers = "tr") fun turkish() = openAll(rtl = false)

    @Test @Config(qualifiers = "fa") fun persianIsReallyPersian() =
        assertNotEquals("Persian resources are used", "Recents", ctx.getString(R.string.tab_recents))

    @Test @Config(qualifiers = "tr") fun turkishIsReallyTurkish() =
        assertNotEquals("Turkish resources are used", "Send a problem report", ctx.getString(R.string.report_title))

    @Test fun theManifestListIsRead() {
        val names = activities().map { it.substringAfterLast('.') }
        assertTrue("$names", names.containsAll(listOf("MainActivity", "ThreadActivity", "CallActivity", "UssdActivity", "ScheduledActivity", "PairActivity")))
    }

    private fun activities(): List<String> =
        ctx.packageManager.getPackageInfo(ctx.packageName, PackageManager.GET_ACTIVITIES).activities!!.map { it.name }

    /** Besides the bare start: the ways the app itself opens a screen (extras, links). */
    private val variants: Map<String, List<Intent.() -> Unit>> = mapOf(
        "MainActivity" to (0..4).map<Int, Intent.() -> Unit> { t -> { putExtra("tab", t) } } + listOf<Intent.() -> Unit>({ putExtra("number", "+10000000001") }),
        "ThreadActivity" to listOf({ putExtra("address", "+10000000001") }, { putExtra("address", "+10000000001").putExtra("thread", 7L).putExtra("focus", 3L) }),
        "UssdActivity" to listOf({ putExtra("code", "*100#") }, { putExtra("code", "*100#").putExtra("sub", 2) }),
        "StarredActivity" to listOf({ putExtra("thread", 7L).putExtra("address", "+10000000001") }),
        "FolderActivity" to listOf({ putExtra("id", 999L) }),
        "DialActivity" to listOf({ action = Intent.ACTION_DIAL; data = android.net.Uri.parse("tel:+10000000001") },
            { action = Intent.ACTION_VIEW; data = android.net.Uri.parse("tel:*100%23") }),
        "CallActivity" to listOf({ putExtra("local", "none") }, { putExtra("local", "none").putExtra("answer", true) }),
    )

    private fun openAll(rtl: Boolean) {
        val failures = ArrayList<String>()
        for (name in activities()) for ((n, extra) in (listOf<Intent.() -> Unit>({}) + variants[name.substringAfterLast('.')].orEmpty()).withIndex()) {
            try {
                @Suppress("UNCHECKED_CAST") val cls = Class.forName(name) as Class<out Activity>
                // As Android does: a screen that finishes itself while it starts (nothing to show) is not resumed.
                val c = Robolectric.buildActivity(cls, Intent(ctx, cls).apply(extra)).create()
                val a = c.get()
                val started = !a.isFinishing
                if (started) c.start().postCreate(null)
                val resumed = !a.isFinishing
                if (resumed) c.resume().visible()
                Screens.idle()
                if (resumed && !a.isFinishing && rtl)
                    assertEquals("$name lays out right to left", View.LAYOUT_DIRECTION_RTL, a.window.decorView.layoutDirection)
                if (resumed) c.pause()
                if (started) c.stop()
                c.destroy()
                Screens.idle()
            } catch (t: Throwable) {
                failures += "$name (start ${n}): ${t.javaClass.simpleName}: ${t.message}\n    " + t.stackTrace.take(6).joinToString("\n    ")
            }
        }
        assertEquals("screens that failed", "", failures.joinToString("\n"))
    }
}
