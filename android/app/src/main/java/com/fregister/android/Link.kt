package com.fregister.android

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.zip.Deflater
import java.util.zip.Inflater

/**
 * Protocol for one iPhone connection.
 *
 * Record = [kind][body]. kind 1 = plain JSON (handshake only), kind 2 = sealed:
 * [8-byte counter][AES-GCM ciphertext+tag]. Sealed plaintext = [0|1][JSON or raw-DEFLATE JSON].
 *
 * Handshake: iPhone hello {pk, c=commit(nI), pair} -> our hello {pk, nA, mode} -> iPhone reveal {nI}.
 * Keys: HKDF(ECDH, salt nI||nA, "FREG v1 i2a" / "FREG v1 a2i").
 * Pairing: both show the 6-digit code, both users confirm, confirmations travel sealed.
 */
class Link(
    val id: String,
    private val ident: Crypto.Identity,
    private val trust: Trust,
    private val deviceName: String,
    private val out: (ByteArray) -> Unit,
    private val host: Host,
) {
    interface Host {
        fun pairingAllowed(): Boolean
        fun showSas(link: Link, code: String)
        fun onSession(link: Link, newlyPaired: Boolean)
        fun onMessage(link: Link, msg: JSONObject)
        fun onClosed(link: Link, reason: String)
    }

    enum class State { HELLO, REVEAL, PAIRING, SESSION, CLOSED }

    @Volatile
    var state = State.HELLO
        private set
    var peerName = "iPhone"
        private set
    var sas: String? = null
        private set

    private var pkI: ByteArray? = null
    private var commitI: ByteArray? = null
    private val nA = Crypto.random(16)
    private var pairMode = false
    private var kTx: ByteArray? = null
    private var kRx: ByteArray? = null
    private var txCounter = 0L
    private var rxCounter = -1L
    private var localOk = false
    private var remoteOk = false

    @Synchronized
    fun onRecord(rec: ByteArray) {
        if (rec.isEmpty() || state == State.CLOSED) return
        try {
            when (rec[0].toInt()) {
                1 -> onPlain(JSONObject(String(rec, 1, rec.size - 1, Charsets.UTF_8)))
                2 -> onSealed(rec)
                else -> L.w("link: unknown record kind ${rec[0]}")
            }
        } catch (e: Exception) {
            L.e("link: bad record", e)
            fail("protocol error")
        }
    }

    private fun onPlain(m: JSONObject) {
        when (m.optString("t")) {
            "hello" -> {
                if (state != State.HELLO) return fail("unexpected hello")
                if (m.optInt("v") != 1) return fail("protocol version ${m.optInt("v")}")
                val pk = Crypto.b64d(m.getString("pk"))
                Crypto.decodePub(pk)
                pkI = pk
                commitI = Crypto.b64d(m.getString("c"))
                peerName = m.optString("name", "iPhone").ifBlank { "iPhone" }
                val trusted = trust.isTrusted(pk)
                pairMode = m.optBoolean("pair", false) || !trusted
                if (pairMode && !host.pairingAllowed()) {
                    sendPlain(JSONObject().put("t", "reject").put("reason", "not_paired"))
                    return fail("$peerName is not paired (tap Pair iPhone first)")
                }
                sendPlain(
                    JSONObject().put("t", "hello").put("v", 1)
                        .put("pk", Crypto.b64(ident.pubBytes))
                        .put("n", Crypto.b64(nA))
                        .put("mode", if (pairMode) "pair" else "trusted")
                        .put("name", deviceName)
                )
                state = State.REVEAL
            }

            "reveal" -> {
                if (state != State.REVEAL) return fail("unexpected reveal")
                val pk = pkI!!
                val nI = Crypto.b64d(m.getString("n"))
                if (nI.size != 16 || !Crypto.commit(pk, nI).contentEquals(commitI)) return fail("commitment mismatch")
                val shared = Crypto.ecdh(ident.priv, Crypto.decodePub(pk))
                val salt = nI + nA
                kRx = Crypto.hkdf(shared, salt, "FREG v1 i2a".toByteArray())
                kTx = Crypto.hkdf(shared, salt, "FREG v1 a2i".toByteArray())
                if (pairMode) {
                    state = State.PAIRING
                    val code = Crypto.sas(pk, ident.pubBytes, nI, nA)
                    sas = code
                    L.i("pairing with $peerName, code $code")
                    host.showSas(this, code)
                } else {
                    state = State.SESSION
                    L.i("session with $peerName")
                    host.onSession(this, false)
                }
            }

            else -> L.w("link: unknown plain message ${m.optString("t")}")
        }
    }

    private fun onSealed(rec: ByteArray) {
        val key = kRx ?: return fail("sealed record before keys")
        if (rec.size < 1 + 8 + 16) return fail("short record")
        var ctr = 0L
        for (i in 1..8) ctr = (ctr shl 8) or (rec[i].toLong() and 0xff)
        if (ctr <= rxCounter) return fail("replayed record")
        val plain = Crypto.open(key, ctr, rec.copyOfRange(9, rec.size))
        rxCounter = ctr
        val m = JSONObject(unpack(plain))
        when (state) {
            State.PAIRING -> {
                if (m.optString("t") != "pair_confirm") return
                if (!m.optBoolean("ok")) return fail("pairing cancelled on iPhone")
                remoteOk = true
                finishPairing()
            }
            State.SESSION -> host.onMessage(this, m)
            else -> Unit
        }
    }

    /** Called when the user taps Confirm / Cancel on this phone. */
    @Synchronized
    fun userConfirm(ok: Boolean) {
        if (state != State.PAIRING) return
        send(JSONObject().put("t", "pair_confirm").put("ok", ok))
        if (!ok) return fail("pairing cancelled")
        localOk = true
        finishPairing()
    }

    private fun finishPairing() {
        if (!localOk || !remoteOk) return
        trust.set(pkI!!, peerName)
        state = State.SESSION
        L.i("paired with $peerName")
        host.onSession(this, true)
    }

    @Synchronized
    fun send(m: JSONObject): Boolean {
        val key = kTx ?: return false
        if (state != State.SESSION && state != State.PAIRING) return false
        val sealed = Crypto.seal(key, txCounter, pack(m.toString()))
        val rec = ByteArray(9 + sealed.size)
        rec[0] = 2
        for (i in 0 until 8) rec[1 + i] = (txCounter ushr (56 - 8 * i)).toByte()
        sealed.copyInto(rec, 9)
        txCounter++
        out(rec)
        return true
    }

    private fun sendPlain(m: JSONObject) = out(byteArrayOf(1) + m.toString().toByteArray(Charsets.UTF_8))

    private fun fail(reason: String) {
        if (state == State.CLOSED) return
        L.w("link closed: $reason")
        state = State.CLOSED
        host.onClosed(this, reason)
    }

    /** Transport went away. */
    @Synchronized
    fun markClosed() {
        state = State.CLOSED
    }

    companion object {
        fun pack(json: String): ByteArray {
            val raw = json.toByteArray(Charsets.UTF_8)
            if (raw.size < 256) return byteArrayOf(0) + raw
            val d = Deflater(Deflater.BEST_COMPRESSION, true)
            d.setInput(raw)
            d.finish()
            val bos = ByteArrayOutputStream(raw.size / 2 + 16)
            bos.write(1)
            val buf = ByteArray(8192)
            while (!d.finished()) {
                val n = d.deflate(buf)
                bos.write(buf, 0, n)
            }
            d.end()
            return bos.toByteArray()
        }

        fun unpack(p: ByteArray): String {
            if (p[0].toInt() == 0) return String(p, 1, p.size - 1, Charsets.UTF_8)
            val inf = Inflater(true)
            inf.setInput(p, 1, p.size - 1)
            val bos = ByteArrayOutputStream(p.size * 4)
            val buf = ByteArray(8192)
            while (!inf.finished()) {
                val n = inf.inflate(buf)
                if (n == 0 && (inf.needsInput() || inf.needsDictionary())) break
                bos.write(buf, 0, n)
            }
            inf.end()
            return String(bos.toByteArray(), Charsets.UTF_8)
        }
    }
}
