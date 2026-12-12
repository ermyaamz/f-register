package app.tether.client.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.view.View
import android.widget.LinearLayout
import app.tether.client.ClientApp
import app.tether.client.R
import app.tether.client.model.CallSimDecision
import app.tether.client.model.CallSimSetting
import app.tether.client.model.Sim

private const val PREFS = "calls"
private const val KEY = "callSim"

/** Link › Calls › SIM for calls (#81), kept on this phone. */
internal var ClientApp.callSim: CallSimSetting
    get() = CallSimSetting.of(getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null))
    set(v) { getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, v.stored).apply(); changed() }

/** A SIM as the setting and the question name it: "SIM 1 · Personal". */
internal fun Context.simLabel(sim: Sim): String =
    if (sim.name.isEmpty()) getString(R.string.sim_n, sim.slot + 1) else getString(R.string.sim_n_name, sim.slot + 1, sim.name)

/**
 * A call started where no SIM was chosen (Contacts, Messages, a conversation): SIM for calls decides, "Ask every
 * time" asks first. [rememberedFor]: the number whose conversation SIM counts.
 */
internal fun Activity.callChoosingSim(number: String, rememberedFor: String? = null) {
    when (val d = app.state.callSim(app.callSim, rememberedFor)) {
        is CallSimDecision.Dial -> app.dial(number, d.sub)
        CallSimDecision.Ask -> askSim(number)
    }
}

/** "Ask every time": the SIMs by name, the call starts on the one tapped. */
internal fun Activity.askSim(number: String) {
    val sims = app.state.sims
    AlertDialog.Builder(this).setTitle(getString(R.string.call_number, app.displayName(number)))
        .setItems(sims.map { simLabel(it) }.toTypedArray()) { _, w -> app.dial(number, sims[w].sub) }
        .setNegativeButton(android.R.string.cancel, null).show()
}

/** The setting's row for the Link tab's Calls card; null with one SIM (nothing to choose). */
internal fun Activity.callSimRow(): View? {
    val sims = app.state.sims
    if (sims.size < 2) return null
    val subs = sims.map { it.sub }
    val choices = listOf<CallSimSetting>(CallSimSetting.PhoneDefault) + sims.map { CallSimSetting.Sim(it.sub) } + CallSimSetting.Ask
    fun word(s: CallSimSetting): String = when (s) {
        CallSimSetting.PhoneDefault -> getString(R.string.call_sim_default)
        CallSimSetting.Ask -> getString(R.string.call_sim_ask)
        is CallSimSetting.Sim -> sims.firstOrNull { it.sub == s.sub }?.let { simLabel(it) } ?: getString(R.string.call_sim_default)
    }
    // A SIM no longer in the Android phone shows (and dials) as the phone's default; it stays stored.
    val current = app.callSim.effective(subs)
    return LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(0, dp(8), 0, dp(4))
        addView(row(
            label(getString(R.string.call_sim), size = 16f).weight(),
            button(word(current), Look.TONAL, iconId = R.drawable.ic_call) {
                AlertDialog.Builder(this@callSimRow).setTitle(R.string.call_sim)
                    .setSingleChoiceItems(choices.map(::word).toTypedArray(), choices.indexOf(current)) { d, w -> app.callSim = choices[w]; d.dismiss() }
                    .setNegativeButton(android.R.string.cancel, null).show()
            }.apply { contentDescription = getString(R.string.call_sim) + ", " + word(current) },
        ))
        addView(label(getString(R.string.call_sim_help), R.color.muted, 12f))
    }
}
