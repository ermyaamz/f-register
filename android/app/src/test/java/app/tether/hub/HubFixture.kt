package app.tether.hub

import android.Manifest
import android.content.ComponentName
import android.content.ContentProvider
import android.content.ContentUris
import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.os.Bundle
import android.provider.BlockedNumberContract
import android.provider.CallLog
import android.provider.ContactsContract
import android.telecom.Call
import android.telecom.PhoneAccountHandle
import app.tether.TetherApp
import app.tether.core.CallInfo
import app.tether.core.CentralHandshake
import app.tether.core.Message
import app.tether.core.P256
import app.tether.core.Proto
import app.tether.core.Record
import app.tether.core.RecordReader
import app.tether.core.SecureSession
import app.tether.core.numberKey
import app.tether.link.Hub
import app.tether.link.Transport
import app.tether.telecom.CallRegistry
import app.tether.telecom.TestConnectionService
import app.tether.telecom.TetherInCallService
import org.json.JSONObject
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.CallDetailsBuilder
import org.robolectric.util.ReflectionHelpers
import java.io.IOException
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * The phone's providers (SMS, call log, contacts, Android's block list) as small SQLite databases, so the real
 * repositories (SmsRepo, CallLogRepo, ContactsRepo, Lists) run their own queries and writes against them. One database
 * per test ([reset]); test numbers and made-up names only.
 */
object Phone {
    enum class ReadFailure { NO_CURSOR, DENIED }

    lateinit var db: SQLiteDatabase
    @Volatile var smsIdsFailure: ReadFailure? = null
    @Volatile var callIdsFailure: ReadFailure? = null
    @Volatile var contactsVersionFailure: ReadFailure? = null
    @Volatile var contactsDataFailure: ReadFailure? = null
    /** Writes to the SMS provider are refused (as without the WRITE_SMS app-op): updates change nothing. */
    @Volatile var smsWritesIgnored = false
    /** Android's block list may be used (Tether is the default phone app). */
    @Volatile var systemBlockList = true

    val app: TetherApp get() = RuntimeEnvironment.getApplication() as TetherApp

