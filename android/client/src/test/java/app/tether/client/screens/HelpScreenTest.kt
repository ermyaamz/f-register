package app.tether.client.screens

import android.app.AlertDialog
import android.content.ClipboardManager
import android.content.Intent
import app.tether.client.R
import app.tether.client.screens.ClientFixture.app
import app.tether.client.screens.Screens.alert
import app.tether.client.screens.Screens.byDesc
import app.tether.client.screens.Screens.dialogTexts
import app.tether.client.screens.Screens.has
import app.tether.client.screens.Screens.started
import app.tether.client.screens.Screens.tap
import app.tether.client.screens.Screens.texts
import app.tether.client.ui.MainActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Link › Diagnostics: the problem report (Share, Copy) and Check for updates, as a user goes through them. */
@RunWith(ScreenRunner::class)
class HelpScreenTest {
    private fun s(id: Int, vararg args: Any) = app.getString(id, *args)
    private lateinit var a: MainActivity

    @Before fun setUp() {
        Screens.fresh()
        ClientFixture.paired()
        ClientFixture.data()
        a = ClientFixture.open(MainActivity::class.java) { putExtra(MainActivity.EXTRA_TAB, 4) }.get()
        tap(a, s(R.string.link_diagnostics))
        Screens.clearStarted()
    }

    private fun report(): AlertDialog {
        tap(a, s(R.string.report_title))
        Screens.settle(10_000) { alert()?.let { dialogTexts(it).contains(s(R.string.action_close)) } == true }
        return alert() ?: throw AssertionError("no report dialog")
    }

    @Test fun theProblemReportIsBuiltAndShown() {
        val d = report()
        val all = dialogTexts(d)
        assertTrue("$all", all.contains(s(R.string.report_title)))
        assertTrue("$all", all.any { it.startsWith(s(R.string.report_ready, 0).substringBefore("(")) })
        assertTrue("it has the client's section: $all", all.any { it.contains("Tether") })
        // Test data never appears in it: numbers and names are scrubbed.
        assertTrue("no test number in the report", all.none { it.contains("10000000001") || it.contains("Ada Test") })
    }

    @Test fun theReportIsSharedAsAFile() {
        report().getButton(AlertDialog.BUTTON_POSITIVE).performClick(); Screens.idle()
        val chooser = started()
        assertEquals(Intent.ACTION_CHOOSER, chooser?.action)
        @Suppress("DEPRECATION") val send = chooser!!.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)!!
        assertEquals(Intent.ACTION_SEND, send.action)
        assertNotNull("as a file", @Suppress("DEPRECATION") send.getParcelableExtra<android.net.Uri>(Intent.EXTRA_STREAM))
    }

    @Test fun theReportIsCopied() {
        report().getButton(AlertDialog.BUTTON_NEUTRAL).performClick(); Screens.idle()
        val clip = app.getSystemService(ClipboardManager::class.java).primaryClip?.getItemAt(0)?.text?.toString().orEmpty()
        assertTrue(clip.isNotEmpty())
        assertTrue(Screens.lastToast().orEmpty().isNotEmpty())
    }

    @Test fun checkForUpdatesAsksAndSaysWhenGitHubCannotBeReached() {
        tap(a, s(R.string.update_check))
        assertTrue("asking: ${texts(a)}", has(a, s(R.string.update_checking)) || has(a, s(R.string.update_err_network)))
        Screens.settle(10_000) { has(a, s(R.string.update_err_network)) }
        assertTrue(texts(a).toString(), has(a, s(R.string.update_err_network)))
        assertTrue("and it can be tried again", has(a, s(R.string.update_check)))
    }

    @Test fun theLinkLogShowsAndCopies() {
        tap(a, s(R.string.link_log))
        val d = alert()!!
        d.getButton(AlertDialog.BUTTON_NEUTRAL).performClick(); Screens.idle()
        assertNotNull(app.getSystemService(ClipboardManager::class.java).primaryClip)
    }

    @Test fun backgroundAndPermissionButtonsOpenAndroidsPages() {
        tap(a, s(R.string.allow_background))
        assertEquals(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, started()?.action)
        assertNotNull(byDesc(a, s(R.string.back)))
    }
}
