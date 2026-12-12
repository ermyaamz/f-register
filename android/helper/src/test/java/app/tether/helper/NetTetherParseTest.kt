package app.tether.helper

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Unit tests for parsing `dumpsys tethering` and `dumpsys bluetooth_manager` state. */
class NetTetherParseTest {
    @Test fun bluetoothTetheringMatchesManagerFlagsAndCommonPanInterfaces() {
        assertTrue(Net.isBluetoothTetheringOn("  mTetherOn: true\n", emptyList()))
        assertTrue(Net.isBluetoothTetheringOn("  isTetheringOn=True\n", emptyList()))
        assertFalse(Net.isBluetoothTetheringOn("  mTetherOn: false\n", emptyList()))

        val bnepBlock = Net.parseTetherBlock(
            """
            Tether state:
                bnep0 - TetheredState - lastError=0
                wlan0 - AvailableState - lastError=0
            """.trimIndent()
        )
        assertTrue(Net.isBluetoothTetheringOn("", bnepBlock))

        val panBlock = Net.parseTetherBlock(
            """
            Tether state:
                pan0 - TetheredState - lastError=0
            """.trimIndent()
        )
        assertTrue(Net.isBluetoothTetheringOn("", panBlock))

        val btPanBlock = Net.parseTetherBlock(
            """
            Tether state:
                bt-pan - TetheredState - lastError=0
            """.trimIndent()
        )
        assertTrue(Net.isBluetoothTetheringOn("", btPanBlock))
    }

    @Test fun hotspotMatchesSamsungAndAospInterfaces() {
        val block = Net.parseTetherBlock(
            """
            Tether state:
                swlan0 - TetheredState - lastError=0
                bnep0 - AvailableState - lastError=0
            """.trimIndent()
        )
        assertTrue(Net.isTethered(block, "swlan", "softap", "ap_br", "wlan"))
        assertFalse(Net.isBluetoothTetheringOn("mTetherOn: false", block))
    }
}
