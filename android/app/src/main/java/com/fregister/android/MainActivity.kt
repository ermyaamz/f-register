package com.fregister.android

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/** Small control screen: status, permissions, pairing, logs. */
class MainActivity : Activity() {

    companion object {
        val PERMS = arrayOf(
            Manifest.permission.BLUETOOTH_ADVERTISE,
            Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.READ_SMS,
            Manifest.permission.SEND_SMS,
            Manifest.permission.READ_CONTACTS,
            Manifest.permission.READ_PHONE_STATE,
            Manifest.permission.POST_NOTIFICATIONS,
        )

        fun hasAll(a: android.content.Context) =
            PERMS.all { a.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
    }

    private lateinit var status: TextView
    private lateinit var detail: TextView
    private lateinit var btnPerms: Button
    private lateinit var btnBattery: Button
    private lateinit var btnPair: Button
    private lateinit var btnForget: Button
    private lateinit var logView: TextView
    private var sasDialog: AlertDialog? = null
    private var sasFor: Link? = null

    private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(56), dp(20), dp(24))
        }
        root.addView(TextView(this).apply {
            text = "F register"
            textSize = 32f
            typeface = Typeface.DEFAULT_BOLD
        })

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(16), dp(18), dp(16))
            background = GradientDrawable().apply {
                cornerRadius = dp(22).toFloat()
                setColor(Color.argb(28, 128, 128, 128))
            }
        }
        status = TextView(this).apply { textSize = 20f; typeface = Typeface.DEFAULT_BOLD }
        detail = TextView(this).apply { textSize = 14f; alpha = 0.7f; setPadding(0, dp(4), 0, 0) }
        card.addView(status)
        card.addView(detail)
        root.addView(card, lp(top = 20))

        btnPerms = button("Grant permissions") { requestPermissions(PERMS, 1) }
        btnBattery = button("Allow running in background") {
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
        }
        btnPair = button("Pair iPhone") { BridgeService.instance?.enablePairing() }
        btnForget = button("Forget iPhone") {
            AlertDialog.Builder(this)
                .setTitle("Forget iPhone?")
                .setMessage("You will need to pair again.")
                .setPositiveButton("Forget") { _, _ -> BridgeService.instance?.forget() }
                .setNegativeButton("Cancel", null)
                .show()
        }
        listOf(btnPerms, btnBattery, btnPair, btnForget).forEach { root.addView(it, lp(top = 12)) }

        val logHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        logHeader.addView(TextView(this).apply { text = "Log"; textSize = 18f; typeface = Typeface.DEFAULT_BOLD },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        logHeader.addView(Button(this, null, android.R.attr.borderlessButtonStyle).apply {
            text = "Copy"
            setOnClickListener {
                getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("F register log", L.dump()))
                Toast.makeText(this@MainActivity, "Log copied", Toast.LENGTH_SHORT).show()
            }
        })
        root.addView(logHeader, lp(top = 24))
        logView = TextView(this).apply {
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
        }
        root.addView(logView)

        setContentView(ScrollView(this).apply { addView(root) })
    }

    private fun lp(top: Int) = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
    ).apply { topMargin = dp(top) }

    private fun button(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        setOnClickListener { onClick() }
    }

    override fun onResume() {
        super.onResume()
        BridgeService.ui = { runOnUiThread { refresh() } }
        L.listener = { runOnUiThread { logView.text = L.dump().lines().takeLast(120).joinToString("\n") } }
        if (hasAll(this) && BridgeService.instance == null) BridgeService.start(this)
        refresh()
        logView.text = L.dump().lines().takeLast(120).joinToString("\n")
    }

    override fun onPause() {
        BridgeService.ui = null
        L.listener = null
        super.onPause()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (hasAll(this)) BridgeService.start(this)
        else L.w("some permissions were denied")
        refresh()
    }

    private fun refresh() {
        val svc = BridgeService.instance
        val perms = hasAll(this)
        val battery = getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)
        status.text = when {
            !perms -> "Permissions needed"
            svc == null -> "Starting…"
            else -> svc.statusLine
        }
        val paired = svc?.trust?.name
        detail.text = buildString {
            append(if (paired != null) "Paired: $paired" else "No iPhone paired yet")
            if (svc?.pairingModeOn == true) append("\nPairing mode is on (2 min). Open F register on the iPhone.")
            if (!battery) append("\nBackground running is limited. Tap the button below.")
        }
        btnPerms.visibility = if (perms) View.GONE else View.VISIBLE
        btnBattery.visibility = if (battery) View.GONE else View.VISIBLE
        btnPair.isEnabled = svc != null
        btnForget.visibility = if (paired != null) View.VISIBLE else View.GONE

        val link = svc?.pairing
        if (link != null && link !== sasFor) showSas(link)
        if (link == null && sasDialog != null) {
            sasDialog?.dismiss()
            sasDialog = null
            sasFor = null
        }
    }

    private fun showSas(link: Link) {
        sasDialog?.dismiss()
        sasFor = link
        val code = link.sas ?: return
        val big = TextView(this).apply {
            text = code.chunked(3).joinToString(" ")
            textSize = 40f
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(0, dp(16), 0, dp(8))
        }
        sasDialog = AlertDialog.Builder(this)
            .setTitle("Pair with ${link.peerName}?")
            .setMessage("Check that the iPhone shows the same code.")
            .setView(big)
            .setCancelable(false)
            .setPositiveButton("Confirm") { _, _ -> BridgeService.instance?.confirmPairing(true) }
            .setNegativeButton("Cancel") { _, _ -> BridgeService.instance?.confirmPairing(false) }
            .show()
    }
}
