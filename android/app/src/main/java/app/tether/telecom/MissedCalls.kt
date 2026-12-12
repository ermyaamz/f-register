package app.tether.telecom

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.telecom.TelecomManager
import android.util.Log
import app.tether.R
import app.tether.TetherApp
import app.tether.ui.DialerActivity

/**
 * The missed-call notification on the Android phone itself. Telecom leaves it to the default phone app (it sends
 * ACTION_SHOW_MISSED_CALLS_NOTIFICATION with the count, after every missed call, after reading the call log at boot,
 * and with 0 once they were seen); until 1.3.0 Tether did not take it, so what the phone showed depended on its maker.
 */
object MissedCalls {
    const val NOTIF_ID = 21
    /** TelecomManager's EXTRA_CALL_BACK_INTENT / EXTRA_CLEAR_MISSED_CALLS_INTENT (system API names, public values). */
    const val EXTRA_CALL_BACK = "android.telecom.extra.CALL_BACK_INTENT"
    const val EXTRA_CLEAR = "android.telecom.extra.CLEAR_MISSED_CALLS_INTENT"

    /** What to show for [count] missed calls: null to take the notification back. [num] is Telecom's (only for one call). */
    data class Plan(val count: Int, val num: String?, val callBack: Boolean)

    fun plan(count: Int, num: String?, hasCallBack: Boolean): Plan? {
        if (count <= 0) return null
        // A withheld or unknown number comes as empty or as a negative presentation code ("-1", "-2"): nothing to call.
        val n = num?.trim()?.takeIf { count == 1 && it.isNotEmpty() && !it.startsWith("-") }
        return Plan(count, n, hasCallBack && n != null)
    }

    fun show(ctx: Context, plan: Plan?, name: String?, callBack: PendingIntent?, clear: PendingIntent?) {
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
        if (plan == null) { nm.cancel(NOTIF_ID); return }
        val open = PendingIntent.getActivity(ctx, NOTIF_ID, Intent(ctx, DialerActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP), PendingIntent.FLAG_IMMUTABLE)
        val title = if (plan.count == 1) ctx.getString(R.string.missed_one)
            else ctx.resources.getQuantityString(R.plurals.missed_many, plan.count, plan.count)
        val text = if (plan.count == 1) name ?: plan.num ?: ctx.getString(R.string.unknown_caller) else ctx.getString(R.string.missed_many_text)
        val b = Notification.Builder(ctx, TetherApp.CH_MISSED)
            .setSmallIcon(R.drawable.ic_tether)
            .setColor(ctx.getColor(R.color.bad))
            .setCategory(Notification.CATEGORY_MISSED_CALL)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(open)
            .setAutoCancel(true)
        clear?.let { b.setDeleteIntent(it) }
        // Telecom's own call-back intent dials at once; without one the dial pad opens with the number in it.
        if (plan.num != null) {
            val back = callBack.takeIf { plan.callBack } ?: PendingIntent.getActivity(ctx, NOTIF_ID + 1,
                Intent(Intent.ACTION_DIAL, android.net.Uri.fromParts("tel", plan.num, null), ctx, DialerActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            b.addAction(Notification.Action.Builder(null, ctx.getString(R.string.missed_call_back), back).build())
        }
        runCatching { nm.notify(NOTIF_ID, b.build()) }.onFailure { Log.w(CallRegistry.TAG, "missed-call notification: ${it.message}") }
    }
}

/** Telecom's ACTION_SHOW_MISSED_CALLS_NOTIFICATION for the default phone app. */
class MissedCallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != TelecomManager.ACTION_SHOW_MISSED_CALLS_NOTIFICATION) return
        val count = intent.getIntExtra(TelecomManager.EXTRA_NOTIFICATION_COUNT, 0)
        val num = intent.getStringExtra(TelecomManager.EXTRA_NOTIFICATION_PHONE_NUMBER)
        @Suppress("DEPRECATION") val callBack = intent.getParcelableExtra<PendingIntent>(MissedCalls.EXTRA_CALL_BACK)
        @Suppress("DEPRECATION") val clear = intent.getParcelableExtra<PendingIntent>(MissedCalls.EXTRA_CLEAR)
        val plan = MissedCalls.plan(count, num, callBack != null)
        Log.i(CallRegistry.TAG, "missed calls: $count")
        val pending = goAsync()
        // The caller's name from the contacts (a query: off the main thread).
        Thread {
            try {
                val name = plan?.num?.let { n -> runCatching { (context.applicationContext as TetherApp).contacts.nameFor(n) }.getOrNull() }
                MissedCalls.show(context, plan, name, callBack, clear)
            } finally { pending.finish() }
        }.start()
    }
}