    fun reset() {
        smsWritesIgnored = false; systemBlockList = true
        smsIdsFailure = null; callIdsFailure = null
        contactsVersionFailure = null; contactsDataFailure = null
        db = SQLiteDatabase.create(null)
        db.execSQL("CREATE TABLE sms (_id INTEGER PRIMARY KEY AUTOINCREMENT, thread_id INTEGER, address TEXT, body TEXT, date INTEGER, type INTEGER, read INTEGER DEFAULT 0, seen INTEGER DEFAULT 0, sub_id INTEGER)")
        db.execSQL("CREATE TABLE calls (_id INTEGER PRIMARY KEY AUTOINCREMENT, number TEXT, name TEXT, date INTEGER, duration INTEGER, type INTEGER, subscription_id TEXT, new INTEGER DEFAULT 1)")
        db.execSQL("CREATE TABLE contacts (_id INTEGER PRIMARY KEY AUTOINCREMENT, starred INTEGER DEFAULT 0)")
        db.execSQL("CREATE TABLE raw_contacts (_id INTEGER PRIMARY KEY AUTOINCREMENT, contact_id INTEGER, version INTEGER DEFAULT 1, deleted INTEGER DEFAULT 0, raw_contact_is_read_only INTEGER DEFAULT 0, account_type TEXT, account_name TEXT)")
        db.execSQL("CREATE TABLE data (_id INTEGER PRIMARY KEY AUTOINCREMENT, raw_contact_id INTEGER, mimetype TEXT, data1 TEXT, data2 TEXT, data3 TEXT)")
        db.execSQL("""CREATE VIEW data_view AS SELECT d._id AS _id, d.raw_contact_id AS raw_contact_id, d.mimetype AS mimetype,
            d.data1 AS data1, d.data2 AS data2, d.data3 AS data3, r.contact_id AS contact_id, c.starred AS starred,
            (SELECT n.data1 FROM data n JOIN raw_contacts nr ON n.raw_contact_id = nr._id WHERE nr.contact_id = r.contact_id
                AND n.mimetype = 'vnd.android.cursor.item/name' ORDER BY n._id LIMIT 1) AS display_name,
            NULL AS photo_thumb_uri
            FROM data d JOIN raw_contacts r ON d.raw_contact_id = r._id JOIN contacts c ON r.contact_id = c._id WHERE r.deleted = 0""")
        db.execSQL("CREATE TABLE blocked (_id INTEGER PRIMARY KEY AUTOINCREMENT, original_number TEXT)")
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.READ_SMS, Manifest.permission.SEND_SMS,
            Manifest.permission.READ_CONTACTS, Manifest.permission.WRITE_CONTACTS, Manifest.permission.READ_CALL_LOG,
            Manifest.permission.WRITE_CALL_LOG, Manifest.permission.READ_PHONE_STATE, Manifest.permission.READ_PHONE_NUMBERS,
            Manifest.permission.CALL_PHONE)
        // A phone: it can text and call (Android checks the features before SmsManager sends).
        val pm = shadowOf(RuntimeEnvironment.getApplication().packageManager)
        for (f in listOf("android.hardware.telephony", "android.hardware.telephony.messaging", "android.hardware.telephony.calling"))
            pm.setSystemFeature(f, true)
        twoSims()
        // Off Wi-Fi (as the owner keeps the A54): the helper cannot start, and says so at once instead of trying adb.
        shadowOf(app.getSystemService(android.net.ConnectivityManager::class.java)).clearAllNetworks()
        Robolectric.setupContentProvider(Sms::class.java, "sms")
        Robolectric.setupContentProvider(Sms::class.java, "mms-sms")
        Robolectric.setupContentProvider(Calls::class.java, CallLog.AUTHORITY)
        Robolectric.setupContentProvider(Contacts::class.java, ContactsContract.AUTHORITY)
        Robolectric.setupContentProvider(Blocked::class.java, BlockedNumberContract.AUTHORITY)
    }

    /** Every test leaves the process as it found it: no hub flag, no call, no listener of a finished test's hub. */
    fun tearDown() {
        Hub.dryRun = false
        endCalls()
        ReflectionHelpers.getField<MutableList<*>>(CallRegistry, "listeners").clear()
        runCatching { db.close() }
    }

    /** Subscriptions of the made-up SIMs: "Line A" (slot 0) and "Line B" (slot 1); texts go out on Line A by default. */
    const val SUB_A = 2
    const val SUB_B = 3

    private fun twoSims() {
        val sm = app.getSystemService(android.telephony.SubscriptionManager::class.java)
        val tm = app.getSystemService(android.telephony.TelephonyManager::class.java)
        shadowOf(sm).setActiveSubscriptionInfos(*listOf(SUB_A to "Line A", SUB_B to "Line B").mapIndexed { slot, (sub, name) ->
            org.robolectric.shadows.ShadowSubscriptionManager.SubscriptionInfoBuilder.newBuilder().setId(sub).setSimSlotIndex(slot)
                .setDisplayName(name).setCarrierName("Carrier").buildSubscriptionInfo()
        }.toTypedArray())
        for (sub in listOf(SUB_A, SUB_B)) shadowOf(tm).setTelephonyManagerForSubscriptionId(sub, tm)
        org.robolectric.shadows.ShadowSmsManager.setDefaultSmsSubscriptionId(SUB_A)
        org.robolectric.shadows.ShadowSubscriptionManager.setDefaultSmsSubscriptionId(SUB_A)
    }

    /** The radio texts on SIM [sub] go through (Robolectric's SmsManager records the last one). */
    fun radio(sub: Int = SUB_A) = shadowOf(app.getSystemService(android.telephony.SmsManager::class.java).createForSubscriptionId(sub))

    // ------------------------------------------------------------------ rows


    /** A text in the provider; its thread is the address's, as the real provider assigns. Returns its id. */
    fun sms(addr: String, body: String, type: Int = 1, read: Boolean = true, date: Long = System.currentTimeMillis(), sub: Int? = null): Long {
        val thread = threadOf(addr)
        return db.insert("sms", null, ContentValues().apply {
            put("thread_id", thread); put("address", addr); put("body", body); put("date", date); put("type", type)
            put("read", if (read) 1 else 0); put("seen", if (read) 1 else 0); sub?.let { put("sub_id", it) }
        })
    }

    fun threadOf(addr: String): Long =
        (db.rawQuery("SELECT thread_id FROM sms WHERE address = ? LIMIT 1", arrayOf(addr)).use { if (it.moveToFirst()) it.getLong(0) else null })
            ?: ((db.rawQuery("SELECT MAX(thread_id) FROM sms", null).use { if (it.moveToFirst()) it.getLong(0) else 0 }) + 1)

    fun smsIds(): List<Long> = db.rawQuery("SELECT _id FROM sms ORDER BY _id", null).use { c -> buildList { while (c.moveToNext()) add(c.getLong(0)) } }
    fun isRead(id: Long) = db.rawQuery("SELECT read FROM sms WHERE _id = ?", arrayOf("$id")).use { it.moveToFirst() && it.getInt(0) == 1 }

    fun call(num: String, type: Int = CallLog.Calls.INCOMING_TYPE, date: Long = System.currentTimeMillis(), dur: Int = 30, account: String? = null, name: String? = null): Long =
        db.insert("calls", null, ContentValues().apply {
            put("number", num); put("type", type); put("date", date); put("duration", dur); account?.let { put("subscription_id", it) }; name?.let { put("name", it) }
        })

    fun callIds(): List<Long> = db.rawQuery("SELECT _id FROM calls ORDER BY _id", null).use { c -> buildList { while (c.moveToNext()) add(c.getLong(0)) } }

    /** A contact with one raw contact; [readOnly] as one from an account Android does not let apps edit. Returns its contact id. */
    fun contact(name: String, phones: List<Pair<String, Int>> = emptyList(), emails: List<String> = emptyList(), starred: Boolean = false,
                readOnly: Boolean = false, labels: Map<String, String> = emptyMap()): Long {
        val cid = db.insert("contacts", null, ContentValues().apply { put("starred", if (starred) 1 else 0) })
        val raw = db.insert("raw_contacts", null, ContentValues().apply { put("contact_id", cid); put("raw_contact_is_read_only", if (readOnly) 1 else 0) })
        fun data(mime: String, d1: String, d2: Any? = null, d3: String? = null) = db.insert("data", null, ContentValues().apply {
            put("raw_contact_id", raw); put("mimetype", mime); put("data1", d1); d2?.let { put("data2", it.toString()) }; d3?.let { put("data3", it) }
        })
        data(ContactsContract.CommonDataKinds.StructuredName.CONTENT_ITEM_TYPE, name)
        for ((n, t) in phones) data(ContactsContract.CommonDataKinds.Phone.CONTENT_ITEM_TYPE, n, t, labels[n])
        for (e in emails) data(ContactsContract.CommonDataKinds.Email.CONTENT_ITEM_TYPE, e, ContactsContract.CommonDataKinds.Email.TYPE_HOME)
        return cid
    }

    data class Row(val mime: String, val value: String, val type: Int, val label: String?)
    fun dataOf(contactId: Long): List<Row> = db.rawQuery("SELECT mimetype, data1, data2, data3 FROM data_view WHERE contact_id = ? ORDER BY _id",
        arrayOf("$contactId")).use { c -> buildList { while (c.moveToNext()) add(Row(c.getString(0), c.getString(1) ?: "", c.getString(2)?.toIntOrNull() ?: 0, c.getString(3))) } }
    fun nameOf(contactId: Long) = dataOf(contactId).firstOrNull { it.mime == ContactsContract.CommonDataKinds.StructuredName.CONTENT_ITEM_TYPE }?.value
    fun phonesOf(contactId: Long) = dataOf(contactId).filter { it.mime == ContactsContract.CommonDataKinds.Phone.CONTENT_ITEM_TYPE }
    fun contactIds(): List<Long> = db.rawQuery("SELECT _id FROM contacts ORDER BY _id", null).use { c -> buildList { while (c.moveToNext()) add(c.getLong(0)) } }
    fun isStarred(contactId: Long) = db.rawQuery("SELECT starred FROM contacts WHERE _id = ?", arrayOf("$contactId")).use { it.moveToFirst() && it.getInt(0) == 1 }
    fun systemBlocked(): List<String> = db.rawQuery("SELECT original_number FROM blocked", null).use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }

    // ------------------------------------------------------------------ providers

    private fun where(sel: String?) = sel?.takeIf { it.isNotBlank() }

    private fun read(failure: ReadFailure?, query: () -> Cursor?): Cursor? = when (failure) {
        ReadFailure.NO_CURSOR -> null
        ReadFailure.DENIED -> throw SecurityException("Test provider read denied")
        null -> query()
    }

    class Sms : ContentProvider() {
        override fun onCreate() = true
        override fun query(uri: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?): Cursor? =
            read(smsIdsFailure.takeIf { s == null && p?.singleOrNull() == "_id" }) {
                db.query("sms", p, where(s), a, null, null, o)
            }
        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, v: ContentValues?): Uri? {
            val values = ContentValues(v); if (!values.containsKey("thread_id")) values.put("thread_id", threadOf(values.getAsString("address") ?: ""))
            return ContentUris.withAppendedId(uri, db.insert("sms", null, values))
        }
        override fun delete(uri: Uri, s: String?, a: Array<out String>?): Int {
            if (smsWritesIgnored) return 0
            // content://mms-sms/conversations/<thread>: the whole conversation, as the Messages app deletes one.
            if (uri.authority == "mms-sms") return db.delete("sms", "thread_id = ?", arrayOf(uri.lastPathSegment))
            return db.delete("sms", where(s), a)
        }
        override fun update(uri: Uri, v: ContentValues?, s: String?, a: Array<out String>?) =
            if (smsWritesIgnored) 0 else db.update("sms", v, where(s), a)
    }

    class Calls : ContentProvider() {
        override fun onCreate() = true
        override fun query(uri: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?): Cursor? =
            read(callIdsFailure.takeIf { s == null && p?.singleOrNull() == "_id" }) {
                db.query("calls", p, where(s), a, null, null, o)
            }
        override fun query(uri: Uri, p: Array<out String>?, q: Bundle?, cancel: android.os.CancellationSignal?): Cursor =
            db.query("calls", p, where(q?.getString(android.content.ContentResolver.QUERY_ARG_SQL_SELECTION)),
                q?.getStringArray(android.content.ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS), null, null,
                q?.getString(android.content.ContentResolver.QUERY_ARG_SQL_SORT_ORDER),
                q?.getInt(android.content.ContentResolver.QUERY_ARG_LIMIT, 0)?.takeIf { it > 0 }?.toString())
        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, v: ContentValues?): Uri? = ContentUris.withAppendedId(uri, db.insert("calls", null, v))
        override fun delete(uri: Uri, s: String?, a: Array<out String>?) = db.delete("calls", where(s), a)
        override fun update(uri: Uri, v: ContentValues?, s: String?, a: Array<out String>?) = db.update("calls", v, where(s), a)
    }

    /** Contacts: raw_contacts, data (read through a view with the contact's name and star) and contacts; every write bumps the raw contacts' versions. */
    class Contacts : ContentProvider() {
        override fun onCreate() = true
        private fun table(uri: Uri) = uri.pathSegments.firstOrNull()
        override fun query(uri: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?): Cursor? = when (table(uri)) {
            "raw_contacts" -> read(contactsVersionFailure) { db.query("raw_contacts", p, where(s), a, null, null, o) }
            "data" -> read(contactsDataFailure) {
                db.query("data_view", p, where(s), a, null, null, o?.replace("COLLATE LOCALIZED", "COLLATE NOCASE"))
            }
            "contacts" -> db.query("contacts", p, where(s), a, null, null, o)
            "phone_lookup" -> {
                val key = numberKey(Uri.decode(uri.lastPathSegment ?: ""))
                val id = db.rawQuery("SELECT contact_id, data1 FROM data_view WHERE mimetype = ?", arrayOf(ContactsContract.CommonDataKinds.Phone.CONTENT_ITEM_TYPE))
                    .use { c -> var f: Long? = null; while (c.moveToNext()) if (numberKey(c.getString(1) ?: "") == key) { f = c.getLong(0); break }; f }
                db.rawQuery("SELECT DISTINCT display_name FROM data_view WHERE contact_id = ?", arrayOf("${id ?: -1}"))
            }
            else -> null
        }
        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, v: ContentValues?): Uri? = when (table(uri)) {
            "raw_contacts" -> {
                val cid = db.insert("contacts", null, ContentValues().apply { put("starred", 0) })
                val values = ContentValues(v).apply { put("contact_id", cid) }
                ContentUris.withAppendedId(uri, db.insert("raw_contacts", null, values))
            }
            "data" -> ContentUris.withAppendedId(uri, db.insert("data", null, v).also { bump("_id = (SELECT raw_contact_id FROM data WHERE _id = $it)") })
            else -> null
        }
        override fun delete(uri: Uri, s: String?, a: Array<out String>?): Int = when (table(uri)) {
            "data" -> { touchData(s, a); db.delete("data", where(s), a) }
            "contacts" -> {
                val id = uri.pathSegments.getOrNull(1)
                val raws = db.rawQuery("SELECT _id FROM raw_contacts WHERE contact_id = ?", arrayOf(id)).use { c -> buildList { while (c.moveToNext()) add(c.getLong(0)) } }
                for (r in raws) db.delete("data", "raw_contact_id = ?", arrayOf("$r"))
                db.delete("raw_contacts", "contact_id = ?", arrayOf(id))
                db.delete("contacts", "_id = ?", arrayOf(id))
            }
            else -> 0
        }
        override fun update(uri: Uri, v: ContentValues?, s: String?, a: Array<out String>?): Int = when (table(uri)) {
            "data" -> { touchData(s, a); db.update("data", v, where(s), a) }
            "contacts" -> db.update("contacts", v, where(s), a).also { n ->
                if (n > 0) db.rawQuery("SELECT _id FROM contacts" + (where(s)?.let { " WHERE $it" } ?: ""), a).use { c ->
                    while (c.moveToNext()) bump("contact_id = ${c.getLong(0)}")
                }
            }
            else -> 0
        }
        private fun touchData(s: String?, a: Array<out String>?) {
            db.rawQuery("SELECT DISTINCT raw_contact_id FROM data" + (where(s)?.let { " WHERE $it" } ?: ""), a).use { c ->
                while (c.moveToNext()) bump("_id = ${c.getLong(0)}")
            }
        }
        private fun bump(rawWhere: String) = db.execSQL("UPDATE raw_contacts SET version = version + 1 WHERE $rawWhere")
    }

    /** Android's block list (BlockedNumberContract): the table and the two calls Lists makes. */
    class Blocked : ContentProvider() {
        override fun onCreate() = true
        private fun const(name: String) = ReflectionHelpers.getStaticField<String>(BlockedNumberContract::class.java, name)
        override fun call(method: String, arg: String?, extras: Bundle?): Bundle = Bundle().apply {
            when (method) {
                const("METHOD_CAN_CURRENT_USER_BLOCK_NUMBERS") -> putBoolean(const("RES_CAN_BLOCK_NUMBERS"), systemBlockList)
                const("METHOD_IS_BLOCKED") -> putBoolean(const("RES_NUMBER_IS_BLOCKED"), systemBlocked().any { numberKey(it) == numberKey(arg ?: "") })
            }
        }
        override fun query(uri: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?): Cursor? =
            if (!systemBlockList) throw SecurityException("not the default phone app") else db.query("blocked", p, where(s), a, null, null, o)
        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, v: ContentValues?): Uri? = ContentUris.withAppendedId(uri, db.insert("blocked", null, v))
        override fun delete(uri: Uri, s: String?, a: Array<out String>?) = db.delete("blocked", where(s), a)
        override fun update(uri: Uri, v: ContentValues?, s: String?, a: Array<out String>?) = 0
    }

    // ------------------------------------------------------------------ Telecom

    /** What the app asked Telecom to do with calls ("answerCall", "rejectCall", "disconnectCall", "holdCall", …). */
    val telecomAsked = CopyOnWriteArrayList<String>()

    private val adapter: Any by lazy {
        val iface = Class.forName("com.android.internal.telecom.IInCallAdapter")
        val proxy = Proxy.newProxyInstance(iface.classLoader, arrayOf(iface)) { _, m, args ->
            if (m.name != "asBinder") telecomAsked += m.name + (args?.drop(1)?.joinToString(",", "(", ")") ?: "")
            when (m.returnType) { java.lang.Boolean.TYPE -> false; Integer.TYPE -> 0; else -> null }
        }
        Class.forName("android.telecom.InCallAdapter").getDeclaredConstructor(iface).apply { isAccessible = true }.newInstance(proxy)
    }

    private var ids = 0
    private var service: TetherInCallService? = null
    private val calls = ArrayList<Call>()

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

    private fun inCallService(): TetherInCallService = service ?: Robolectric.buildService(TetherInCallService::class.java).create().get().also { service = it }

    /** A call Telecom hands to the phone app: [state] (Call.STATE_*), on a SIM, or on Tether's own test line when [testLine]. */
    fun ring(num: String, state: Int = Call.STATE_RINGING, testLine: Boolean = false, out: Boolean = false): Call {
        val svc = inCallService()
        val c = newCall()
        setState(c, state, num, out, testLine)
        shadowOf(svc).addCall(c)
        calls += c
        svc.onCallAdded(c)
        idle()
        return c
    }

    fun setState(c: Call, state: Int, num: String = c.details.handle?.schemeSpecificPart ?: "", out: Boolean = false, testLine: Boolean = false) {
        val handle = if (testLine) TestConnectionService.handle(app) else PhoneAccountHandle(ComponentName("com.android.phone", "TelephonyConnectionService"), "sim2")
        val d = CallDetailsBuilder.newBuilder().setState(state).setHandle(Uri.fromParts("tel", num, null))
            .setCallDirection(if (out) Call.Details.DIRECTION_OUTGOING else Call.Details.DIRECTION_INCOMING).setAccountHandle(handle).build()
        ReflectionHelpers.setField(d, "mCallCapabilities", Call.Details.CAPABILITY_HOLD or Call.Details.CAPABILITY_SUPPORT_HOLD)
        shadowOf(c).setDetails(d)
        shadowOf(c).setState(state)
    }

    /** The call changes state, and Telecom tells the phone app (CallRegistry's callback, as Call.Callback.onStateChanged). */
    fun changed(c: Call, state: Int) {
        setState(c, state, c.details.handle?.schemeSpecificPart ?: "", c.details.callDirection == Call.Details.DIRECTION_OUTGOING,
            c.details.accountHandle == TestConnectionService.handle(app))
        ReflectionHelpers.getField<Call.Callback>(CallRegistry, "callback").onStateChanged(c, state)
        idle()
    }

    fun endCalls() {
        val svc = service ?: return
        for (c in calls.toList()) runCatching { shadowOf(svc).removeCall(c); svc.onCallRemoved(c) }
        calls.clear()
        runCatching { svc.onDestroy() }
        service = null
        telecomAsked.clear()
        idle()
    }

    fun idle() = shadowOf(android.os.Looper.getMainLooper()).idle()

    /** The hub's call events reach the clients from Telecom's callback (Hub.startBackground does this on the phone). */
    fun hubHearsCalls() {
        val m = Hub::class.java.getDeclaredMethod("onCall", CallInfo::class.java).apply { isAccessible = true }
        val hub = app.hub
        CallRegistry.addListener { info -> m.invoke(hub, info) }
    }
}

