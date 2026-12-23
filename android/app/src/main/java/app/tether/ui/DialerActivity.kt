package app.tether.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.CallLog
import android.telecom.TelecomManager
import android.telephony.TelephonyManager
import android.text.format.DateUtils
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import app.tether.R
import app.tether.TetherApp
import app.tether.core.CallEntry
import app.tether.data.Ussd
import app.tether.data.UssdCode
import app.tether.telecom.CallRegistry
import app.tether.telecom.CallScreen
import org.json.JSONObject

/**
 * The Android phone's own dial pad and recent calls (ACTION_DIAL, tel: links, the call log view, the missed-call
 * notification), for when no client is near: a key pad, one Call button per SIM, carrier codes with their answer shown
 * here, dialer secret codes, voicemail on a long press of 1. Until 1.3.0 it was a bare number field.
 */
class DialerActivity : Activity() {
    private lateinit var app: TetherApp
    private lateinit var number: EditText
    private lateinit var recents: LinearLayout
    private val main = Handler(Looper.getMainLooper())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        app = application as TetherApp
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(24), dp(16), dp(Tabs.SPACE)); gravity = Gravity.CENTER_HORIZONTAL
        }
        number = EditText(this).apply {
            hint = getString(R.string.dialer_hint); textSize = 34f; gravity = Gravity.CENTER; setTextColor(getColor(R.color.text))
            setHintTextColor(getColor(R.color.icon_gray)); inputType = android.text.InputType.TYPE_CLASS_PHONE
            textDirection = View.TEXT_DIRECTION_LTR; showSoftInputOnFocus = false; background = null; maxLines = 1
        }
        root.addView(number, LinearLayout.LayoutParams(-1, dp(72)).apply { bottomMargin = dp(8) })
        for (line in listOf("123", "456", "789", "*0#")) {
            // The digits keep their places in a right-to-left language too, as on any phone.
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER; layoutDirection = View.LAYOUT_DIRECTION_LTR }
            for (d in line) row.addView(key(d) { type(d.toString()) }.apply {
                when (d) {
                    '0' -> setOnLongClickListener { type("+"); true }
                    '1' -> setOnLongClickListener { voicemail(); true }
                }
            })
            root.addView(row)
        }
        val sims = runCatching { app.sims.sims() }.getOrDefault(emptyList())
        val calls = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER; setPadding(0, dp(10), 0, dp(8)) }
        // One Call button per SIM on a dual-SIM phone (never Android's "ask every time"), one plain button otherwise,
        // in the middle: the space before it is as wide as Delete after it.
        if (sims.size > 1) for (s in sims) calls.addView(callButton(getString(R.string.dial_on_sim, s.optString("name"))) { place(s.optInt("sub")) })
        else {
            calls.addView(View(this), LinearLayout.LayoutParams(dp(56), 1))
            calls.addView(callButton(getString(R.string.dial)) { place(sims.firstOrNull()?.optInt("sub")) })
        }
        calls.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_ui_backspace); imageTintList = ColorStateList.valueOf(getColor(R.color.muted))
            contentDescription = getString(R.string.dial_delete); setPadding(dp(15), dp(15), dp(15), dp(15))
            setOnClickListener { erase() }
            setOnLongClickListener { number.setText(""); true }
        }, LinearLayout.LayoutParams(dp(56), dp(56)))
        root.addView(calls, LinearLayout.LayoutParams(-1, -2))
        root.addView(TextView(this).apply {
            text = getString(R.string.dialer_recents); textSize = 22f; setTypeface(typeface, Typeface.BOLD)
            setTextColor(getColor(R.color.text)); setPadding(dp(4), dp(20), dp(4), dp(8))
            layoutParams = LinearLayout.LayoutParams(-1, -2); textAlignment = View.TEXT_ALIGNMENT_VIEW_START
        })
        recents = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(0, dp(4), 0, dp(4)); clipToOutline = true
            background = GradientDrawable().apply { setColor(getColor(R.color.surface)); cornerRadius = dp(22).toFloat() }
            layoutParams = LinearLayout.LayoutParams(-1, -2)
        }
        root.addView(recents)
        val scroll = ScrollView(this).apply { addView(root); isVerticalScrollBarEnabled = false }
        setContentView(Tabs.page(this, scroll).apply { addView(Tabs.bar(this@DialerActivity, Tabs.Tab.KEYPAD) { scroll.smoothScrollTo(0, 0) }) })
        fill(intent)
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        fill(intent)
    }

    private fun fill(i: android.content.Intent?) {
        val n = i?.data?.takeIf { it.scheme == "tel" }?.schemeSpecificPart ?: return
        number.setText(n); number.setSelection(number.text.length)
    }

    @SuppressLint("MissingPermission")   // MODIFY_PHONE_STATE or the default phone app: Tether is the latter
    override fun onResume() {
        super.onResume()
        loadRecents()
        // Seen here: Android marks the missed calls read and takes their notification back (MissedCalls).
        runCatching { getSystemService(TelecomManager::class.java).cancelMissedCallsNotification() }
    }

    private fun type(s: String) {
        val at = number.selectionStart.takeIf { it >= 0 } ?: number.text.length
        number.text.insert(at, s)
    }

    private fun erase() {
        val at = number.selectionStart.let { if (it < 0) number.text.length else it }
        if (at > 0) number.text.delete(at - 1, at)
    }

    private fun place(sub: Int?) {
        val n = number.text.toString().trim()
        if (n.isEmpty()) return
        // *#*#…#*#*: the code goes to the app that registered it, as the phone's own dialer would send it.
        CallScreen.secretCode(n)?.let { code ->
            runCatching { getSystemService(TelephonyManager::class.java).sendDialerSpecialCode(code) }
                .onFailure { Toast.makeText(this, getString(R.string.dial_failed, it.javaClass.simpleName), Toast.LENGTH_LONG).show() }
            number.setText(""); return
        }
        // A carrier code (*123#): sent as a USSD request so its answer shows here, whatever this phone's telephony does
        // with codes dialed as calls.
        if (UssdCode.valid(n)) { ussd(n, sub); return }
        val err = CallRegistry.dial(this, n, sub)
        if (err != null) Toast.makeText(this, getString(R.string.dial_failed, err), Toast.LENGTH_LONG).show() else number.setText("")
    }

    private fun ussd(code: String, sub: Int?) {
        val dialog = AlertDialog.Builder(this).setTitle(code).setMessage(R.string.ussd_waiting)
            .setPositiveButton(android.R.string.ok, null).show()
        Thread {
            val r: JSONObject = Ussd(this).send(code, sub)
            main.post {
                if (isFinishing) return@post
                dialog.setMessage(if (r.optBoolean("ok")) r.optString("text") else getString(R.string.ussd_failed) + "\n" + r.optString("err"))
            }
        }.start()
        number.setText("")
    }

    @SuppressLint("MissingPermission")
    private fun voicemail() {
        val extras = Bundle()
        app.sims.accountFor(null)?.let { extras.putParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, it) }
        runCatching { getSystemService(TelecomManager::class.java).placeCall(Uri.fromParts("voicemail", "", null), extras) }
            .onFailure { Toast.makeText(this, getString(R.string.dial_failed, it.message ?: it.javaClass.simpleName), Toast.LENGTH_LONG).show() }
    }

    private fun loadRecents() {
        Thread {
            val list = runCatching { app.callLog.since(0, 40).reversed() }.getOrDefault(emptyList())
            val names = list.map { it.name ?: it.num.takeIf { n -> n.isNotEmpty() }?.let(app.contacts::nameFor) }
            main.post { if (!isFinishing) showRecents(list, names) }
        }.start()
    }

    private fun showRecents(list: List<CallEntry>, names: List<String?>) {
        recents.removeAllViews()
        if (list.isEmpty()) {
            recents.addView(text(getString(R.string.dialer_recents_empty), R.color.muted, 15f).apply { setPadding(dp(16), dp(12), dp(16), dp(12)) })
            return
        }
        for ((i, e) in list.withIndex()) {
            val missed = e.type == CallLog.Calls.MISSED_TYPE
            if (i > 0) recents.addView(View(this).apply { setBackgroundColor(getColor(R.color.hairline)) },
                LinearLayout.LayoutParams(-1, maxOf(1, dp(1) / 2)).apply { marginStart = dp(16) })
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(9), dp(16), dp(9)); isClickable = true
                background = pressed()
                // A tap puts the number in the field; Call (on the SIM chosen) places it.
                setOnClickListener { number.setText(e.num); number.setSelection(number.text.length) }
            }
            row.addView(text(names[i] ?: e.num.ifEmpty { getString(R.string.unknown_caller) }, if (missed) R.color.bad else R.color.text, 17f))
            val kind = getString(when (e.type) {
                CallLog.Calls.MISSED_TYPE -> R.string.call_type_missed
                CallLog.Calls.OUTGOING_TYPE -> R.string.call_type_out
                CallLog.Calls.REJECTED_TYPE -> R.string.call_type_rejected
                CallLog.Calls.BLOCKED_TYPE -> R.string.call_type_blocked
                else -> R.string.call_type_in
            })
            val sim = simName(e.sub)
            row.addView(text(listOfNotNull(kind, sim, DateUtils.getRelativeTimeSpanString(e.date).toString()).joinToString(" · "), R.color.muted, 13f))
            recents.addView(row)
        }
    }

    private val simNames by lazy {
        runCatching { app.sims.sims() }.getOrDefault(emptyList()).takeIf { it.size > 1 }
            ?.associate { it.optInt("sub") to it.optString("name") } ?: emptyMap()
    }
    private fun simName(sub: Int?): String? = sub?.let { simNames[it] }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun text(t: String, colorId: Int, size: Float) = TextView(this).apply {
        text = t; textSize = size; setTextColor(getColor(colorId)); textAlignment = View.TEXT_ALIGNMENT_VIEW_START
    }

    /** What a view shows under a finger: Android's own ripple. */
    private fun pressed() = obtainStyledAttributes(intArrayOf(android.R.attr.selectableItemBackground)).let { a -> a.getDrawable(0).also { a.recycle() } }

    /** A round key, as on the iPhone: the digit with its letters under it. */
    private fun key(d: Char, onClick: () -> Unit) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
        background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(getColor(R.color.key)) }
        clipToOutline = true; foreground = pressed()
        layoutParams = LinearLayout.LayoutParams(dp(78), dp(78)).apply { setMargins(dp(12), dp(7), dp(12), dp(7)) }
        addView(TextView(this@DialerActivity).apply {
            text = d.toString(); textSize = 34f; setTextColor(getColor(R.color.text)); gravity = Gravity.CENTER; includeFontPadding = false
        })
        LETTERS[d]?.let { l ->
            addView(TextView(this@DialerActivity).apply {
                text = l; textSize = 10f; letterSpacing = 0.18f; setTextColor(getColor(R.color.text)); gravity = Gravity.CENTER; includeFontPadding = false
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL); setPadding(dp(2), dp(1), 0, 0)
            })
        }
        setOnClickListener { performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP); onClick() }
    }

    private fun callButton(t: String, onClick: () -> Unit) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER
        background = GradientDrawable().apply { cornerRadius = dp(32).toFloat(); setColor(getColor(R.color.ok)) }
        clipToOutline = true; foreground = pressed(); setPadding(dp(12), 0, dp(12), 0)
        layoutParams = LinearLayout.LayoutParams(0, dp(64), 1f).apply { setMargins(dp(5), 0, dp(5), 0) }
        addView(ImageView(this@DialerActivity).apply {
            setImageResource(R.drawable.ic_ui_call); imageTintList = ColorStateList.valueOf(getColor(R.color.text))
        }, LinearLayout.LayoutParams(dp(24), dp(24)).apply { marginEnd = dp(8) })
        addView(TextView(this@DialerActivity).apply {
            text = t; textSize = 17f; setTextColor(getColor(R.color.text)); maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        })
        setOnClickListener { onClick() }
    }

    private companion object {
        val LETTERS = mapOf('2' to "ABC", '3' to "DEF", '4' to "GHI", '5' to "JKL", '6' to "MNO", '7' to "PQRS", '8' to "TUV", '9' to "WXYZ", '0' to "+")
    }
}
