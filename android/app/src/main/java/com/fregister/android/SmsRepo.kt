package com.fregister.android

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.Cursor
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.ContactsContract.PhoneLookup
import android.provider.Telephony
import android.telephony.SmsManager
import android.telephony.SubscriptionManager
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/** Reads SMS/contacts/SIMs and sends SMS. Message JSON: id, tid, addr, name?, body, date, type, read, sub. */
class SmsRepo(private val ctx: Context) {
    private val cr = ctx.contentResolver
    private val uri: Uri = Telephony.Sms.CONTENT_URI
    private val cols = arrayOf("_id", "thread_id", "address", "body", "date", "type", "read", "sub_id")
    private val names = ConcurrentHashMap<String, String>()

    fun clearNameCache() = names.clear()

    private fun item(c: Cursor, withName: Boolean = true): JSONObject {
        val addr = c.getString(2) ?: ""
        val o = JSONObject()
            .put("id", c.getLong(0))
            .put("tid", c.getLong(1))
            .put("addr", addr)
            .put("body", c.getString(3) ?: "")
            .put("date", c.getLong(4))
            .put("type", c.getInt(5))
            .put("read", c.getInt(6))
            .put("sub", c.getInt(7))
        if (withName) name(addr)?.let { o.put("name", it) }
        return o
    }

    fun name(addr: String): String? {
        if (addr.isBlank()) return null
        names[addr]?.let { return it.ifEmpty { null } }
        var n = ""
        try {
            cr.query(
                Uri.withAppendedPath(PhoneLookup.CONTENT_FILTER_URI, Uri.encode(addr)),
                arrayOf(PhoneLookup.DISPLAY_NAME), null, null, null
            )?.use { c -> if (c.moveToFirst()) n = c.getString(0) ?: "" }
        } catch (e: Exception) {
            // no contacts permission or odd address
        }
        names[addr] = n
        return n.ifEmpty { null }
    }

    fun maxId(): Long {
        cr.query(uri, arrayOf("_id"), null, null, "_id DESC")?.use { c ->
            if (c.moveToFirst()) return c.getLong(0)
        }
        return 0
    }

    /** Thread summaries, newest first, plus the highest SMS id. */
    fun threads(limit: Int): Pair<JSONArray, Long> {
        class T(val lastId: Long) {
            var count = 0
            var unread = 0
            var unreadDate = 0L
        }

        val map = LinkedHashMap<Long, T>()
        var maxId = 0L
        cr.query(uri, arrayOf("_id", "thread_id", "type", "read", "date"), "type!=3", null, "date DESC")?.use { c ->
            while (c.moveToNext()) {
                val id = c.getLong(0)
                val tid = c.getLong(1)
                val type = c.getInt(2)
                val read = c.getInt(3)
                val date = c.getLong(4)
                if (id > maxId) maxId = id
                val t = map.getOrPut(tid) { T(id) }
                t.count++
                if (type == 1 && read == 0) {
                    t.unread++
                    if (date > t.unreadDate) t.unreadDate = date
                }
            }
        }
        val top = map.entries.take(limit)
        val rows = HashMap<Long, JSONObject>()
        top.map { it.value.lastId }.chunked(400).forEach { chunk ->
            cr.query(uri, cols, "_id IN (${chunk.joinToString(",")})", null, null)?.use { c ->
                while (c.moveToNext()) {
                    val o = item(c)
                    rows[o.getLong("id")] = o
                }
            }
        }
        val arr = JSONArray()
        for ((tid, t) in top) {
            val last = rows[t.lastId] ?: continue
            val o = JSONObject()
                .put("tid", tid)
                .put("addr", last.optString("addr"))
                .put("last", last)
                .put("count", t.count)
                .put("unread", t.unread)
                .put("unread_date", t.unreadDate)
            last.optString("name").takeIf { it.isNotEmpty() }?.let { o.put("name", it) }
            arr.put(o)
        }
        return arr to maxId
    }

    /** Messages of one thread, oldest first. beforeDate = 0 means newest page. */
    fun thread(tid: Long, beforeDate: Long, limit: Int): Pair<JSONArray, Boolean> {
        val list = ArrayList<JSONObject>()
        var more = false
        val sel = "thread_id=? AND type!=3" + if (beforeDate > 0) " AND date<?" else ""
        val args = if (beforeDate > 0) arrayOf(tid.toString(), beforeDate.toString()) else arrayOf(tid.toString())
        cr.query(uri, cols, sel, args, "date DESC")?.use { c ->
            while (c.moveToNext()) {
                if (list.size >= limit) {
                    more = true
                    break
                }
                list.add(item(c, withName = false))
            }
        }
        list.reverse()
        return JSONArray(list) to more
    }

    /** Messages with id > since, oldest first. */
    fun since(since: Long, limit: Int): JSONArray {
        val arr = JSONArray()
        cr.query(uri, cols, "_id>? AND type!=3", arrayOf(since.toString()), "_id ASC")?.use { c ->
            while (c.moveToNext() && arr.length() < limit) arr.put(item(c))
        }
        return arr
    }