/**
 * A client (an iPhone, or the Android client) on an in-memory link to the real hub: the full handshake (pairing),
 * sealed records both ways, and every control message the hub sends kept in [got]. [dry] makes it a test transport,
 * whose requests must never be done for real (TestGuards).
 */
class FakeClient(private val app: TetherApp, dry: Boolean = false, transportLabel: String = "memory", packets: Boolean = false) {
    val pipe = Pipe(dry, transportLabel, packets)
    private lateinit var session: SecureSession
    val got = CopyOnWriteArrayList<Message>()
    @Volatile var audioRecords = 0
    private var nextId = 100

    fun connect(name: String? = null, kind: String = "iphone", sync: Boolean = false): FakeClient {
        val code = app.keys.openPairing()
        val central = CentralHandshake(P256.generate(), code.peripheralKey, code.token)
        app.hub.onTransport(pipe)
        pipe.toPeer(central.hello())
        val (s, fin) = central.receive(pipe.next()!!)
        pipe.toPeer(fin)
        central.verifyFinish(s, pipe.next()!!)
        session = s
        Thread({
            while (!pipe.closed) {
                val r = try { pipe.next(1) } catch (_: Throwable) { null } ?: continue
                val (ch, p) = session.open(r)
                if (ch == Proto.CH_CONTROL) got += Message.parse(p) else audioRecords++
            }
        }, "fake-client").apply { isDaemon = true }.start()
        await("call.list")
        if (name != null || sync) {
            send("sync", JSONObject().put("sms", Long.MAX_VALUE / 2).put("calls", Long.MAX_VALUE / 2).put("contacts", app.contacts.version())
                .put("codecs", org.json.JSONArray().put("opus").put("pcmu")).apply { name?.let { put("client", JSONObject().put("kind", kind).put("name", it)) } })
            await("sms.scheduled")
        }
        return this
    }

