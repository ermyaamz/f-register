package com.fregister.android

import android.content.Context
import android.util.Base64
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.security.spec.PKCS8EncodedKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Crypto that must match iOS CryptoKit byte for byte:
 * P-256 keys in X9.63 form (65 bytes), ECDH -> 32-byte x coordinate,
 * HKDF-SHA256, AES-256-GCM with a 12-byte nonce = 4 zero bytes + 8-byte big-endian counter.
 */
object Crypto {
    private val rng = SecureRandom()

    private val ecParams: ECParameterSpec by lazy {
        val ap = AlgorithmParameters.getInstance("EC")
        ap.init(ECGenParameterSpec("secp256r1"))
        ap.getParameterSpec(ECParameterSpec::class.java)
    }

    class Identity(val priv: PrivateKey, val pub: ECPublicKey) {
        val pubBytes: ByteArray = encodePub(pub)
    }

    /** Long-term identity key of this phone, created once. */
    fun identity(ctx: Context): Identity {
        val p = ctx.getSharedPreferences("identity", Context.MODE_PRIVATE)
        val privB64 = p.getString("priv", null)
        val pubB64 = p.getString("pub", null)
        if (privB64 != null && pubB64 != null) {
            val priv = KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(b64d(privB64)))
            return Identity(priv, decodePub(b64d(pubB64)))
        }
        val g = KeyPairGenerator.getInstance("EC")
        g.initialize(ECGenParameterSpec("secp256r1"), rng)
        val kp = g.generateKeyPair()
        val pub = kp.public as ECPublicKey
        p.edit().putString("priv", b64(kp.private.encoded)).putString("pub", b64(encodePub(pub))).apply()
        return Identity(kp.private, pub)
    }

    fun encodePub(k: ECPublicKey): ByteArray {
        val out = ByteArray(65)
        out[0] = 4
        fixed32(k.w.affineX).copyInto(out, 1)
        fixed32(k.w.affineY).copyInto(out, 33)
        return out
    }

    private fun fixed32(v: BigInteger): ByteArray {
        val b = v.toByteArray()
        return when {
            b.size == 32 -> b
            b.size > 32 -> b.copyOfRange(b.size - 32, b.size)
            else -> ByteArray(32 - b.size) + b
        }
    }

    fun decodePub(b: ByteArray): ECPublicKey {
        require(b.size == 65 && b[0] == 4.toByte()) { "bad public key" }
        val x = BigInteger(1, b.copyOfRange(1, 33))
        val y = BigInteger(1, b.copyOfRange(33, 65))
        return KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(ECPoint(x, y), ecParams)) as ECPublicKey
    }

    fun ecdh(priv: PrivateKey, pub: PublicKey): ByteArray {
        val ka = KeyAgreement.getInstance("ECDH")
        ka.init(priv)
        ka.doPhase(pub, true)
        return ka.generateSecret()
    }

    private fun hmac(key: ByteArray, data: ByteArray): ByteArray {
        val m = Mac.getInstance("HmacSHA256")
        m.init(SecretKeySpec(key, "HmacSHA256"))
        return m.doFinal(data)
    }

    fun hkdf(ikm: ByteArray, salt: ByteArray, info: ByteArray, len: Int = 32): ByteArray {
        val prk = hmac(salt, ikm)
        val out = ByteArrayOutputStream()
        var t = ByteArray(0)
        var i = 1
        while (out.size() < len) {
            t = hmac(prk, t + info + byteArrayOf(i.toByte()))
            out.write(t)
            i++
        }
        return out.toByteArray().copyOf(len)
    }

    fun sha256(vararg parts: ByteArray): ByteArray {
        val d = MessageDigest.getInstance("SHA-256")
        parts.forEach { d.update(it) }
        return d.digest()
    }

    fun random(n: Int) = ByteArray(n).also { rng.nextBytes(it) }

    /** iPhone commits to its nonce before seeing ours, so nobody can grind the 6-digit code. */
    fun commit(pkI: ByteArray, nI: ByteArray) = sha256("FREG-C".toByteArray(), pkI, nI)

    /** 6-digit code both phones show while pairing. */
    fun sas(pkI: ByteArray, pkA: ByteArray, nI: ByteArray, nA: ByteArray): String {
        val h = sha256("FREG-SAS".toByteArray(), pkI, pkA, nI, nA)
        var v = 0L
        for (i in 0 until 4) v = (v shl 8) or (h[i].toLong() and 0xff)
        return "%06d".format(v % 1_000_000)
    }

    private fun nonce(counter: Long): ByteArray {
        val n = ByteArray(12)
        for (i in 0 until 8) n[4 + i] = (counter ushr (56 - 8 * i)).toByte()
        return n
    }

    fun seal(key: ByteArray, counter: Long, plain: ByteArray): ByteArray {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce(counter)))
        return c.doFinal(plain)
    }

    fun open(key: ByteArray, counter: Long, sealed: ByteArray): ByteArray {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce(counter)))
        return c.doFinal(sealed)
    }

    fun b64(b: ByteArray): String = Base64.encodeToString(b, Base64.NO_WRAP)
    fun b64d(s: String): ByteArray = Base64.decode(s, Base64.DEFAULT)
}

/** The one iPhone this phone trusts. */
class Trust(ctx: Context) {
    private val p = ctx.getSharedPreferences("trust", Context.MODE_PRIVATE)

    fun isTrusted(pk: ByteArray): Boolean =
        p.getString("pk", null)?.let { Crypto.b64d(it).contentEquals(pk) } ?: false

    fun set(pk: ByteArray, name: String) {
        p.edit().putString("pk", Crypto.b64(pk)).putString("name", name).apply()
    }

    fun clear() = p.edit().clear().apply()

    val name: String? get() = p.getString("name", null)
    val hasAny: Boolean get() = p.contains("pk")
}