    fun contacts(): JSONArray {
        class C(val id: Long, val name: String, val fav: Boolean) {
            val phones = JSONArray()
            val seen = HashSet<String>()
        }

        val map = LinkedHashMap<Long, C>()
        try {
            cr.query(
                Phone.CONTENT_URI,
                arrayOf(Phone.CONTACT_ID, Phone.DISPLAY_NAME, Phone.NUMBER, Phone.TYPE, Phone.LABEL, Phone.STARRED),
                null, null, "${Phone.DISPLAY_NAME} COLLATE LOCALIZED ASC"
            )?.use { c ->
                while (c.moveToNext()) {
                    val id = c.getLong(0)
                    val name = c.getString(1) ?: continue
                    val num = c.getString(2) ?: continue
                    val k = map.getOrPut(id) { C(id, name, c.getInt(5) == 1) }
                    val digits = num.filter { it.isDigit() }.takeLast(10)
                    if (!k.seen.add(digits)) continue
                    val label = Phone.getTypeLabel(ctx.resources, c.getInt(3), c.getString(4)).toString()
                    k.phones.put(JSONObject().put("n", num).put("l", label))
                }
            }
        } catch (e: SecurityException) {
            L.w("contacts permission missing")
        }
        val arr = JSONArray()
        map.values.forEach { arr.put(JSONObject().put("id", it.id).put("name", it.name).put("fav", it.fav).put("phones", it.phones)) }
        return arr
    }

    fun sims(): JSONArray {
        val arr = JSONArray()
        try {
            val sm = ctx.getSystemService(SubscriptionManager::class.java)
            sm.activeSubscriptionInfoList?.forEach { s ->
                arr.put(
                    JSONObject()
                        .put("id", s.subscriptionId)
                        .put("slot", s.simSlotIndex)
                        .put("name", s.displayName?.toString() ?: "SIM ${s.simSlotIndex + 1}")
                        .put("carrier", s.carrierName?.toString() ?: "")
                        .put("signal", signal(s.subscriptionId))
                )
            }
        } catch (e: SecurityException) {
            L.w("phone state permission missing")
        }
        return arr
    }

    /** Signal bars 0..4 of one SIM, -1 when unknown. */
    private fun signal(subId: Int): Int = try {
        val tm = ctx.getSystemService(android.telephony.TelephonyManager::class.java).createForSubscriptionId(subId)
        tm.signalStrength?.level ?: -1
    } catch (e: Exception) {
        -1
    }

    // ---- sending ----

    private class Pending(var remaining: Int, val done: (Boolean, String?) -> Unit) {
        var error: String? = null
        var finished = false
    }

    private val pending = ConcurrentHashMap<Long, Pending>()
    private val nextToken = AtomicLong(System.currentTimeMillis() % 100_000)
    private val main = Handler(Looper.getMainLooper())

    private val sentReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            val token = i.getLongExtra("token", -1)
            val p = pending[token] ?: return
            val code = resultCode
            synchronized(p) {
                if (p.finished) return
                p.remaining--
                if (code != Activity.RESULT_OK && p.error == null) p.error = errorText(code)
                if (p.remaining <= 0) {
                    p.finished = true
                    pending.remove(token)
                    p.done(p.error == null, p.error)
                }
            }
        }
    }

    fun register() {
        ctx.registerReceiver(sentReceiver, IntentFilter(ACTION_SENT), Context.RECEIVER_NOT_EXPORTED)
    }

    fun unregister() {
        try { ctx.unregisterReceiver(sentReceiver) } catch (_: Exception) {}
    }

    private fun errorText(code: Int) = when (code) {
        SmsManager.RESULT_ERROR_GENERIC_FAILURE -> "Send failed"
        SmsManager.RESULT_ERROR_RADIO_OFF -> "Radio is off"
        SmsManager.RESULT_ERROR_NULL_PDU -> "Send failed (PDU)"
        SmsManager.RESULT_ERROR_NO_SERVICE -> "No service"
        else -> "Send failed ($code)"
    }

    private fun pickSub(requested: Int): Int {
        if (requested >= 0) return requested
        val def = SubscriptionManager.getDefaultSmsSubscriptionId()
        if (def >= 0) return def
        return try {
            ctx.getSystemService(SubscriptionManager::class.java)
                .activeSubscriptionInfoList?.firstOrNull()?.subscriptionId ?: -1
        } catch (e: SecurityException) {
            -1
        }
    }

    fun send(to: String, body: String, sub: Int, done: (Boolean, String?) -> Unit) {
        val sid = pickSub(sub)
        val base = ctx.getSystemService(SmsManager::class.java)
        val mgr = if (sid >= 0) base.createForSubscriptionId(sid) else base
        val parts = mgr.divideMessage(body)
        val token = nextToken.incrementAndGet()
        val p = Pending(parts.size, done)
        pending[token] = p
        val intents = ArrayList<PendingIntent>()
        for (i in parts.indices) {
            val intent = Intent(ACTION_SENT).setPackage(ctx.packageName).putExtra("token", token)
            val req = ((token % 100_000) * 64 + i).toInt()
            intents.add(PendingIntent.getBroadcast(ctx, req, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
        }
        try {
            if (parts.size <= 1) mgr.sendTextMessage(to, null, body, intents[0], null)
            else mgr.sendMultipartTextMessage(to, null, parts, intents, null)
            L.i("SMS queued to ${mask(to)} (${parts.size} part(s), sub $sid)")
        } catch (e: Exception) {
            L.e("SMS send", e)
            pending.remove(token)
            done(false, e.message ?: "Send failed")
            return
        }
        main.postDelayed({
            synchronized(p) {
                if (!p.finished) {
                    p.finished = true
                    pending.remove(token)
                    p.done(false, "No answer from the network")
                }
            }
        }, 120_000)
    }

    companion object {
        const val ACTION_SENT = "com.fregister.android.SMS_SENT"
        fun mask(n: String) = if (n.length > 4) "…" + n.takeLast(4) else n
    }
}
