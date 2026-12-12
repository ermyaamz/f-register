package app.tether.client.screens

import org.robolectric.RobolectricTestRunner
import java.io.InputStream
import java.io.OutputStream
import java.security.Key
import java.security.KeyStoreSpi
import java.security.Provider
import java.security.Security
import java.security.cert.Certificate
import java.util.Collections
import java.util.Date
import java.util.Enumeration

/**
 * Robolectric runner for the screen tests. The JVM has no "AndroidKeyStore", which `Identity` opens for the client's key;
 * this installs an empty one (no key generator), so `Identity` falls back to its software key as on a phone whose
 * Keystore cannot do ECDH. Nothing else differs from [RobolectricTestRunner].
 */
class ScreenRunner(klass: Class<*>) : RobolectricTestRunner(klass) {
    init { EmptyAndroidKeyStore.install() }
}

class EmptyAndroidKeyStore : KeyStoreSpi() {
    override fun engineGetKey(alias: String?, password: CharArray?): Key? = null
    override fun engineGetCertificateChain(alias: String?): Array<Certificate>? = null
    override fun engineGetCertificate(alias: String?): Certificate? = null
    override fun engineGetCreationDate(alias: String?): Date? = null
    override fun engineSetKeyEntry(alias: String?, key: Key?, password: CharArray?, chain: Array<out Certificate>?) =
        throw UnsupportedOperationException()
    override fun engineSetKeyEntry(alias: String?, key: ByteArray?, chain: Array<out Certificate>?) =
        throw UnsupportedOperationException()
    override fun engineSetCertificateEntry(alias: String?, cert: Certificate?) = throw UnsupportedOperationException()
    override fun engineDeleteEntry(alias: String?) {}
    override fun engineAliases(): Enumeration<String> = Collections.emptyEnumeration()
    override fun engineContainsAlias(alias: String?) = false
    override fun engineSize() = 0
    override fun engineIsKeyEntry(alias: String?) = false
    override fun engineIsCertificateEntry(alias: String?) = false
    override fun engineGetCertificateAlias(cert: Certificate?): String? = null
    override fun engineStore(stream: OutputStream?, password: CharArray?) {}
    override fun engineLoad(stream: InputStream?, password: CharArray?) {}

    companion object {
        @Synchronized fun install() {
            if (Security.getProvider("AndroidKeyStore") != null) return
            Security.addProvider(object : Provider("AndroidKeyStore", 1.0, "empty Android Keystore for JVM tests") {
                init { put("KeyStore.AndroidKeyStore", EmptyAndroidKeyStore::class.java.name) }
            })
        }
    }
}
