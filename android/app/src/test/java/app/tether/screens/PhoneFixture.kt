package app.tether.screens

import android.Manifest
import android.app.Activity
import android.content.ComponentName
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Intent
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.provider.CallLog
import android.telecom.Call
import android.telecom.PhoneAccount
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import app.tether.TetherApp
import app.tether.telecom.CallRegistry
import app.tether.telecom.TetherInCallService
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.shadows.CallDetailsBuilder
import org.robolectric.shadows.ShadowSubscriptionManager.SubscriptionInfoBuilder
import org.robolectric.util.ReflectionHelpers
import java.lang.reflect.Proxy

/**
 * Made-up surroundings for the phone app's screen tests: two SIMs, a call log, contacts and Telecom calls (the in-call
 * service with calls in any state, and a record of what the app asked Telecom to do with them). Test numbers only.
 */
object PhoneFixture {
    const val ADA = "+10000000001"
    const val BOB = "+10000000002"

    val app: TetherApp get() = RuntimeEnvironment.getApplication() as TetherApp

    fun grant(vararg p: String) = shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(*p)

    /** A dual-SIM phone: "Line A" (subscription 2, slot 0) and "Line B" (subscription 3, slot 1), each a calling account. */
    fun twoSims() = sims(listOf(2 to "Line A", 3 to "Line B"))

    fun oneSim() = sims(listOf(2 to "Line A"))

    private fun sims(list: List<Pair<Int, String>>) {
        grant(Manifest.permission.READ_PHONE_STATE, Manifest.permission.READ_PHONE_NUMBERS, Manifest.permission.CALL_PHONE)
        val sm = app.getSystemService(SubscriptionManager::class.java)
        val tm = app.getSystemService(TelephonyManager::class.java)
        val telecom = app.getSystemService(TelecomManager::class.java)
        shadowOf(sm).setActiveSubscriptionInfos(*list.mapIndexed { slot, (sub, name) ->
            SubscriptionInfoBuilder.newBuilder().setId(sub).setSimSlotIndex(slot).setDisplayName(name).setCarrierName("Carrier").buildSubscriptionInfo()
        }.toTypedArray())
        for ((sub, name) in list) {
            shadowOf(tm).setTelephonyManagerForSubscriptionId(sub, tm)
            val h = handle(sub)
            shadowOf(tm).setPhoneAccountHandleSubscriptionId(h, sub)
            val b = PhoneAccount.builder(h, name).setCapabilities(PhoneAccount.CAPABILITY_CALL_PROVIDER)
            // Turned on, as SIM accounts are (the setter is hidden).
            ReflectionHelpers.callInstanceMethod<Any>(b, "setIsEnabled", ReflectionHelpers.ClassParameter.from(java.lang.Boolean.TYPE, true))
            telecom.registerPhoneAccount(b.build())
        }
    }

    fun handle(sub: Int) = PhoneAccountHandle(ComponentName("com.android.phone", "TelephonyConnectionService"), "sim$sub")

    // ------------------------------------------------------------------ call log and contacts

    data class LogRow(val id: Long, val num: String, val type: Int, val ago: Long, val account: String? = null)

    val log = ArrayList<LogRow>()
    val names = HashMap<String, String>()

    /** The call log and the contacts' phone lookup, served by in-memory providers. */
    fun providers(rows: List<LogRow> = emptyList(), contacts: Map<String, String> = emptyMap()) {
        grant(Manifest.permission.READ_CALL_LOG, Manifest.permission.READ_CONTACTS)
        log.clear(); log += rows; names.clear(); names += contacts
        Robolectric.setupContentProvider(FakeCallLog::class.java, CallLog.AUTHORITY)
        Robolectric.setupContentProvider(FakeContacts::class.java, android.provider.ContactsContract.AUTHORITY)
    }

