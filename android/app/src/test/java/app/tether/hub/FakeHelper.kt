package app.tether.hub

import app.tether.TetherApp
import app.tether.helper.HelperAuth
import org.json.JSONObject
import org.robolectric.util.ReflectionHelpers
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.security.SecureRandom
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The shell helper as the app's HelperBridge meets it (protocol §6): it listens on the bridge's port, proves it knows
 * the bridge's token (mutual challenge-response), says HELLO from the installed APK, and answers NET requests with a
 * network state that follows the switches it is asked to flip. Every request body is kept in [net], so a test can
 * check what the app asked the helper to change.
 */
class FakeHelper(private val app: TetherApp) {
    val net = CopyOnWriteArrayList<JSONObject>()
    val state = JSONObject().put("data", true).put("hotspot", false).put("bt", false).put("airplane", false)
        .put("dataSub", Phone.SUB_A).put("vpn", false).put("can", JSONObject().put("hotspot", true).put("bt", true))
    private val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))

    fun start(): FakeHelper {
        val bridge = app.hub.helper
        ReflectionHelpers.setField(bridge, "port", server.localPort)
        val token = ReflectionHelpers.getField<String>(bridge, "token")
        Thread({
            runCatching {
                val s = server.accept()
                val input = DataInputStream(s.getInputStream()); val o = DataOutputStream(s.getOutputStream())
                val proof = HelperAuth.helperVerify(input, o, token, ByteArray(16).also { SecureRandom().nextBytes(it) }) ?: return@Thread
                HelperAuth.writeProof(o, proof)
                frame(o, 1, JSONObject().put("pid", 1).put("uid", 2000).put("apk", app.applicationInfo.sourceDir))
                while (true) {
                    val type = input.readUnsignedByte(); val len = input.readInt()
                    val p = ByteArray(len).also { input.readFully(it) }
                    if (type == 11) {   // NET: flip what is asked, answer the state
                        val req = JSONObject(String(p)); net += req
                        if (req.has("what")) when (val w = req.getString("what")) {
                            "dataSub" -> state.put("dataSub", req.getInt("sub"))
                            "rat" -> state.put("rat", JSONObject().put("${req.getInt("slot")}", req.getString("mode")))
                            else -> state.put(w, req.getBoolean("on"))
                        }
                        frame(o, 6, JSONObject().put("net", JSONObject(state.toString())))
                    }
                }
            }
        }, "fake-helper").apply { isDaemon = true }.start()
        return this
    }

    /** The requests that asked for a change (a read carries no `what`). */
    fun changes() = net.filter { it.has("what") }

    private fun frame(o: DataOutputStream, type: Int, b: JSONObject) {
        val bytes = b.toString().toByteArray()
        synchronized(o) { o.writeByte(type); o.writeInt(bytes.size); o.write(bytes); o.flush() }
    }

    fun stop() = runCatching { server.close() }
}
