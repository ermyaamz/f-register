package app.tether.helper

import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.telephony.PhoneStateListener
import android.telephony.PreciseCallState
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The network's view of the phone's calls: Android's precise call state (DIALING, ALERTING = the far end rings,
 * ACTIVE, …), which Telecom does not give apps (it says "dialing" from the tap until the answer). The app maps ALERTING
 * onto the outgoing call's `call.state` (`alerting`, protocol §5), so clients start their ringback when a real phone
 * would; the helper reports each change of a SIM's foreground call as INFO `{precise: {sub, fg, bg, ringing}}` (§6).
 *
 * Needs READ_PRECISE_PHONE_STATE, which the shell user has. Registered straight with the telephony registry (as
 * TelephonyManager would, but TelephonyManager needs a service registry only zygote-started apps have), once per active
 * SIM, with a PhoneStateListener's callback binder on every Android version: the newer TelephonyCallback's
 * PreciseCallStateListener is a system-API interface the public SDK leaves out, so no class here could implement it,
 * while Android 12+ still delivers the old listener's precise call state through the same registry. Anything refused
 * or missing only leaves the status's `err` set: clients then fall back to their timed ringback.
 */
object PreciseCalls {
    /** TelephonyCallback.EVENT_PRECISE_CALL_STATE_CHANGED: the registry's event on Android 12+. */
    const val EVENT_PRECISE_CALL_STATE = 12
    /** PhoneStateListener.LISTEN_PRECISE_CALL_STATE: the registry's event mask before Android 12. */
    const val LISTEN_PRECISE_CALL_STATE = 0x00000800

    /** PreciseCallState's PRECISE_CALL_STATE_* values (system API) as the wire names. */
    fun name(state: Int): String = when (state) {
        0 -> "idle"; 1 -> "active"; 2 -> "holding"; 3 -> "dialing"; 4 -> "alerting"; 5 -> "incoming"; 6 -> "waiting"
        7 -> "disconnected"; 8 -> "disconnecting"
        else -> "unknown"
    }

    /** The last foreground state per SIM: a report only when it changed. */
    class Tracker {
        private val last = HashMap<Int, String>()
        @Synchronized fun change(sub: Int, fg: Int, bg: Int, ringing: Int): JSONObject? {
            val f = name(fg)
            if (last.put(sub, f) == f) return null
            return JSONObject().put("sub", sub).put("fg", f).put("bg", name(bg)).put("ringing", name(ringing))
        }
        @Synchronized fun forget(sub: Int) { last.remove(sub) }
    }

    /** A parameter of the registry's listen method, by its type. */
    enum class Param { BOOL, INT, STRING, INTS, CALLBACK }

    fun paramOf(type: Class<*>): Param = when (type) {
        Boolean::class.javaPrimitiveType, Boolean::class.javaObjectType -> Param.BOOL
        Int::class.javaPrimitiveType, Int::class.javaObjectType -> Param.INT
        String::class.java -> Param.STRING
        IntArray::class.java -> Param.INTS
        else -> Param.CALLBACK
    }

    /**
     * Arguments for ITelephonyRegistry's listen method of this Android version, from its parameter list:
     * `listenWithEventList([renounceFine, renounceCoarse,] subId, pkg, featureId, callback, int[] events, notifyNow)` on
     * 12+ and `listenForSubscriber(subId, pkg, [featureId,] callback, int events, notifyNow)` before. Location access is
     * renounced (never needed), the current state comes at once (`notifyNow`); [on] false unregisters (no events).
     */
    fun listenArgs(params: List<Param>, sub: Int, pkg: String, callback: Any, on: Boolean): Array<Any?> {
        var ints = 0
        var strings = 0
        return Array(params.size) { i ->
            when (params[i]) {
                Param.BOOL -> if (i == params.lastIndex) on else true
                Param.INT -> if (ints++ == 0) sub else if (on) LISTEN_PRECISE_CALL_STATE else 0
                Param.STRING -> if (strings++ == 0) pkg else null
                Param.INTS -> if (on) intArrayOf(EVENT_PRECISE_CALL_STATE) else IntArray(0)
                Param.CALLBACK -> callback
            }
        }
    }

    private val tracker = Tracker()
    private var thread: HandlerThread? = null
    private val listeners = HashMap<Int, PhoneStateListener>()
    @Volatile private var report: (JSONObject) -> Unit = {}
    @Volatile private var status: JSONObject = JSONObject().put("listening", JSONArray())
    private val firstDone = CountDownLatch(1)

