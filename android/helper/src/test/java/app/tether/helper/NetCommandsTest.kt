package app.tether.helper

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The network switches' commands and readings (protocol §5.3 `net.set` / `net.state`, through the helper's NET frame):
 * which switch a request flips, the network-mode bitmask per generation, and what `dumpsys` / `cmd phone` print.
 */
class NetCommandsTest {
    private val calls = ArrayList<String>()
    private fun request(json: String): String? = Net.request(JSONObject(json),
        dataSub = { calls += "dataSub $it"; null },
        rat = { slot, mode -> calls += "rat $slot $mode"; null },
        switch = { what, on -> calls += "set $what $on"; if (what == "bad") "refused" else null })

    @Test fun eachRequestFlipsItsOwnSwitch() {
        request("""{"what":"data","on":true}""")
        request("""{"what":"hotspot","on":false}""")
        request("""{"what":"bt","on":true}""")
        request("""{"what":"airplane","on":true}""")
        request("""{"what":"dataSub","on":true,"sub":2}""")
        request("""{"what":"rat","on":true,"slot":1,"mode":"4G"}""")
        assertEquals(listOf("set data true", "set hotspot false", "set bt true", "set airplane true", "dataSub 2", "rat 1 4G"), calls)
    }

    @Test fun anEmptyRequestOnlyReadsAndErrorsComeBack() {
        assertNull(request("{}"))
        assertTrue("{} reads the state, flips nothing", calls.isEmpty())
        assertEquals("refused", request("""{"what":"bad","on":true}"""))
        // Missing fields: the helper's own refusals ("unknown network mode", an invalid SIM) answer them.
        request("""{"what":"dataSub"}"""); request("""{"what":"rat"}"""); request("""{"what":"data"}""")
        assertEquals(listOf("set bad true", "dataSub -1", "rat -1 ", "set data false"), calls)
    }

    @Test fun networkModeAllowsEveryTechnologyUpToIt() {
        // TelephonyManager's NETWORK_TYPE_BITMASK_* bits: 2G = GSM GPRS EDGE, 3G + UMTS HSDPA HSUPA HSPA HSPA+ TD-SCDMA,
        // 4G + LTE LTE-CA, 5G + NR (the phone's own "auto connect" modes).
        assertEquals(32771, Net.ratMask("2G"))
        assertEquals(115591, Net.ratMask("3G"))
        assertEquals(381831, Net.ratMask("4G"))
        assertEquals(906119, Net.ratMask("5G"))
        assertEquals("the shell takes the mask in binary", "11011101001110000111", Integer.toBinaryString(Net.ratMask("5G")!!))
        assertNull(Net.ratMask("6G")); assertNull(Net.ratMask("lte")); assertNull(Net.ratMask(""))
    }

    @Test fun networkModeReadsTheHighestGeneration() {
        assertEquals("5G", Net.ratFromAllowed("GPRS|EDGE|UMTS|HSDPA|HSUPA|HSPA|LTE|HSPAP|GSM|TD_SCDMA|LTE_CA|NR"))
        assertEquals("4G", Net.ratFromAllowed("GPRS|EDGE|UMTS|HSDPA|HSUPA|HSPA|LTE|HSPAP|GSM|TD_SCDMA|LTE_CA\n"))
        assertEquals("3G", Net.ratFromAllowed("GPRS|EDGE|UMTS|HSDPA|HSUPA|HSPA|HSPAP|GSM|TD_SCDMA"))
        assertEquals("2G", Net.ratFromAllowed("GPRS|EDGE|GSM"))
        assertEquals("4G", Net.ratFromAllowed("LTE"))
        assertNull("no SIM", Net.ratFromAllowed(""))
        assertNull(Net.ratFromAllowed("Error: no phone for slot 1 GSM"))
        assertNull("not the allowed-types answer", Net.ratFromAllowed("Unknown command"))
        // A mode set by setRat reads back as itself (setRat checks exactly that).
        for (g in listOf("2G", "3G", "4G", "5G")) assertEquals(g, Net.ratFromAllowed(names(Net.ratMask(g)!!)))
    }

    /** TelephonyManager.convertNetworkTypeBitmaskToString for the bits [ratMask] uses. */
    private fun names(mask: Int): String = listOf(1 to "GPRS", 2 to "EDGE", 4 to "UMTS", 128 to "HSDPA", 256 to "HSUPA", 512 to "HSPA",
        4096 to "LTE", 16384 to "HSPAP", 32768 to "GSM", 65536 to "TD_SCDMA", 262144 to "LTE_CA", 524288 to "NR")
        .filter { mask and it.first != 0 }.joinToString("|") { it.second }

    @Test fun tetherableSwitchesAreHiddenOnlyWhenThePhoneSaysNo() {
        val teth = """
            Tethering:
              tetherableUsbRegexs: [rndis\d]
              tetherableWifiRegexs: [wlan\d, swlan\d]
              tetherableBluetoothRegexs: []
        """.trimIndent()
        assertTrue(Net.canTether(teth, "tetherableWifiRegexs"))
        assertFalse("[] means the phone cannot", Net.canTether(teth, "tetherableBluetoothRegexs"))
        assertFalse("an empty value too", Net.canTether("  tetherableWifiRegexs:\n", "tetherableWifiRegexs"))
        assertTrue("an unknown dumpsys format counts as yes", Net.canTether("something else", "tetherableWifiRegexs"))
    }

    @Test fun tetheredInterfacesAreTheShareProxysListeners() {
        val block = Net.parseTetherBlock("""
            Tether state:
                swlan0 - TetheredState - lastError=0
                bt-pan - TetheredState - lastError=0
                rndis0 - AvailableState - lastError=0
            Other:
                wlan0 - TetheredState - lastError=0
        """.trimIndent())
        assertEquals(listOf("swlan0", "bt-pan"), Net.tetheredInterfaces(block))
        assertTrue(Net.tetheredInterfaces(Net.parseTetherBlock("")).isEmpty())
    }

    @Test fun aVpnIsATunDeviceNotTheKernelsTunnel() {
        assertTrue(Net.vpnUp(arrayOf("lo", "wlan0", "tun0")))
        assertTrue(Net.vpnUp(arrayOf("tun12")))
        assertFalse("tunl0 is the kernel's IP-in-IP device", Net.vpnUp(arrayOf("lo", "tunl0", "rmnet_data0")))
        assertFalse(Net.vpnUp(arrayOf("ip6tnl0", "tun")))
        assertFalse(Net.vpnUp(emptyArray()))
    }
}
