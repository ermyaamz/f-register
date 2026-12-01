package com.fregister.android

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Start the bridge after reboot or app update. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        if (MainActivity.hasAll(ctx)) {
            try {
                BridgeService.start(ctx)
            } catch (e: Exception) {
                L.e("boot start", e)
            }
        }
    }
}