    class FakeCallLog : ContentProvider() {
        override fun onCreate() = true
        override fun query(uri: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?): Cursor = rows(p)
        override fun query(uri: Uri, p: Array<out String>?, args: android.os.Bundle?, c: android.os.CancellationSignal?): Cursor = rows(p)
        private fun rows(p: Array<out String>?): Cursor {
            val cols = p ?: arrayOf(CallLog.Calls._ID)
            val now = System.currentTimeMillis()
            return MatrixCursor(cols).apply {
                for (r in log.sortedByDescending { it.id }) addRow(cols.map { c -> when (c) {
                    CallLog.Calls._ID -> r.id; CallLog.Calls.NUMBER -> r.num; CallLog.Calls.CACHED_NAME -> null
                    CallLog.Calls.DATE -> now - r.ago; CallLog.Calls.DURATION -> 30; CallLog.Calls.TYPE -> r.type
                    CallLog.Calls.PHONE_ACCOUNT_ID -> r.account; else -> null
                } })
            }
        }
        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, v: ContentValues?): Uri? = null
        override fun delete(uri: Uri, s: String?, a: Array<out String>?) = 0
        override fun update(uri: Uri, v: ContentValues?, s: String?, a: Array<out String>?) = 0
    }

    class FakeContacts : ContentProvider() {
        override fun onCreate() = true
        override fun query(uri: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?): Cursor {
            val n = names[Uri.decode(uri.lastPathSegment ?: "")]
            return MatrixCursor(p ?: arrayOf("display_name")).apply { if (n != null) addRow(arrayOf<Any?>(n)) }
        }
        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, v: ContentValues?): Uri? = null
        override fun delete(uri: Uri, s: String?, a: Array<out String>?) = 0
        override fun update(uri: Uri, v: ContentValues?, s: String?, a: Array<out String>?) = 0
    }

    // ------------------------------------------------------------------ Telecom

    /** What the app asked Telecom to do with calls ("answerCall", "rejectCall", "disconnectCall", "holdCall", …). */
    val telecomAsked = ArrayList<String>()
    /** The same requests with their arguments. */
    val telecomArgs = ArrayList<Pair<String, List<Any?>>>()

    private val adapter: Any by lazy {
        val iface = Class.forName("com.android.internal.telecom.IInCallAdapter")
        val proxy = Proxy.newProxyInstance(iface.classLoader, arrayOf(iface)) { _, m, args ->
            if (m.name != "asBinder") { telecomAsked += m.name + (args?.drop(1)?.joinToString(",", "(", ")") ?: ""); telecomArgs += m.name to args.orEmpty().toList() }
            when (m.returnType) { java.lang.Boolean.TYPE -> false; Integer.TYPE -> 0; else -> null }
        }
        Class.forName("android.telecom.InCallAdapter").getDeclaredConstructor(iface).apply { isAccessible = true }.newInstance(proxy)
    }

    private var ids = 0

    /** A Call as Telecom makes one (its hidden constructor: id, the adapter its actions go to). */
    private fun newCall(): Call {
        val k = Call::class.java.declaredConstructors.filter { k -> k.parameterTypes.any { it.name == "android.telecom.InCallAdapter" } }
            .minBy { it.parameterCount }
        k.isAccessible = true
        val args = k.parameterTypes.map { t -> when {
            t.name == "android.telecom.InCallAdapter" -> adapter
            t == String::class.java -> "call-${++ids}"
            t == Integer.TYPE -> 35
            else -> null
        } }
        return k.newInstance(*args.toTypedArray()) as Call
    }

    /** The default phone app's in-call service, bound as Telecom binds it. */
    lateinit var service: TetherInCallService
    private val calls = ArrayList<Call>()

    fun inCallService(): TetherInCallService {
        telecomAsked.clear(); telecomArgs.clear(); calls.clear()
        service = Robolectric.buildService(TetherInCallService::class.java).create().get()
        return service
    }

    /**
     * A call Telecom hands to the in-call service: [state] (Call.STATE_*), incoming unless [out], with the hold
     * capability when [canHold], connected at [since].
     */
    fun call(num: String, state: Int, out: Boolean = false, name: String? = null, canHold: Boolean = true, since: Long = 0,
             sub: Int? = null): Call {
        val c = newCall()
        setState(c, state, num, out, name, canHold, since, sub)
        shadowOf(service).addCall(c)
        calls += c
        service.onCallAdded(c)
        Screens.idle()
        return c
    }

    fun setState(c: Call, state: Int, num: String = c.details?.handle?.schemeSpecificPart ?: "", out: Boolean =
        c.details?.callDirection == Call.Details.DIRECTION_OUTGOING, name: String? = null, canHold: Boolean = true, since: Long = 0, sub: Int? = null) {
        val d = CallDetailsBuilder.newBuilder().setState(state).setHandle(Uri.fromParts("tel", num, null))
            .setCallDirection(if (out) Call.Details.DIRECTION_OUTGOING else Call.Details.DIRECTION_INCOMING)
            .setConnectTimeMillis(since).apply { name?.let { setContactDisplayName(it) }; sub?.let { setAccountHandle(handle(it)) } }.build()
        if (canHold) ReflectionHelpers.setField(d, "mCallCapabilities", Call.Details.CAPABILITY_HOLD or Call.Details.CAPABILITY_SUPPORT_HOLD)
        shadowOf(c).setDetails(d)
        shadowOf(c).setState(state)
    }

    /** The callbacks registered on [c] now: Android may still deliver what it posted to them after the call is removed. */
    fun callbacks(c: Call): List<Call.Callback> =
        (ReflectionHelpers.getField<List<Any>>(c, "mCallbackRecords")).map { ReflectionHelpers.callInstanceMethod<Call.Callback>(it, "getCallback") }

    /** Telecom takes the call away (it ended), as Telecom tells the in-call service. */
    fun remove(c: Call) {
        shadowOf(service).removeCall(c)
        calls -= c
        service.onCallRemoved(c)
        Screens.idle()
    }

    /** Every call gone, the service unbound: CallRegistry is process-wide, so no test leaves a call for the next. */
    fun endAll() {
        if (!::service.isInitialized) return
        for (c in calls.toList()) runCatching { remove(c) }
        runCatching { service.onDestroy() }
    }

    /** The calls' audio is with a client (a call bridged to the iPhone), as the hub's audio session says while it runs. */
    fun bridged(on: Boolean) {
        val audio = app.hub.audio
        audio.javaClass.getDeclaredField("running").apply { isAccessible = true }.setBoolean(audio, on)
    }

    fun <A : Activity> open(cls: Class<A>, intent: Intent.() -> Unit = {}): ActivityController<A> =
        Robolectric.buildActivity(cls, Intent(app, cls).apply(intent)).setup().also { Screens.idle() }

    fun registry() = CallRegistry
}
