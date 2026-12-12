package app.tether.client.ui

import android.app.Activity
import android.app.AlertDialog
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import app.tether.client.R
import app.tether.client.model.ScheduleTimes
import app.tether.client.model.ScheduledText

// Scheduled texts, shared by the chat (hold Send, the dashed bubbles) and the Scheduled list.

/**
 * "Schedule this text": the quick times (later today, tonight, tomorrow morning) and Pick date & time; under the
 * title, which SIM sends it and that it goes from the Android phone. [current]: changing that text's time.
 */
fun Activity.scheduleSheet(current: ScheduledText?, sub: Int?, chosen: (Long) -> Unit) {
    val quick = ScheduleTimes.quick(System.currentTimeMillis())
    val names = quick.map { c ->
        getString(when (c.kind) { ScheduleTimes.Kind.LATER_TODAY -> R.string.schedule_later_today
            ScheduleTimes.Kind.TONIGHT -> R.string.schedule_tonight; ScheduleTimes.Kind.TOMORROW_MORNING -> R.string.schedule_tomorrow }) +
            "  ·  " + android.text.format.DateUtils.formatDateTime(this, c.at, android.text.format.DateUtils.FORMAT_SHOW_TIME)
    } + getString(R.string.schedule_pick)
    val simSub = current?.sub ?: sub
    val sim = app.state.sims.takeIf { it.size > 1 }?.firstOrNull { it.sub == simSub }?.let { it.name.ifEmpty { getString(R.string.sim_n, it.slot + 1) } }
    val head = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; setPadding(dp(24), dp(20), dp(24), dp(4))
        addView(label(getString(if (current == null) R.string.schedule_title else R.string.schedule_change), size = 19f, bold = true))
        addView(label(if (sim != null) getString(R.string.schedule_note_sim, sim) else getString(R.string.schedule_note), R.color.muted, 13f))
    }
    AlertDialog.Builder(this).setCustomTitle(head).setItems(names.toTypedArray()) { _, w ->
        if (w < quick.size) chosen(quick[w].at)
        else pickDateTime(current?.at ?: (System.currentTimeMillis() + 3600_000L), chosen)
    }.setNegativeButton(android.R.string.cancel, null).show()
}

/** A scheduled text: send it now, change its time or text, or delete it. */
fun Activity.scheduledMenu(t: ScheduledText, changed: () -> Unit) {
    val s = app.state
    val opts = arrayOf(getString(R.string.schedule_send_now), getString(R.string.schedule_change), getString(R.string.schedule_edit_text), getString(R.string.delete))
    AlertDialog.Builder(this).setTitle(scheduleTime(t.at)).setItems(opts) { _, w ->
        when (w) {
            0 -> { s.sendScheduledNow(t.id); changed() }
            1 -> scheduleSheet(t, t.sub) { at -> s.schedule(t.to, t.body, at, t.sub, t.id) }
            2 -> {
                val f = EditText(this).apply { setText(t.body); setSelection(t.body.length); textDirection = View.TEXT_DIRECTION_FIRST_STRONG }
                AlertDialog.Builder(this).setTitle(R.string.schedule_edit_text)
                    .setView(android.widget.FrameLayout(this).apply { setPadding(dp(20), dp(8), dp(20), 0); addView(f) })
                    .setPositiveButton(R.string.save) { _, _ -> f.text.toString().takeIf { it.isNotBlank() }?.let { s.schedule(t.to, it, t.at, t.sub, t.id) } }
                    .setNegativeButton(android.R.string.cancel, null).show()
            }
            3 -> AlertDialog.Builder(this).setMessage(R.string.schedule_delete_confirm)
                .setPositiveButton(R.string.delete) { _, _ -> s.unschedule(t.id) }
                .setNegativeButton(android.R.string.cancel, null).show()
        }
    }.show()
}