    /** For HELLO: `{listening: [subs], err?}`, waiting up to [waitMs] for the first registration to finish. */
    fun status(waitMs: Long = 0): JSONObject {
        if (waitMs > 0) runCatching { firstDone.await(waitMs, TimeUnit.MILLISECONDS) }
        return status
    }

    /**
     * Listens on every active SIM, again for SIMs that changed since the last call; [onChange] gets every change of a
     * SIM's foreground call. Never throws: what failed is in the returned status.
     */
    @Synchronized fun ensure(onChange: (JSONObject) -> Unit): JSONObject {
        report = onChange
        val errs = ArrayList<String>()
        val subs = try { activeSubs() } catch (t: Throwable) { errs += "SIMs: ${CallAudio.describe(t)}"; null }
        if (subs != null) {
            for (gone in listeners.keys - subs.toSet()) {
                listeners.remove(gone)?.let { l -> runCatching { register(gone, l, on = false) } }
                tracker.forget(gone)
            }
            for (sub in subs.filter { it !in listeners }) {
                try { listeners[sub] = listen(sub) } catch (t: Throwable) { errs += "SIM $sub: ${CallAudio.describe(t)}" }
            }
        }
        val next = JSONObject().put("listening", JSONArray(listeners.keys.sorted())).apply { if (errs.isNotEmpty()) put("err", errs.joinToString("; ")) }
        if (next.toString() != status.toString()) ShellEnv.log("precise call state: $next")
        status = next
        firstDone.countDown()
        return next
    }

    /** Active subscription ids, straight from the subscription service (SubscriptionManager needs zygote's registry). */
    private fun activeSubs(): List<Int> {
        val isub = Class.forName("com.android.internal.telephony.ISub\$Stub").getMethod("asInterface", IBinder::class.java)
            .invoke(null, service("isub"))
        // getActiveSubIdList(visibleOnly) on 11+, without the argument before.
        val m = isub.javaClass.methods.filter { it.name == "getActiveSubIdList" }.minByOrNull { it.parameterTypes.size }
            ?: error("no getActiveSubIdList")
        val ids = (if (m.parameterTypes.isEmpty()) m.invoke(isub) else m.invoke(isub, false)) as IntArray
        return ids.toList()
    }

    private fun service(name: String): IBinder = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java)
        .invoke(null, name) as? IBinder ?: error("no $name service")

    private fun listen(sub: Int): PhoneStateListener {
        val t = thread ?: HandlerThread("precise-calls").also { it.start(); thread = it }
        // PhoneStateListener() delivers its callbacks on the looper of the thread that creates it.
        val made = arrayOfNulls<Any>(1)
        val done = CountDownLatch(1)
        Handler(t.looper).post { made[0] = try { Listener(sub) } catch (e: Throwable) { e }; done.countDown() }
        if (!done.await(2, TimeUnit.SECONDS)) error("listener not created")
        val l = made[0] as? PhoneStateListener ?: throw (made[0] as? Throwable ?: IllegalStateException("listener not created"))
        register(sub, l, on = true)
        return l
    }

    private fun register(sub: Int, l: PhoneStateListener, on: Boolean) {
        val reg = Class.forName("com.android.internal.telephony.ITelephonyRegistry\$Stub").getMethod("asInterface", IBinder::class.java)
            .invoke(null, service("telephony.registry"))
        val callback = PhoneStateListener::class.java.getDeclaredField("callback").apply { isAccessible = true }.get(l)
            ?: error("listener without a callback")
        val methods = reg.javaClass.methods
        val m = (methods.filter { it.name == "listenWithEventList" }.ifEmpty { methods.filter { it.name == "listenForSubscriber" } })
            .maxByOrNull { it.parameterTypes.size } ?: error("no listen method in the telephony registry")
        m.invoke(reg, *listenArgs(m.parameterTypes.map(::paramOf), sub, ShellEnv.SHELL_PACKAGE, callback, on))
    }

    @Suppress("DEPRECATION")
    private class Listener(private val sub: Int) : PhoneStateListener() {
        /** Android's callback (a system API of PhoneStateListener, so no `override`: the public SDK does not declare it). */
        @Suppress("unused")
        fun onPreciseCallStateChanged(state: PreciseCallState) {
            try {
                tracker.change(sub, state.foregroundCallState, state.backgroundCallState, state.ringingCallState)?.let { report(it) }
            } catch (t: Throwable) {
                ShellEnv.log("precise call state: ${CallAudio.describe(t)}")
            }
        }
    }
}
