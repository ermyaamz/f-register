package app.tether.client.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.view.View
import app.tether.client.ClientApp
import app.tether.client.R
import app.tether.client.model.TextSim

private const val PREFS = "texts"
private const val KEY = "textSim"

/** Link › Messages › SIM for texts (#97), kept on this phone: null is the Android phone's default. */
internal var ClientApp.textSim: Int?
    get() = TextSim.setting(getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null))
    set(v) { getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, v?.toString() ?: TextSim.PHONE_DEFAULT).apply(); changed() }

/** The Link tab's Messages card with the setting; null with one SIM (nothing to choose). */
internal fun Activity.textSimCard(): View? {
    val sims = app.state.sims
    if (sims.size < 2) return null
    val choices = listOf<Int?>(null) + sims.map { it.sub }
    fun word(sub: Int?): String = sims.firstOrNull { it.sub == sub }?.let { simLabel(it) } ?: getString(R.string.call_sim_default)
    // A SIM no longer in the Android phone shows (and is used) as the phone's default; it stays stored.
    val current = app.textSim?.takeIf { s -> sims.any { it.sub == s } }
    return card().apply {
        addView(label(upper(getString(R.string.tab_messages)), R.color.accent, 12f, bold = true))
        addView(row(
            label(getString(R.string.text_sim), size = 16f).weight(),
            button(word(current), Look.TONAL, iconId = R.drawable.ic_chat) {
                AlertDialog.Builder(this@textSimCard).setTitle(R.string.text_sim)
                    .setSingleChoiceItems(choices.map(::word).toTypedArray(), choices.indexOf(current)) { d, w -> app.textSim = choices[w]; d.dismiss() }
                    .setNegativeButton(android.R.string.cancel, null).show()
            }.apply { contentDescription = getString(R.string.text_sim) + ", " + word(current) },
        ).apply { setPadding(0, dp(8), 0, dp(4)) })
        addView(label(getString(R.string.text_sim_help), R.color.muted, 12f))
    }
}
