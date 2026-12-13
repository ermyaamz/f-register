package app.tether.helper

import org.json.JSONObject
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit

/**
 * Network switches the iPhone can flip from the Link tab: mobile data, the Wi-Fi hotspot and Bluetooth
 * tethering. The shell user holds MODIFY_PHONE_STATE and TETHER_PRIVILEGED, so the helper can do what the
 * quick-settings tiles do.
 */
object Net {
    private const val TETHERING_WIFI = 0
    private const val TETHERING_BLUETOOTH = 2

    private fun sh(vararg cmd: String): String = try {
        val p = ProcessBuilder(*cmd).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        p.waitFor(10, TimeUnit.SECONDS)
        out.trim()
    } catch (t: Throwable) { "" }

    fun state(): JSONObject {
        val o = JSONObject()
        val dataSub = dataSub()
        o.put("data", dataOn(dataSub))
        // Which SIM carries mobile data (subscription id, as in the status message's sims[].sub).
        o.put("dataSub", dataSub)
        // "Tether state:" lists every tetherable interface with its state machine state.
        val teth = sh("dumpsys", "tethering")
        val block = parseTetherBlock(teth)
        o.put("hotspot", isTethered(block, "swlan", "softap", "ap_br", "wlan"))
        o.put("bt", isBluetoothTetheringOn(sh("dumpsys", "bluetooth_manager"), block))
        // Downstream interfaces currently tethered (the app's share proxy listens on these only).
        o.put("tethered", org.json.JSONArray(tetheredInterfaces(block)))
        // A VPN is up: a tun interface exists (only VPN apps create them; "tunl0" is the kernel's IP-in-IP device).
        o.put("vpn", java.io.File("/sys/class/net").list()?.let(::vpnUp) == true)
        o.put("airplane", sh("settings", "get", "global", "airplane_mode_on") == "1")
        // What this phone can tether at all (the iPhone hides switches it lacks). "tetherable…Regexs: []" means no;
        // a missing line (unknown dumpsys format) counts as yes. Before Android 11 the switches cannot work (see tether).
        fun can(key: String) = android.os.Build.VERSION.SDK_INT >= 30 && canTether(teth, key)
        o.put("can", org.json.JSONObject().put("hotspot", can("tetherableWifiRegexs")).put("bt", can("tetherableBluetoothRegexs")))
        o.put("rat", org.json.JSONArray((0..1).mapNotNull { slot -> ratOf(slot)?.let { org.json.JSONObject().put("slot", slot).put("mode", it) } }))
        return o
    }

    /** The interfaces of [tetherBlock] in `TetheredState` (the downstream interfaces the share proxy listens on). */
    internal fun tetheredInterfaces(tetherBlock: List<String>): List<String> =
        tetherBlock.filter { "TetheredState" in it }.map { it.trim().substringBefore(" ") }

    /** Whether the interface names in /sys/class/net show a VPN: a `tun<n>` device (not the kernel's `tunl0`). */
    internal fun vpnUp(interfaces: Array<String>): Boolean = interfaces.any { Regex("tun\\d+").matches(it) }

    /**
     * Whether `dumpsys tethering` ([teth]) lets this phone tether by [key] (`tetherableWifiRegexs`,
     * `tetherableBluetoothRegexs`): "[]" or an empty value means no; a missing line (unknown format) counts as yes.
     */
    internal fun canTether(teth: String, key: String): Boolean = teth.lineSequence().firstOrNull { it.trim().startsWith("$key:") }
        ?.substringAfter(":")?.trim()?.let { it != "[]" && it.isNotEmpty() } ?: true

    /** Extracts interface state lines from `dumpsys tethering` under `Tether state:`. */
    internal fun parseTetherBlock(teth: String): List<String> =
        teth.substringAfter("Tether state:", "").lineSequence().drop(1)
            .takeWhile { it.startsWith("    ") }
            .filter { " - " in it && "State" in it.substringAfter(" - ").substringBefore(" ") }
            .toList()

    /** True when any interface matching [prefixes] is in `TetheredState`. */
    internal fun isTethered(block: List<String>, vararg prefixes: String): Boolean = block.any { l ->
        val iface = l.trim().substringBefore(" ")
        prefixes.any { iface.startsWith(it) } && "TetheredState" in l
    }

