package app.tether.client.screens

import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import org.junit.Assert.assertNotNull
import org.junit.Assert.fail
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowToast

/**
 * Small helpers for the screen tests: the apps build their views in code (no layout files, no ids), so tests find
 * views by the text a user reads and tap them as a user would.
 */
object Screens {
    /** Runs what the main thread has queued (posted renders, dialogs, toasts). */
    fun idle() = shadowOf(Looper.getMainLooper()).idle()

    /** Lets [ms] of the main thread's time pass, running what was posted for then (a screen's short redraw delays). */
    fun later(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(ms))

    /** Waits up to [ms] for work on other threads (the app's own Thread { } blocks) and runs what they post back. */
    fun settle(ms: Long = 2000, until: () -> Boolean) {
        val end = System.currentTimeMillis() + ms
        while (true) {
            idle()
            if (until()) return
            if (System.currentTimeMillis() > end) return
            Thread.sleep(10)
        }
    }

    fun all(v: View): List<View> = if (v is ViewGroup) listOf(v) + (0 until v.childCount).flatMap { all(v.getChildAt(it)) } else listOf(v)

    fun root(a: Activity): View = a.window.decorView

    /** [t] without the invisible direction marks the apps put around numbers (LRI … PDI and friends). */
    fun plain(t: CharSequence?): String = t?.toString()?.filterNot { it in "\u2066\u2067\u2068\u2069\u200e\u200f\u202a\u202b\u202c\u202d\u202e" } ?: ""

    /** Every text on the screen, in order. */
    fun texts(v: View): List<String> = all(v).filterIsInstance<TextView>().filter { it.isShown }
        .map { plain(it.text) }.filter { it.isNotEmpty() }

    fun texts(a: Activity) = texts(root(a))

    /** The shown view whose text is exactly [text] (else the only one containing it). */
    fun find(v: View, text: String): TextView? {
        val shown = all(v).filterIsInstance<TextView>().filter { it.isShown }
        return shown.firstOrNull { plain(it.text) == text } ?: shown.singleOrNull { plain(it.text).contains(text) }
    }

    fun find(a: Activity, text: String) = find(root(a), text)

    fun has(a: Activity, text: String) = find(a, text) != null

    fun require(a: Activity, text: String): TextView =
        find(a, text) ?: run { fail("\"$text\" not on screen; it shows: ${texts(a)}"); throw AssertionError() }

    /** The shown view described as [desc] for TalkBack (icon buttons, tabs, keys), exactly or at its start. */
    fun byDesc(v: View, desc: String): View? {
        val shown = all(v).filter { it.isShown && it.contentDescription != null }
        return shown.firstOrNull { plain(it.contentDescription) == desc } ?: shown.firstOrNull { plain(it.contentDescription).startsWith(desc) }
    }

    fun byDesc(a: Activity, desc: String): View =
        byDesc(root(a), desc) ?: run { fail("nothing described as \"$desc\"; there are: " + all(root(a)).filter { it.isShown }.mapNotNull { it.contentDescription?.let(::plain) }); throw AssertionError() }

    /** The list on screen (the apps' long lists are ListViews filled as they scroll). */
    fun list(a: Activity): android.widget.ListView = all(root(a)).filterIsInstance<android.widget.ListView>().firstOrNull { it.isShown }
        ?: run { fail("no list on screen: ${texts(a)}"); throw AssertionError() }

    /** Every row of [l], drawn as the list draws it when it scrolls into view. */
    fun rows(l: android.widget.ListView): List<View> = (0 until l.adapter.count).map { l.adapter.getView(it, null, l) }

    /** The texts of each row of [l]. */
    fun rowTexts(l: android.widget.ListView): List<List<String>> = rows(l).map { r -> all(r).filterIsInstance<TextView>()
        .filter { it.visibility == View.VISIBLE }.map { plain(it.text) }.filter { it.isNotEmpty() } }

    /** The row of [l] that shows [text]. */
    fun rowWith(l: android.widget.ListView, text: String): Int = rowTexts(l).indexOfFirst { r -> r.any { it == text || it.contains(text) } }
        .also { if (it < 0) fail("no row with \"$text\": ${rowTexts(l)}") }

    /** A tap on row [pos], as ListView reports a finger's tap. */
    fun tapRow(l: android.widget.ListView, pos: Int) {
        l.performItemClick(l.adapter.getView(pos, null, l), pos, l.adapter.getItemId(pos)); idle()
    }

    /** A long press on row [pos]. */
    fun longTapRow(l: android.widget.ListView, pos: Int) {
        val listener = l.onItemLongClickListener ?: run { fail("the list has no long press"); return }
        listener.onItemLongClick(l, l.adapter.getView(pos, null, l), pos, l.adapter.getItemId(pos)); idle()
    }

    /** Taps the view showing [text] (or its nearest clickable parent, as a finger would) and runs what it posted. */
    fun tap(a: Activity, text: String) = tap(require(a, text))

    fun tap(v: View) {
        var t: View? = v
        while (t != null && !t.isClickable) t = t.parent as? View
        assertNotNull("nothing clickable at $v", t)
        t!!.performClick()
        later(TAP_SETTLE_MS)
    }

    /** After a tap: the screens redraw at once or within 200 ms (the call screen waits that long for Telecom). */
    private const val TAP_SETTLE_MS = 250L

    fun longTap(v: View) {
        var t: View? = v
        while (t != null && !t.isLongClickable) t = t.parent as? View
        assertNotNull("nothing long-clickable at $v", t)
        t!!.performLongClick()
        idle()
    }

    /** The dialog showing now, if any. */
    fun dialog(): Dialog? = ShadowDialog.getLatestDialog()?.takeIf { it.isShowing }

    fun alert(): AlertDialog? = dialog() as? AlertDialog

    /** Everything a dialog shows: title, message, its views and its buttons. */
    fun dialogTexts(d: Dialog): List<String> {
        val out = ArrayList<String>()
        d.window?.decorView?.let { out += texts(it) }
        if (d is AlertDialog) {
            shadowOf(d).title?.toString()?.let { if (it.isNotEmpty()) out += it }
            shadowOf(d).message?.toString()?.let { if (it.isNotEmpty()) out += it }
            for (b in listOf(AlertDialog.BUTTON_POSITIVE, AlertDialog.BUTTON_NEGATIVE, AlertDialog.BUTTON_NEUTRAL))
                d.getButton(b)?.takeIf { it.visibility == View.VISIBLE }?.text?.toString()?.let { if (it.isNotEmpty()) out += it }
        }
        return out
    }

    fun lastToast(): String? = ShadowToast.getTextOfLatestToast()

    /** The next screen the app asked Android to open (from an Activity or the app itself), or null. */
    fun started(): android.content.Intent? = shadowOf(org.robolectric.RuntimeEnvironment.getApplication()).nextStartedActivity

    /**
     * Before each screen test: no network (a proxy that refuses at once, so "Check for updates" can never reach GitHub
     * from a test), and the one-per-process update checker forgotten (it would keep the last test's app and state).
     */
    fun fresh() {
        for (p in listOf("https", "http")) { System.setProperty("$p.proxyHost", "127.0.0.1"); System.setProperty("$p.proxyPort", "9") }
        app.tether.client.update.Updater::class.java.getDeclaredField("instance").apply { isAccessible = true }.set(null, null)
    }

    /** Forgets the screens asked for so far. */
    fun clearStarted() { while (started() != null) Unit }
}
