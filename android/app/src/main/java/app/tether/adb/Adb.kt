package app.tether.adb

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.util.Log
import app.tether.R
import app.tether.TetherApp
import app.tether.link.LinkLog
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import io.github.muntashirakon.adb.android.AdbMdns
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.io.File
import java.math.BigInteger
import java.net.InetAddress
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.cert.Certificate
import java.security.cert.CertificateFactory
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Date
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * ADB client to the phone's own adbd over Wireless debugging (TLS, loopback/Wi-Fi), via libadb-android.
 * Our RSA key + self-signed certificate are what adbd remembers after the one-time pairing.
 */
class Adb private constructor(private val ctx: Context) : AbsAdbConnectionManager() {
    private val keyFile = File(ctx.filesDir, "adb_key.pk8")
    private val certFile = File(ctx.filesDir, "adb_cert.der")
    private val key: PrivateKey
    private val cert: Certificate

    init {
        setApi(Build.VERSION.SDK_INT)
        setTimeout(10, TimeUnit.SECONDS)
        if (!keyFile.exists() || !certFile.exists()) generate()
        key = KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(keyFile.readBytes()))
        cert = CertificateFactory.getInstance("X.509").generateCertificate(certFile.inputStream())
    }

    private fun generate() {
        val kp = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val name = X500Name("CN=F register")
        val now = System.currentTimeMillis()
        val builder = JcaX509v3CertificateBuilder(name, BigInteger.valueOf(now), Date(now - 86_400_000),
            Date(now + 20L * 365 * 86_400_000), name, kp.public)
        val signer = JcaContentSignerBuilder("SHA256withRSA").build(kp.private)
        val c = JcaX509CertificateConverter().setProvider(BouncyCastleProvider()).getCertificate(builder.build(signer))
        keyFile.writeBytes(kp.private.encoded)
        certFile.writeBytes(c.encoded)
    }

    override fun getPrivateKey() = key
    override fun getCertificate() = cert
    override fun getDeviceName() = "F register"

    /** Pairs with the 6-digit code shown in Settings › Wireless debugging › Pair device with pairing code. */
    fun pairWithCode(code: String): Boolean {
        val (host, port) = findPairingService()
            ?: throw IllegalStateException("pairing service not found; keep the pairing dialog open")
        if (!pairAt(host, port, code)) throw IllegalStateException("wrong or expired pairing code")
        return true
    }

    /** The pairing service Settings announces while "Pair device with pairing code" is open (mDNS, up to 15 s). */
    fun findPairingService(): Pair<String, Int>? = discover(AdbMdns.SERVICE_TYPE_TLS_PAIRING, 15)

    /** False when adbd refused the code (wrong, or the dialog was closed and it expired). */
    fun pairAt(host: String, port: Int, code: String): Boolean {
        Log.i(TAG, "pairing with the pairing service on port $port")
        return pair(host, port, code.trim())
    }

    @Synchronized fun ensureConnected(): Boolean {
        if (isConnected) return true
        val prefs = (ctx as? TetherApp)?.prefs
        val legacy = prefs?.getBoolean(PREF_LEGACY, false) ?: false
        val port = prefs?.getInt(PREF_LEGACY_PORT, ConnectOrder.DEFAULT_LEGACY_PORT) ?: ConnectOrder.DEFAULT_LEGACY_PORT
        val how = connectInOrder(object : AdbEndpoints {
            override fun connectTls() = connectTlsRobust(prefs)
            override fun connectLegacy(port: Int) = connectLegacyPatient(port)
        }, ConnectOrder.tlsSupported(Build.VERSION.SDK_INT), legacy, port, legacyFirst = legacy) { Log.i(TAG, it) }
        if (how == "legacy") {
            Log.i(TAG, "adb connected over TCP mode on port $port")
            prefs?.edit()?.putInt(PREF_TCP_BOOT, bootCount(ctx))?.apply()
        }
        if (how != null) pairingLost = false
        via = how
        return how != null
    }

    /** Over Wireless debugging only, even when TCP mode is on ([renewTrust]). */
    @Synchronized private fun connectTlsOnly(): Boolean {
        val ok = connectTlsRobust((ctx as? TetherApp)?.prefs)
        via = if (ok) "tls" else null
        return ok
    }

    /** How the current connection was made: "tls" (Wireless debugging), "legacy" (TCP mode), or null. */
    @Volatile var via: String? = null
        private set

    /**
     * F register: TCP mode on 127.0.0.1. Right after adbd restarts (Samsung, USB unplug) the port refuses for a moment:
     * a refused connection is tried again for about 3 s. Any other failure (no answer, key not allowed) is not retried.
     */
    private fun connectLegacyPatient(port: Int): Boolean {
        var last: Throwable? = null
        val tries = if (tcpReady(ctx)) 5 else 1   // the phone restarted since: TCP mode is off, no point in waiting
        for (i in 0 until tries) {
            try { return connect("127.0.0.1", port) } catch (t: Throwable) {
                last = t
                if (!refused(t)) throw t
            }
            if (i < tries - 1) Thread.sleep(700)
        }
        throw last ?: IllegalStateException("TCP mode did not answer")
    }

    private fun refused(t: Throwable): Boolean {
        var c: Throwable? = t
        while (c != null) { if (c is java.net.ConnectException) return true; c = c.cause }
        return false
    }

    /** Sends `tcpip:<port>`: adbd answers, then restarts listening on that port too (as `adb tcpip` does). */
    @Synchronized private fun restartInTcpMode(port: Int): String {
        openStream("tcpip:$port").use { s ->
            val input = s.openInputStream()
            val out = StringBuilder()
            val buf = ByteArray(256)
            while (out.length < 200) {
                val n = try { input.read(buf) } catch (e: Exception) { -1 }
                if (n < 0) break
                out.append(String(buf, 0, n))
            }
            return out.toString().trim()
        }
    }

    /**
     * F register: mDNS discovery of the Wireless debugging port fails on some Samsung phones ("Timed out while trying
     * to find a valid host address and port"). Order: mDNS, then the last port that worked, then a fast scan of the
     * loopback ephemeral ports. The working port is remembered.
     */
    private fun connectTlsRobust(prefs: android.content.SharedPreferences?): Boolean {
        if (!onWifi(ctx) || !wirelessOn(ctx)) return false   // nothing to look for: Wireless debugging is not running
        var refusedKey = false
        fun ok(port: Int): Boolean {
            val good = runCatching { connect("127.0.0.1", port) }.onFailure {
                if (it is io.github.muntashirakon.adb.AdbPairingRequiredException) refusedKey = true
                Log.i(TAG, "adb on port $port: ${it.javaClass.simpleName}")
            }.getOrDefault(false)
            if (good) { prefs?.edit()?.putInt(PREF_TLS_PORT, port)?.apply(); Log.i(TAG, "adb connected on port $port") }
            return good
        }
        val cached = prefs?.getInt(PREF_TLS_PORT, 0) ?: 0
        // Each port is asked first whether adbd answers there: a connect to some other app's port waits 10 s, and a few
        // of those used up the whole launch ("adb session timed out").
        if (cached > 0 && AdbProbe.isAdbTls(cached) && ok(cached)) return true
        discover(AdbMdns.SERVICE_TYPE_TLS_CONNECT, 4)?.let { (_, port) -> if ((port != cached || !refusedKey) && ok(port)) return true }
        if (!refusedKey) {
            val open = scanLoopback()
            val adbd = AdbProbe.among(open)
            Log.i(TAG, "mDNS failed; loopback scan found ${open.size} open ports, adbd on ${adbd.size}")
            if (adbd.any { ok(it) }) return true
        }
        pairingLost = refusedKey
        return false
    }

    /** Open TCP ports on 127.0.0.1 in Android's ephemeral range (adbd's TLS port is picked from it). */
    private fun scanLoopback(): List<Int> {
        val found = java.util.concurrent.ConcurrentLinkedQueue<Int>()
        val pool = java.util.concurrent.Executors.newFixedThreadPool(64)
        for (base in 32768..60999 step 64) pool.execute {
            for (port in base until minOf(base + 64, 61000)) runCatching {
                java.net.Socket().use { it.connect(java.net.InetSocketAddress("127.0.0.1", port), 40); found.add(port) }
            }
        }
        pool.shutdown(); pool.awaitTermination(30, TimeUnit.SECONDS)
        return found.sorted()
    }

    /** Runs a shell command and returns its output (stdout + stderr). */
    @Synchronized fun shell(cmd: String): String {
        if (!ensureConnected()) throw IllegalStateException("adb not connected")
        // "shell,raw:" runs without a PTY, so a backgrounded helper is not hung up when the stream closes.
        openStream("shell,raw:$cmd").use { s ->
            val input = s.openInputStream()
            val out = StringBuilder()
            val buf = ByteArray(4096)
            while (true) {
                val n = try { input.read(buf) } catch (e: Exception) { -1 }
                if (n < 0) break
                out.append(String(buf, 0, n))
            }
            return out.toString()
        }
    }

    private fun discover(type: String, timeoutSec: Long): Pair<String, Int>? {
        var found: Pair<String, Int>? = null
        val latch = CountDownLatch(1)
        val mdns = AdbMdns(ctx, type) { addr: InetAddress?, port: Int ->
            if (addr != null && port > 0) { found = (addr.hostAddress ?: "127.0.0.1") to port; latch.countDown() }
        }
        mdns.start()
        latch.await(timeoutSec, TimeUnit.SECONDS)
        mdns.stop()
        return found
    }

    companion object {
        const val TAG = "Tether"
        /** Opt-in legacy TCP adb (`adb tcpip`): the setting and its port (default 5555). */
        const val PREF_LEGACY = "adb_legacy"
        const val PREF_LEGACY_PORT = "adb_legacy_port"
        /** F register: the user turned TCP mode off; it is then not turned on again by itself ([turnOnTcpMode]). */
        const val PREF_AUTO_TCP_OFF = "adb_auto_tcp_off"
        @Volatile private var tcpTriedAt = 0L

        /**
         * F register: Samsung restarts adbd when the USB cable is pulled and the helper dies with it; without Wi-Fi it
         * could not start again (no Wireless debugging), so calls had no audio until Wi-Fi came back. While connected over
         * Wireless debugging, this turns adbd's TCP mode on (as `adb tcpip 5555` does): after that the helper starts over
         * 127.0.0.1 with no Wi-Fi, until the phone restarts (then the next Wi-Fi connection turns it on again).
         * Restarts adbd, so call it only while the helper is not running. True when adbd was asked to switch.
         */
        fun turnOnTcpMode(ctx: Context): Boolean {
            val app = ctx.applicationContext as? TetherApp ?: return false
            if (!ConnectOrder.tlsSupported(Build.VERSION.SDK_INT) || app.prefs.getBoolean(PREF_AUTO_TCP_OFF, false)) return false
            val a = instance ?: return false
            if (!a.isConnected || a.via != "tls") return false
            val now = System.currentTimeMillis()
            if (now - tcpTriedAt < 10 * 60_000L) return false   // never a restart loop when a phone does not keep it
            tcpTriedAt = now
            val port = app.prefs.getInt(PREF_LEGACY_PORT, ConnectOrder.DEFAULT_LEGACY_PORT)
            val reply = runCatching { a.restartInTcpMode(port) }.getOrElse { "no reply (${it.message})" }
            app.prefs.edit().putBoolean(PREF_LEGACY, true).putInt(PREF_TCP_BOOT, bootCount(ctx)).apply()
            LinkLog.add("adb TCP mode turned on (port $port: $reply): the audio helper can now start again " +
                "without Wi-Fi, until this phone restarts")
            reset()
            Thread.sleep(2500)   // adbd restarting
            return true
        }

        /** F register: when Twin's key last connected ([HelperLife.trustDue]). */
        const val PREF_TRUST_AT = "adb_trust_counted_at"
        @Volatile private var trustTriedAt = 0L

        fun trustDue(ctx: Context): Boolean {
            val p = (ctx.applicationContext as? TetherApp)?.prefs ?: return false
            return HelperLife.trustDue(p.getLong(PREF_TRUST_AT, 0), trustTriedAt, System.currentTimeMillis())
        }

        /**
         * F register: makes Android count Twin's key as used. Changes no setting. Two connections, in this order (seen on
         * the Galaxy A52s, 2026-12-23): only the TCP one moves the key's `lastConnectionTime`, but adbd keeps that message
         * until a Wireless debugging connection comes, which alone moves nothing. Without Wi-Fi it is false: tried again later.
         */
        fun renewTrust(ctx: Context): Boolean {
            trustTriedAt = System.currentTimeMillis()
            val p = (ctx.applicationContext as? TetherApp)?.prefs ?: return false
            reset()
            val used = runCatching { get(ctx).let { it.shell("echo trust").contains("trust") && it.via == "legacy" } }.getOrDefault(false)
            reset()
            val ok = used && runCatching { get(ctx).connectTlsOnly() }.getOrDefault(false)
            reset()
            if (ok) p.edit().putLong(PREF_TRUST_AT, System.currentTimeMillis()).apply()
            Log.i(TAG, "adb key used so Android keeps it: $ok (TCP mode: $used)")
            return ok
        }

        /** F register: last Wireless debugging port that worked (mDNS fallback). */
        const val PREF_TLS_PORT = "adb_tls_port"
        @Volatile private var instance: Adb? = null
        fun get(ctx: Context): Adb = instance ?: synchronized(this) {
            instance ?: Adb(ctx.applicationContext).also { instance = it }
        }

        /** Drops the current connection (it may be hung on a restarted adbd); the next get() starts fresh. */
        fun reset() {
            val old = synchronized(this) { instance.also { instance = null } } ?: return
            Thread({ runCatching { old.close() } }, "adb-close").apply { isDaemon = true }.start()
        }

        fun hasSecureSettings(ctx: Context) =
            ctx.checkSelfPermission(android.Manifest.permission.WRITE_SECURE_SETTINGS) == android.content.pm.PackageManager.PERMISSION_GRANTED

        /** Turns Wireless debugging on (needs WRITE_SECURE_SETTINGS and Wi-Fi). */
        fun enableWirelessDebugging(ctx: Context): Boolean = try {
            Settings.Global.putInt(ctx.contentResolver, "adb_wifi_enabled", 1)
        } catch (e: SecurityException) {
            false
        }

        fun wirelessOn(ctx: Context) = Settings.Global.getInt(ctx.contentResolver, "adb_wifi_enabled", 0) == 1

        /** F register: how often this phone has started; TCP mode does not survive a restart ([HelperLife.tcpReady]). */
        fun bootCount(ctx: Context): Int = Settings.Global.getInt(ctx.contentResolver, Settings.Global.BOOT_COUNT, 0)
        const val PREF_TCP_BOOT = "adb_tcp_boot"
        fun tcpReady(ctx: Context): Boolean {
            val p = (ctx.applicationContext as? TetherApp)?.prefs ?: return false
            return HelperLife.tcpReady(p.getBoolean(PREF_LEGACY, false), p.getInt(PREF_TCP_BOOT, -1), bootCount(ctx))
        }

        /** F register: adbd answered but no longer knows this app's key: only pairing again helps. */
        @Volatile var pairingLost = false
            private set

        private var switchedAt = 0L
        private var refusals = 0

        /**
         * F register: turns Wireless debugging on, or off and on again when the setting says on but no adbd answers
         * (seen after a restart), and waits for adbd's TLS service. On a Wi-Fi that Android does not know it asks the
         * owner and turns the setting back off at once: that is noticed here, and not repeated every minute
         * ([HelperLife.mayTurnOnAgain]; [newWifi] starts over). When the owner has turned USB debugging off (Twin keeps
         * it on), nothing is turned on behind their back. True when Wireless debugging was switched and stayed on.
         */
        fun switchWirelessOn(ctx: Context, newWifi: Boolean = false): Boolean = synchronized(switchLock) {
            if (!hasSecureSettings(ctx) || !onWifi(ctx) || (!newWifi && !usbDebugging(ctx))) return false
            val now = android.os.SystemClock.elapsedRealtime()
            if (newWifi) refusals = 0
            else if (switchedAt > 0 && !HelperLife.mayTurnOnAgain(now - switchedAt, refusals)) return false
            switchedAt = now
            if (wirelessOn(ctx)) {
                runCatching { Settings.Global.putInt(ctx.contentResolver, "adb_wifi_enabled", 0) }
                Thread.sleep(1500)
            }
            if (!enableWirelessDebugging(ctx)) return false
            repeat(10) {
                Thread.sleep(500)
                if (!wirelessOn(ctx)) {
                    refusals++
                    LinkLog.add("Android turned Wireless debugging back off: this Wi-Fi is not allowed for it yet")
                    return false
                }
            }
            refusals = 0
            LinkLog.add("Wireless debugging turned on for the audio helper")
            true
        }
        private val switchLock = Any()

        /** USB debugging is on: then adbd, and the helper it started, keep running when Wi-Fi goes (HelperLife). */
        fun usbDebugging(ctx: Context) = Settings.Global.getInt(ctx.contentResolver, Settings.Global.ADB_ENABLED, 0) == 1

        /** Android's sticky USB state broadcast (UsbManager.ACTION_USB_STATE, hidden in the SDK). */
        const val USB_STATE = "android.hardware.usb.action.USB_STATE"

        /** A USB cable to a computer (or charger with data) is in: Samsung restarts adbd when it is pulled (HelperLife). */
        fun usbConnected(ctx: Context): Boolean = runCatching {
            ctx.registerReceiver(null, android.content.IntentFilter(USB_STATE))?.getBooleanExtra("connected", false)
        }.getOrNull() ?: false

        /** Samsung's adbd restarts when the USB cable is unplugged (HelperLife). */
        val samsung: Boolean get() = android.os.Build.MANUFACTURER.equals("samsung", ignoreCase = true)

        /**
         * Turns USB debugging on so the helper outlives Wi-Fi (issues #26, #29). Only on the user's tap: it is a
         * developer setting some banking apps refuse to run with. Needs WRITE_SECURE_SETTINGS.
         */
        fun enableUsbDebugging(ctx: Context): Boolean = try {
            Settings.Global.putInt(ctx.contentResolver, Settings.Global.ADB_ENABLED, 1)
        } catch (e: SecurityException) {
            false
        }

        /** The phone is on a Wi-Fi network (Wireless debugging runs only then); also behind a VPN or mobile-data default. */
        @Suppress("DEPRECATION")
        fun onWifi(ctx: Context): Boolean {
            val cm = ctx.getSystemService(android.net.ConnectivityManager::class.java) ?: return false
            return cm.allNetworks.any { n -> cm.getNetworkCapabilities(n)?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) == true }
        }

        /** After pairing: grant ourselves what we need through adb once. */
        fun bootstrap(ctx: Context): String {
            val adb = get(ctx)
            val pkg = ctx.packageName
            val sb = StringBuilder()
            sb.append(adb.shell("pm grant $pkg android.permission.WRITE_SECURE_SETTINGS 2>&1"))
            for (p in listOf("READ_SMS", "RECEIVE_SMS", "SEND_SMS", "READ_CONTACTS", "WRITE_CONTACTS", "READ_CALL_LOG", "WRITE_CALL_LOG",
                "READ_PHONE_STATE", "READ_PHONE_NUMBERS", "CALL_PHONE", "ANSWER_PHONE_CALLS") +
                (if (Build.VERSION.SDK_INT >= 31) listOf("BLUETOOTH_CONNECT", "BLUETOOTH_ADVERTISE") else emptyList()) +
                (if (Build.VERSION.SDK_INT >= 33) listOf("POST_NOTIFICATIONS") else emptyList())) {
                sb.append(adb.shell("pm grant $pkg android.permission.$p 2>&1"))
            }
            sb.append(adb.shell("cmd deviceidle whitelist +$pkg 2>&1"))
            sb.append(allowSmsWrite(ctx))
            // Scheduled texts on time: exact alarms ("Alarms & reminders", off by default from Android 14).
            sb.append(allowExactAlarms(ctx))
            sb.append(keepAlive(ctx))
            return sb.toString()
        }

        /**
         * F register, run after pairing and whenever the helper starts (idempotent):
         * - Call companion (MANAGE_ONGOING_CALLS app-op): Telecom binds our InCallService (answer, end, mute, route) while Samsung's Phone app
         *   stays the default dialer, so normal calls on the Android phone keep working as before.
         * - USB debugging on (no cable needed): adbd, and with it the helper, keeps running when the phone leaves
         *   Wi-Fi and Android turns Wireless debugging off.
         */
        fun keepAlive(ctx: Context): String {
            val adb = get(ctx)
            val sb = StringBuilder()
            // Samsung has no CALL_COMPANION role ("Unknown role"); the MANAGE_ONGOING_CALLS app-op (Android 12+,
            // signature|appop) makes Telecom bind us as a companion InCallService instead.
            if (Build.VERSION.SDK_INT >= 31) sb.append(runCatching {
                adb.shell("appops set ${ctx.packageName} MANAGE_ONGOING_CALLS allow 2>&1")
            }.getOrElse { "appops: ${it.message}" })
            // Samsung's Telecom still left us unbound with only the app-op (calls never reached our InCallService, so the
            // iPhone kept ringing and the mic stayed open). Telecom's own companion override binds us; it lives in
            // system_server's memory until reboot, so it is set again every time the helper connects.
            sb.append(runCatching {
                adb.shell("telecom add-or-remove-call-companion-app ${ctx.packageName} 1 2>&1")
            }.getOrElse { "companion: ${it.message}" })
            sb.append(runCatching { adb.shell("settings put global adb_enabled 1 2>&1") }.getOrElse { "adb_enabled: ${it.message}" })
            // Transfer Files: the photos, videos and Download folder the iPhone browses (no prompt on the Android phone).
            sb.append(runCatching {
                val p = ctx.packageName
                (if (Build.VERSION.SDK_INT >= 33) adb.shell("pm grant $p android.permission.READ_MEDIA_IMAGES 2>&1") +
                    adb.shell("pm grant $p android.permission.READ_MEDIA_VIDEO 2>&1")
                else adb.shell("pm grant $p android.permission.READ_EXTERNAL_STORAGE 2>&1")) +
                    (if (Build.VERSION.SDK_INT >= 30) adb.shell("appops set $p MANAGE_EXTERNAL_STORAGE allow 2>&1") else "")
            }.getOrElse { "files: ${it.message}" })
            return sb.toString()
        }

        /** True when the MANAGE_ONGOING_CALLS app-op is allowed (Telecom then binds our InCallService without being the default). */
        fun isCallCompanion(ctx: Context): Boolean = Build.VERSION.SDK_INT >= 31 && runCatching {
            ctx.getSystemService(android.app.AppOpsManager::class.java).unsafeCheckOpNoThrow(
                "android:manage_ongoing_calls", android.os.Process.myUid(), ctx.packageName) == android.app.AppOpsManager.MODE_ALLOWED
        }.getOrDefault(false)

        /** Scheduled texts on time: exact alarms ("Alarms & reminders", off by default from Android 14), through adb. */
        fun allowExactAlarms(ctx: Context): String = if (Build.VERSION.SDK_INT < 31) "" else try {
            get(ctx).shell("appops set ${ctx.packageName} SCHEDULE_EXACT_ALARM allow 2>&1")
        } catch (t: Throwable) {
            "appops: ${t.message}"
        }

        /**
         * Lets Tether mark messages as read although it is not the default SMS app: the WRITE_SMS app-op,
         * which only the shell may set. Cheap and idempotent, so it is repeated whenever the helper starts.
         */
        fun allowSmsWrite(ctx: Context): String = try {
            get(ctx).shell("appops set ${ctx.packageName} WRITE_SMS allow 2>&1")
        } catch (t: Throwable) {
            "appops: ${t.message}"
        }

        // ------------------------------------------------------------------ notification flow

        const val NOTIF_ADB = 30
        const val KEY_CODE = "code"

        fun showPairingNotification(ctx: Context, text: String = ctx.getString(R.string.adb_notif_text)) {
            val input = RemoteInput.Builder(KEY_CODE).setLabel(ctx.getString(R.string.adb_notif_hint)).build()
            val pi = PendingIntent.getBroadcast(ctx, 7, Intent(ctx, AdbPairingReceiver::class.java),
                PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            val action = Notification.Action.Builder(null, ctx.getString(R.string.adb_notif_action), pi)
                .addRemoteInput(input).build()
            val n = Notification.Builder(ctx, TetherApp.CH_SETUP)
                .setSmallIcon(R.drawable.ic_tether)
                .setContentTitle(ctx.getString(R.string.adb_notif_title))
                .setContentText(text)
                .setStyle(Notification.BigTextStyle().bigText(text))
                .addAction(action)
                .setOngoing(true)
                .build()
            ctx.getSystemService(NotificationManager::class.java).notify(NOTIF_ADB, n)
        }

        fun updateNotification(ctx: Context, text: String, done: Boolean) {
            if (!done) { showPairingNotification(ctx, text); return }
            val n = Notification.Builder(ctx, TetherApp.CH_SETUP).setSmallIcon(R.drawable.ic_tether)
                .setContentTitle(ctx.getString(R.string.adb_notif_title)).setContentText(text).setAutoCancel(true).build()
            ctx.getSystemService(NotificationManager::class.java).notify(NOTIF_ADB, n)
        }
    }
}

/** The notification's code field. Only checks the code and hands the work to [AdbPairing] (never blocks the broadcast). */
class AdbPairingReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val typed = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(Adb.KEY_CODE)?.toString()
        val code = AdbPairing.normalizeCode(typed)
        // Always answer the reply: a notification that is not posted again keeps its spinner forever.
        if (code == null) { AdbPairing.show(context, AdbPairing.Result.BAD_CODE, null); return }
        AdbPairing.start(context, code)
    }
}