    /** True when Bluetooth PAN tethering is active according to `dumpsys bluetooth_manager` or `dumpsys tethering`. */
    internal fun isBluetoothTetheringOn(btManagerDump: String, tetherBlock: List<String>): Boolean {
        val panOn = btManagerDump.lineSequence().any { line ->
            ("mTetherOn" in line || "isTetheringOn" in line) && line.contains("true", ignoreCase = true)
        }
        return panOn || isTethered(tetherBlock, "bt-pan", "bnep", "pan")
    }

    /**
     * The SIM that carries mobile data (subscription id, -1 when unknown). The static SubscriptionManager getter answers
     * -1 in this process: the setting first, else the subscription service.
     */
    fun dataSub(): Int = sh("settings", "get", "global", "multi_sim_data_call").toIntOrNull()?.takeIf { it >= 0 }
        ?: runCatching {
            val binder = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java).invoke(null, "isub")
            val isub = Class.forName("com.android.internal.telephony.ISub\$Stub")
                .getMethod("asInterface", android.os.IBinder::class.java).invoke(null, binder)
            isub.javaClass.getMethod("getDefaultDataSubId").invoke(isub) as Int
        }.getOrNull()?.takeIf { it >= 0 } ?: -1

    /** Whether mobile data is on for [sub] (the data SIM): see [DataState.decide] (issue #14). */
    fun dataOn(sub: Int = dataSub()): Boolean = DataState.decide(
        telephony = userDataEnabled(sub),
        perSub = DataState.subKey(sub)?.let { sh("settings", "get", "global", it) },
        global = sh("settings", "get", "global", "mobile_data"))

    /** Every source [dataOn] reads, for `HelperMain net` (checking a phone whose switch shows the wrong state). */
    fun dataSources(sub: Int = dataSub()): String = "data SIM $sub: phone service ${userDataEnabled(sub)}, " +
        "${DataState.subKey(sub)}=${DataState.subKey(sub)?.let { sh("settings", "get", "global", it) }}, " +
        "mobile_data=${sh("settings", "get", "global", "mobile_data")}"

    /**
     * What TelephonyManager.isDataEnabled answers for [sub] (the user's mobile data switch), straight from the phone
     * service: TelephonyManager itself needs a service registry that only zygote-started app processes have. Null when
     * this Android has none of the known methods or refuses.
     */
    private fun userDataEnabled(sub: Int): Boolean? {
        if (sub < 0) return null
        val phone = runCatching {
            val binder = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java).invoke(null, "phone")
            Class.forName("com.android.internal.telephony.ITelephony\$Stub")
                .getMethod("asInterface", android.os.IBinder::class.java).invoke(null, binder)
        }.getOrNull() ?: return null
        val int = Int::class.javaPrimitiveType!!
        // Android 12+ (reason 0 = DATA_ENABLED_REASON_USER, what TelephonyManager.isDataEnabled asks), 9-11, older.
        val tries = listOf<Pair<String, Array<Any>>>(
            "isDataEnabledForReason" to arrayOf(sub, 0), "isUserDataEnabled" to arrayOf(sub), "getDataEnabled" to arrayOf(sub))
        for ((name, args) in tries) {
            val m = runCatching { phone.javaClass.getMethod(name, *Array(args.size) { int }) }.getOrNull() ?: continue
            return runCatching { m.invoke(phone, *args) as? Boolean }.getOrNull() ?: continue
        }
        return null
    }

    /**
     * Airplane mode, keeping Bluetooth on: the iPhone reaches the Android phone only over Bluetooth, so airplane mode
     * must never take it down (Android 14+ keeps Bluetooth on when the user had it on in airplane mode before;
     * if it went off anyway it is switched straight back on).
     */
    private fun airplane(on: Boolean): String? {
        sh("cmd", "connectivity", "airplane-mode", if (on) "enable" else "disable")
        if (on) {
            for (i in 0 until 20) {
                Thread.sleep(250)
                if (sh("settings", "get", "global", "bluetooth_on") == "0") {
                    sh("svc", "bluetooth", "enable")
                    System.err.println("airplane: Bluetooth went off, switched back on")
                    break
                }
            }
        }
        val now = sh("settings", "get", "global", "airplane_mode_on") == "1"
        return if (now == on) null else "airplane mode did not change"
    }

    // Allowed network types per SIM slot, as the phone's own "Network mode" menu offers them.
    private val ratBits = linkedMapOf(
        "2G" to listOf("GSM", "GPRS", "EDGE"),
        "3G" to listOf("UMTS", "HSDPA", "HSUPA", "HSPA", "HSPA+", "TD_SCDMA"),
        "4G" to listOf("LTE", "LTE_CA"),
        "5G" to listOf("NR"))
    private val bit = mapOf("GPRS" to 1, "EDGE" to 2, "UMTS" to 4, "HSDPA" to 128, "HSUPA" to 256, "HSPA" to 512,
        "LTE" to 4096, "HSPA+" to 16384, "GSM" to 32768, "TD_SCDMA" to 65536, "LTE_CA" to 262144, "NR" to 524288)

    /** "5G" / "4G" / "3G" / "2G": the highest generation the slot may use (null: no SIM / unreadable). */
    fun ratOf(slot: Int): String? {
        return ratFromAllowed(sh("cmd", "phone", "get-allowed-network-types-for-users", "-s", slot.toString()))
    }

    /** [ratOf] from the shell's answer [out] (allowed types such as "GSM|GPRS|EDGE|UMTS|…|LTE|NR"). */
    internal fun ratFromAllowed(out: String): String? {
        if (out.isBlank() || out.contains("rror") || !out.contains("GSM") && !out.contains("LTE")) return null
        val names = out.split('|', ' ', '\n').map { it.trim() }.toSet()
        return ratBits.keys.reversed().firstOrNull { g -> ratBits[g]!!.any { it in names } }
    }

    /** The allowed-network-types bitmask for every technology up to [mode] ("2G" … "5G"), null for an unknown mode. */
    internal fun ratMask(mode: String): Int? {
        val gens = ratBits.keys.toList()
        val upTo = gens.indexOf(mode).takeIf { it >= 0 } ?: return null
        return gens.take(upTo + 1).flatMap { ratBits[it]!! }.sumOf { bit[it] ?: 0 }
    }

    /** Allows every technology up to [mode] on [slot] ("auto connect", like the phone's own menu). */
    fun setRat(slot: Int, mode: String): String? {
        val mask = ratMask(mode) ?: return "unknown network mode $mode"
        // The shell command takes the bitmask written in binary.
        val out = sh("cmd", "phone", "set-allowed-network-types-for-users", "-s", slot.toString(), Integer.toBinaryString(mask))
        if (out.contains("rror") || out.contains("ailed")) return out.take(120)
        return if (ratOf(slot) == mode) null else "the phone did not accept $mode"
    }

    /** Makes [sub] the SIM used for mobile data (what the "Mobile data" SIM picker in Settings does). */
    fun setDataSub(sub: Int): String? = try {
        // Straight to the subscription service: SubscriptionManager needs a telephony service registry
        // that only exists in app processes started by the zygote.
        val binder = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java).invoke(null, "isub")
        val isub = Class.forName("com.android.internal.telephony.ISub\$Stub")
            .getMethod("asInterface", android.os.IBinder::class.java).invoke(null, binder)
        isub.javaClass.getMethod("setDefaultDataSubId", Int::class.javaPrimitiveType).invoke(isub, sub)
        null
    } catch (t: Throwable) {
        CallAudio.describe(t)
    }

    /**
     * The app's NET request (`{what, on, sub?, slot?, mode?}`; `{}` only reads the state): `dataSub` picks the data SIM
     * [sub], `rat` the network mode of a slot, anything else is a switch ([set]). The functions are the real switches,
     * or recorders in tests. Returns the error to report, null when it worked or nothing was asked.
     */
    internal fun request(req: JSONObject, dataSub: (Int) -> String? = { setDataSub(it) },
                         rat: (Int, String) -> String? = { slot, mode -> setRat(slot, mode) },
                         switch: (String, Boolean) -> String? = { what, on -> set(what, on) }): String? = when {
        req.optString("what") == "dataSub" -> dataSub(req.optInt("sub", -1))
        req.optString("what") == "rat" -> rat(req.optInt("slot", -1), req.optString("mode"))
        req.optString("what") == "simPower" -> SimPower.set(req.optInt("sub", -1), req.optInt("slot", -1), req.optBoolean("on"))
        req.has("what") -> switch(req.optString("what"), req.optBoolean("on"))
        else -> null
    }

    fun set(what: String, on: Boolean): String? = try {
        when (what) {
            "data" -> {
                sh("svc", "data", if (on) "enable" else "disable")
                // Read back until the phone shows it, so the reply carries the new state: through the phone service
                // (no process per read, every 75 ms), the settings only when that service cannot be asked.
                val sub = dataSub()
                for (i in 0 until 40) { if ((userDataEnabled(sub) ?: dataOn(sub)) == on) break; Thread.sleep(75) }
                null
            }
            "hotspot" -> tether(TETHERING_WIFI, on)
            "bt" -> tether(TETHERING_BLUETOOTH, on)
            "airplane" -> airplane(on)
            else -> "unknown switch $what"
        }
    } catch (t: Throwable) {
        CallAudio.describe(t)
    }

    /** TetheringManager.startTethering / stopTethering through reflection (system API, not in the SDK jar). */
    private fun tether(type: Int, on: Boolean): String? {
        // Built by hand with our shell context: the cached system-service instance would present the
        // wrong package name, and the tethering service then answers "no permission" (error 14).
        if (android.os.Build.VERSION.SDK_INT < 30) return "this switch needs Android 11 or later"
        val cls = Class.forName("android.net.TetheringManager")
        val binder = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java)
        val supplier = java.util.function.Supplier<android.os.IBinder?> { binder.invoke(null, "tethering") as android.os.IBinder? }
        val tm = cls.getConstructor(android.content.Context::class.java, java.util.function.Supplier::class.java)
            .newInstance(ShellEnv.context, supplier)
        Thread.sleep(300) // the manager fetches its connector asynchronously
        if (!on) {
            cls.getMethod("stopTethering", Int::class.javaPrimitiveType).invoke(tm, type)
            return null
        }
        val cbClass = Class.forName("android.net.TetheringManager\$StartTetheringCallback")
        val reqBuilder = Class.forName("android.net.TetheringManager\$TetheringRequest\$Builder")
        val request = reqBuilder.getConstructor(Int::class.javaPrimitiveType).newInstance(type).let {
            runCatching { reqBuilder.getMethod("setShouldShowEntitlementUi", Boolean::class.javaPrimitiveType).invoke(it, false) }
            reqBuilder.getMethod("build").invoke(it)
        }
        val latch = CountDownLatch(1)
        var error: String? = null
        val cb = Proxy.newProxyInstance(cbClass.classLoader, arrayOf(cbClass)) { _, m, args ->
            when (m.name) {
                "onTetheringStarted" -> latch.countDown()
                "onTetheringFailed" -> { error = "tethering error ${args?.firstOrNull()}"; latch.countDown() }
                "hashCode" -> return@newProxyInstance 0
                "equals" -> return@newProxyInstance false
                "toString" -> return@newProxyInstance "TetherCallback"
            }
            null
        }
        cls.getMethod("startTethering", request.javaClass, Executor::class.java, cbClass)
            .invoke(tm, request, Executor { it.run() }, cb)
        if (!latch.await(15, TimeUnit.SECONDS)) return "no answer from the tethering service"
        return error
    }
}

/**
 * Whether mobile data is on (issue #14: a Poco X3 Pro on a custom ROM turned data on, yet the switch kept showing off).
 * The global `mobile_data` setting is only the single-SIM value: on dual-SIM phones Android keeps the switch per
 * subscription (`mobile_data<sub>`), and only some makers (Samsung) mirror it into the global one.
 */
internal object DataState {
    /** The per-subscription setting's name for the data SIM [sub], null when no data SIM is known. */
    fun subKey(sub: Int): String? = if (sub >= 0) "mobile_data$sub" else null

    /**
     * [telephony]: the phone service's answer for the data SIM (null: not readable here); [perSub] / [global]: what
     * `settings get global` printed for `mobile_data<sub>` / `mobile_data` ("null" when the phone has no such setting).
     * The phone service wins, then the data SIM's own setting, then the global one.
     */
    fun decide(telephony: Boolean?, perSub: String?, global: String?): Boolean =
        telephony ?: flag(perSub) ?: flag(global) ?: false

    private fun flag(v: String?): Boolean? = when (v?.trim()) { "1" -> true; "0" -> false; else -> null }
}
