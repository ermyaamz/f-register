package com.fregister.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.database.ContentObserver
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.provider.Telephony
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/** Foreground service: keeps BLE up, runs the protocol, watches the SMS inbox. */
class BridgeService : Service(), BlePeripheral.Callback, Link.Host {

    companion object {
        private const val CH_STATUS = "status"
        private const val CH_PAIR = "pair"
        private const val NOTIF_STATUS = 1
        private const val NOTIF_PAIR = 2
        const val ACTION_PAIR_OK = "com.fregister.android.PAIR_OK"
        const val ACTION_PAIR_NO = "com.fregister.android.PAIR_NO"

        @Volatile
        var instance: BridgeService? = null
            private set

        @Volatile
        var ui: (() -> Unit)? = null

        fun start(ctx: Context) {
            ctx.startForegroundService(Intent(ctx, BridgeService::class.java))
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val links = ConcurrentHashMap<String, Link>()
    private val devices = ConcurrentHashMap<String, BluetoothDevice>()

    lateinit var trust: Trust
        private set
    private lateinit var ident: Crypto.Identity
    private lateinit var ble: BlePeripheral
    private lateinit var sms: SmsRepo

    @Volatile
    var active: Link? = null
        private set

    @Volatile
    var bleState = "Starting…"
        private set

    @Volatile
    private var pairUntil = 0L

    /** Link waiting for the user to confirm the 6-digit code. */
    @Volatile
    var pairing: Link? = null
        private set

    private var lastPushedId = 0L // worker thread only
    private lateinit var deviceName: String

    // ---------- lifecycle ----------

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CH_STATUS, "Connection", NotificationManager.IMPORTANCE_LOW))
        nm.createNotificationChannel(NotificationChannel(CH_PAIR, "Pairing", NotificationManager.IMPORTANCE_HIGH))
        try {
            startForeground(NOTIF_STATUS, statusNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } catch (e: Exception) {
            L.e("startForeground failed (permissions?)", e)
            stopSelf()
            return
        }
        instance = this
        deviceName = Settings.Global.getString(contentResolver, "device_name") ?: Build.MODEL
        trust = Trust(this)
        ident = Crypto.identity(this)
        sms = SmsRepo(this)
        sms.register()
        ble = BlePeripheral(this, this)
        ble.start()
        registerReceiver(btReceiver, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED))
        contentResolver.registerContentObserver(Telephony.Sms.CONTENT_URI, true, smsObserver)
        L.i("service started")
        notifyUi()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_PAIR_OK -> confirmPairing(true)
            ACTION_PAIR_NO -> confirmPairing(false)
        }
        return START_STICKY
    }

    override fun onDestroy() {
        if (instance === this) {
            instance = null
            try { unregisterReceiver(btReceiver) } catch (_: Exception) {}
            contentResolver.unregisterContentObserver(smsObserver)
            sms.unregister()
            ble.stop()
            worker.shutdown()
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    // ---------- UI-facing ----------

    val statusLine: String
        get() {
            val a = active
            return when {
                a != null && a.state == Link.State.SESSION -> "Connected to ${a.peerName}"
                pairing != null -> "Pairing…"
                else -> bleState
            }
        }

    val pairingModeOn: Boolean get() = System.currentTimeMillis() < pairUntil

    fun enablePairing() {
        pairUntil = System.currentTimeMillis() + 120_000
        L.i("pairing mode on for 2 minutes")
        main.postDelayed({ notifyUi() }, 120_500)
        notifyUi()
    }

    fun forget() {
        trust.clear()
        active?.let { closeLink(it, "forgotten") }
        L.i("iPhone forgotten")
        notifyUi()
    }

    fun confirmPairing(ok: Boolean) {
        val l = pairing ?: return
        pairing = null
        getSystemService(NotificationManager::class.java).cancel(NOTIF_PAIR)
        l.userConfirm(ok)
        notifyUi()
    }

    private fun notifyUi() {
        main.post {
            if (instance === this) {
                getSystemService(NotificationManager::class.java).notify(NOTIF_STATUS, statusNotification())
            }
            ui?.invoke()
        }
    }

    private fun statusNotification(): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val text = if (::trust.isInitialized) statusLine else "Starting…"
        return Notification.Builder(this, CH_STATUS)
            .setSmallIcon(R.drawable.ic_fg)
            .setContentTitle("F register")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(open)
            .build()
    }

    private fun pairNotification(code: String, name: String) {
        fun svc(action: String, req: Int) = PendingIntent.getService(
            this, req, Intent(this, BridgeService::class.java).setAction(action), PendingIntent.FLAG_IMMUTABLE
        )
        val open = PendingIntent.getActivity(
            this, 1, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val n = Notification.Builder(this, CH_PAIR)
            .setSmallIcon(R.drawable.ic_fg)
            .setContentTitle("Pair with $name?")
            .setContentText("Code $code — check it matches on the iPhone")
            .setContentIntent(open)
            .setAutoCancel(true)
            .addAction(Notification.Action.Builder(null, "Confirm", svc(ACTION_PAIR_OK, 10)).build())
            .addAction(Notification.Action.Builder(null, "Cancel", svc(ACTION_PAIR_NO, 11)).build())
            .build()
        getSystemService(NotificationManager::class.java).notify(NOTIF_PAIR, n)
    }

    // ---------- BLE callbacks ----------

    override fun onBleState(text: String) {
        bleState = text
        notifyUi()
    }

    override fun onRecord(dev: BluetoothDevice, rec: ByteArray) {
        devices[dev.address] = dev
        var link = links[dev.address]
        // A new hello on an existing connection (iPhone app relaunched) starts a fresh link.
        if (link != null && link.state != Link.State.HELLO && isHello(rec)) {
            link.markClosed()
            links.remove(dev.address)
            if (pairing === link) {
                pairing = null
                getSystemService(NotificationManager::class.java).cancel(NOTIF_PAIR)
            }
            if (active === link) active = null
            link = null
        }
        if (link == null) {
            link = Link(dev.address, ident, trust, deviceName, { ble.send(dev, it) }, this)
            links[dev.address] = link
        }
        link.onRecord(rec)
    }

    private fun isHello(rec: ByteArray): Boolean {
        if (rec.isEmpty() || rec[0].toInt() != 1) return false
        return try {
            JSONObject(String(rec, 1, rec.size - 1, Charsets.UTF_8)).optString("t") == "hello"
        } catch (e: Exception) {
            false
        }
    }

    override fun onDisconnected(dev: BluetoothDevice) {
        val l = links.remove(dev.address) ?: return
        devices.remove(dev.address)
        l.markClosed()
        if (pairing === l) {
            pairing = null
            getSystemService(NotificationManager::class.java).cancel(NOTIF_PAIR)
        }
        if (active === l) {
            active = null
            L.i("iPhone disconnected")
        }
        notifyUi()
    }

    private fun closeLink(l: Link, reason: String) {
        l.markClosed()
        links.remove(l.id)
        if (active === l) active = null
        devices[l.id]?.let { ble.disconnect(it) }
        L.i("closing link: $reason")
    }

    // ---------- Link.Host ----------

    override fun pairingAllowed() = pairingModeOn || !trust.hasAny

    override fun showSas(link: Link, code: String) {
        pairing = link
        pairNotification(code, link.peerName)
        notifyUi()
        main.postDelayed({
            if (pairing === link) {
                L.w("pairing timed out")
                confirmPairing(false)
            }
        }, 90_000)
    }

    override fun onSession(link: Link, newlyPaired: Boolean) {
        val old = active
        if (old != null && old !== link) closeLink(old, "replaced by a newer connection")
        active = link
        if (newlyPaired) pairUntil = 0
        notifyUi()
    }

    override fun onMessage(link: Link, msg: JSONObject) {
        worker.execute {
            try {
                handle(link, msg)
            } catch (e: Exception) {
                L.e("handling ${msg.optString("t")}", e)
            }
        }
    }

    override fun onClosed(link: Link, reason: String) {
        if (pairing === link) {
            pairing = null
            getSystemService(NotificationManager::class.java).cancel(NOTIF_PAIR)
        }
        // let the reject / last message leave before dropping the connection
        main.postDelayed({ closeLink(link, reason); notifyUi() }, 600)
    }

    // ---------- requests from the iPhone (worker thread) ----------

    private fun handle(link: Link, m: JSONObject) {
        when (m.optString("t")) {
            "sync" -> {
                link.send(statusJson())
                val (threads, maxId) = sms.threads(400)
                link.send(JSONObject().put("t", "threads").put("items", threads).put("max_id", maxId))
                val since = m.optLong("since", 0)
                if (since in 1 until maxId) {
                    val items = sms.since(since, 300)
                    if (items.length() > 0) link.send(JSONObject().put("t", "sms_batch").put("items", items))
                }
                if (maxId > lastPushedId) lastPushedId = maxId
                L.i("sync: ${threads.length()} threads")
            }

            "thread" -> {
                val tid = m.getLong("tid")
                val before = m.optLong("before", 0)
                val (items, more) = sms.thread(tid, before, m.optInt("limit", 60).coerceIn(1, 300))
                link.send(
                    JSONObject().put("t", "thread").put("tid", tid).put("before", before)
                        .put("items", items).put("more", more)
                )
            }

            "contacts" -> {
                sms.clearNameCache()
                val items = sms.contacts()
                link.send(JSONObject().put("t", "contacts").put("items", items))
                L.i("contacts: ${items.length()}")
            }

            "send_sms" -> {
                val req = m.getString("req")
                val to = m.getString("to")
                val body = m.getString("body")
                sms.send(to, body, m.optInt("sim", -1)) { ok, err ->
                    val r = JSONObject().put("t", "send_result").put("req", req).put("ok", ok)
                    if (err != null) r.put("error", err)
                    link.send(r)
                    if (!ok) L.w("SMS to ${SmsRepo.mask(to)} failed: $err")
                }
            }

            "status" -> link.send(statusJson())
            "ping" -> link.send(JSONObject().put("t", "pong").put("ts", m.opt("ts")))
            else -> L.w("unknown request ${m.optString("t")}")
        }
    }

    private fun statusJson(): JSONObject {
        val bm = getSystemService(BatteryManager::class.java)
        return JSONObject().put("t", "status")
            .put("device", deviceName)
            .put("model", Build.MODEL)
            .put("battery", bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY))
            .put("charging", bm.isCharging)
            .put("sims", sms.sims())
    }

    /** New rows in the SMS provider -> push them. */
    private fun pushNew() {
        val l = active ?: return
        if (l.state != Link.State.SESSION || lastPushedId == 0L) return
        val items = sms.since(lastPushedId, 100)
        for (i in 0 until items.length()) {
            val it = items.getJSONObject(i)
            l.send(JSONObject().put("t", "sms").put("item", it))
            lastPushedId = maxOf(lastPushedId, it.getLong("id"))
        }
        if (items.length() > 0) L.i("pushed ${items.length()} new SMS")
    }

    private val pushRunnable = Runnable {
        worker.execute {
            try { pushNew() } catch (e: Exception) { L.e("push", e) }
        }
    }

    private val smsObserver = object : ContentObserver(main) {
        override fun onChange(selfChange: Boolean, uri: Uri?) {
            main.removeCallbacks(pushRunnable)
            main.postDelayed(pushRunnable, 350)
        }
    }

    private val btReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            when (i.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1)) {
                BluetoothAdapter.STATE_ON -> {
                    L.i("Bluetooth on")
                    ble.restart()
                }
                BluetoothAdapter.STATE_TURNING_OFF -> {
                    L.i("Bluetooth turning off")
                    ble.stop()
                    onBleState("Bluetooth is off")
                }
            }
        }
    }
}
