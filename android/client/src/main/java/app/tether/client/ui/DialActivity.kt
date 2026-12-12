package app.tether.client.ui

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import app.tether.client.model.CallSimDecision
import app.tether.client.model.telNumber

/**
 * tel: links and dial requests from other apps (ACTION_DIAL, ACTION_VIEW, ACTION_CALL): the number goes to the keypad,
 * or, for ACTION_CALL while linked, is called right away through the Android phone on the SIM Link › SIM for calls
 * picks ("Ask every time": the keypad, which has a button per SIM).
 */
class DialActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val number = telNumber(intent?.data?.schemeSpecificPart)
        val sim = app.state.callSim(app.callSim, rememberedFor = null) as? CallSimDecision.Dial
        if (intent?.action == Intent.ACTION_CALL && number.isNotEmpty() && app.link.isConnected && sim != null) app.dial(number, sim.sub)
        else startActivity(Intent(this, MainActivity::class.java).putExtra(MainActivity.EXTRA_NUMBER, number)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        finish()
    }
}