    /** A sealed request as the client would send it, not sent (to send damaged, twice or never: LinkDamage). */
    fun sealed(t: String, b: JSONObject = JSONObject(), id: Int? = nextId++): Record = session.seal(Proto.CH_CONTROL, Message(t, b, id).toJson())

    /** Sends a request (with an id, returned) as the client would. */
    fun send(t: String, b: JSONObject = JSONObject(), id: Int? = nextId++): Int? {
        pipe.toPeer(session.seal(Proto.CH_CONTROL, Message(t, b, id).toJson()))
        return id
    }

    /** The first message of type [t] (answering [re] when given) received since the last [clear], waiting up to [ms]. */
    fun await(t: String, re: Int? = null, ms: Long = 5000, where: (Message) -> Boolean = { true }): Message {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) {
            got.firstOrNull { it.t == t && (re == null || it.re == re) && where(it) }?.let { return it }
            Thread.sleep(10)
        }
        throw AssertionError("no $t${re?.let { " (re=$it)" } ?: ""} within $ms ms; got ${got.map { it.t }}")
    }

    /** Sends [t] and waits for the answer [answer] carrying its id. */
    fun ask(t: String, b: JSONObject = JSONObject(), answer: String, ms: Long = 5000): Message = await(answer, send(t, b), ms)

    fun all(t: String) = got.filter { it.t == t }

    /** Nothing of type [t] arrives within [ms]. */
    fun none(t: String, ms: Long = 300): Boolean { Thread.sleep(ms); return got.none { it.t == t } }

    fun clear() = got.clear()

    fun close() = pipe.close()

    /** In-memory transport: what the hub writes is queued for this client; what the client sends goes straight in. */
    class Pipe(override val dry: Boolean, override val label: String = "memory", override val packets: Boolean = false) : Transport {
        override val address = "test-${System.identityHashCode(this)}"
        private var onBytes: ((ByteArray, Int) -> Unit)? = null
        private var onClosed: (() -> Unit)? = null
        private val fromHub = RecordReader()
        private val written = LinkedBlockingQueue<ByteArray>()
        @Volatile var beforeWrite: (() -> Unit)? = null
        @Volatile var closed = false; private set

        override fun start(onBytes: (ByteArray, Int) -> Unit, onClosed: () -> Unit) { this.onBytes = onBytes; this.onClosed = onClosed }
        override fun write(bytes: ByteArray) {
            beforeWrite?.invoke()
            if (closed) throw IOException("closed")
            written.put(bytes)
        }
        override fun close() { if (!closed) { closed = true; onClosed?.invoke() } }
        fun toPeer(r: Record) { val b = r.encoded(); onBytes!!(b, b.size) }
        /** One read of exactly [b], as one L2CAP packet would arrive. */
        fun toPeerBytes(b: ByteArray) = onBytes!!(b, b.size)
        fun next(timeoutSec: Long = 5): Record? {
            while (true) {
                fromHub.next()?.let { return it }
                val b = written.poll(timeoutSec, TimeUnit.SECONDS) ?: return null
                fromHub.append(b)
            }
        }
    }
}
