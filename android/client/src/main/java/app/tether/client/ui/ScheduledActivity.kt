package app.tether.client.ui

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ListView
import app.tether.client.R
import app.tether.client.model.ScheduledText

/**
 * Every text the Android phone will send later, from every chat, by day: who, the text, the time and the SIM. A tap
 * offers send now, change the time or text, or delete; the chat opens from there too.
 */
class ScheduledActivity : Activity() {
    private lateinit var list: ListView
    private lateinit var empty: View
    private val listener: () -> Unit = { render() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(col(R.color.background)) }
        val header = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; isBaselineAligned = false; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(4), dp(10), dp(16), dp(4)) }
        header.addView(iconButton(R.drawable.ic_arrow_back, getString(R.string.back)) { finish() })
        header.addView(label(getString(R.string.scheduled_title), size = 19f, bold = true).apply { setPadding(dp(8), 0, dp(8), 0) }.weight())
        root.addView(header)
        list = ListView(this).apply { divider = null; selector = android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT) }
        empty = label(getString(R.string.scheduled_empty), R.color.muted, 14f).apply {
            gravity = Gravity.CENTER; textAlignment = View.TEXT_ALIGNMENT_CENTER; setPadding(dp(32), dp(48), dp(32), 0); visibility = View.GONE }
        root.addView(android.widget.FrameLayout(this).apply { addView(list); addView(empty) }, LinearLayout.LayoutParams(-1, 0, 1f))
        root.addView(label(getString(R.string.scheduled_hint), R.color.muted, 13f).apply { setPadding(dp(20), dp(8), dp(20), dp(12)) })
        setContentView(root)
        fitSystemBars(root)
    }

    override fun onResume() { super.onResume(); app.addListener(listener); render() }
    override fun onPause() { app.removeListener(listener); super.onPause() }

    private fun render() {
        val items = app.state.scheduled
        empty.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
        // A day heading before each day's texts.
        val rows = ArrayList<Any>()
        var day = -1L
        for (t in items) { val d = dayStart(t.at); if (d != day) { day = d; rows += d }; rows += t }
        val first = list.firstVisiblePosition; val top = list.getChildAt(0)?.top ?: 0
        list.adapter = Rows(rows) { r -> if (r is Long) heading(r) else row(r as ScheduledText) }
        list.setOnItemClickListener { _, _, pos, _ -> (rows.getOrNull(pos) as? ScheduledText)?.let(::menu) }
        list.setSelectionFromTop(first, top)
    }

    private fun heading(day: Long) = label(upper(scheduleDay(day)), R.color.accent, 12f, bold = true).apply {
        setPadding(dp(20), dp(16), dp(20), dp(4)) }

    private fun menu(t: ScheduledText) {
        android.app.AlertDialog.Builder(this).setItems(arrayOf(getString(R.string.scheduled_open_chat), getString(R.string.scheduled_more))) { _, w ->
            if (w == 0) startActivity(Intent(this, ThreadActivity::class.java).putExtra(ThreadActivity.EXTRA_ADDRESS, t.to)
                .putExtra(ThreadActivity.EXTRA_THREAD, app.state.threadFor(t.to) ?: Long.MIN_VALUE))
            else scheduledMenu(t) { render() }
        }.show()
    }

    /** Who, the text, and on the side the time and the SIM (red with "Not sent" when the phone could not send it). */
    private fun row(t: ScheduledText): View {
        val s = app.state
        val name = s.name(t.to)
        val who = name ?: app.format(t.to)
        val photo = s.photo(t.to)
        val pic = if (name == null && photo == null) android.widget.ImageView(this).apply {
            setImageDrawable(icon(R.drawable.ic_person, R.color.muted, 26)); scaleType = android.widget.ImageView.ScaleType.CENTER
            background = round(R.color.surface, 48)
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginEnd = dp(14) }
        } else avatar(who, photo, 48).apply { (layoutParams as LinearLayout.LayoutParams).marginEnd = dp(14) }
        val failed = t.err != null
        val sim = s.sims.takeIf { it.size > 1 }?.firstOrNull { it.sub == t.sub }?.let { it.name.ifEmpty { getString(R.string.sim_n, it.slot + 1) } }
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; isBaselineAligned = false; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(12)); minimumHeight = dp(76)
            addView(pic)
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                addView(label(who, R.color.text, 16f, bold = true).apply { setSingleLine(); ellipsize = android.text.TextUtils.TruncateAt.END; setPadding(0, 0, 0, dp(2)) })
                addView(label(t.body.replace('\n', ' '), R.color.muted, 14f).apply {
                    maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END; setPadding(0, 0, 0, 0)
                    textDirection = View.TEXT_DIRECTION_FIRST_STRONG; textAlignment = View.TEXT_ALIGNMENT_TEXT_START })
            }, LinearLayout.LayoutParams(0, -2, 1f))
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL; gravity = Gravity.END; setPaddingRelative(dp(10), 0, 0, 0)
                addView(label(android.text.format.DateUtils.formatDateTime(context, t.at, android.text.format.DateUtils.FORMAT_SHOW_TIME),
                    if (failed) R.color.bad else R.color.text, 13f, bold = true).apply { setPadding(0, 0, 0, 0) }, LinearLayout.LayoutParams(-2, -2))
                val under = if (failed) getString(R.string.scheduled_not_sent) else sim
                under?.let { addView(label(it, if (failed) R.color.bad else R.color.accent, 12f).apply { setPadding(0, dp(2), 0, 0) }, LinearLayout.LayoutParams(-2, -2)) }
            }, LinearLayout.LayoutParams(-2, -2))
            contentDescription = listOfNotNull(who, scheduleTime(t.at), sim, if (failed) getString(R.string.scheduled_not_sent) else null, t.body).joinToString(", ")
        }
    }
}
