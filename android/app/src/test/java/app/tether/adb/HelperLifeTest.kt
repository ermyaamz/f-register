package app.tether.adb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Issues #26 / #29: call audio stopped when the phone left Wi-Fi, and nothing said why. */
class HelperLifeTest {
    @Test fun stoppedWithoutWifiSaysSo() {
        assertEquals("wifi", HelperLife.why(running = false, sdk = 33, wifi = false, adbWifi = false, legacy = false))
    }

    @Test fun noReasonWhileRunningOrWhenWifiOrTcpDebuggingCanStartIt() {
        assertNull(HelperLife.why(running = true, sdk = 33, wifi = false, adbWifi = false, legacy = false))
        assertNull(HelperLife.why(running = false, sdk = 33, wifi = true, adbWifi = true, legacy = false))
        // No Wi-Fi, even if the Wireless debugging setting still says on (Samsung keeps it on): it cannot be reached.
        assertEquals("Samsung keeps the setting on without Wi-Fi (A54)", "wifi", HelperLife.why(running = false, sdk = 33, wifi = false, adbWifi = true, legacy = false))
        // TCP debugging reaches adbd on 127.0.0.1 without Wi-Fi.
        assertNull(HelperLife.why(running = false, sdk = 33, wifi = false, adbWifi = false, legacy = true))
        // Android 8-10 have no Wireless debugging: Wi-Fi is not what is missing there.
        assertNull(HelperLife.why(running = false, sdk = 29, wifi = false, adbWifi = false, legacy = false))
    }

    /** 2026-12-23: the phone was switched off and on; TCP mode was gone but still believed to be there. */
    @Test fun tcpModeCountsOnlyUntilTheNextRestart() {
        assertTrue(HelperLife.tcpReady(legacy = true, setAtBoot = 41, boot = 41))
        assertFalse(HelperLife.tcpReady(legacy = true, setAtBoot = 41, boot = 42))
        assertFalse("set up by an older version: not known yet", HelperLife.tcpReady(legacy = true, setAtBoot = -1, boot = 42))
        assertTrue("no boot count on this phone", HelperLife.tcpReady(legacy = true, setAtBoot = -1, boot = 0))
        assertFalse(HelperLife.tcpReady(legacy = false, setAtBoot = 42, boot = 42))
        assertEquals("wifi", HelperLife.why(false, 34, wifi = false, adbWifi = false, legacy = HelperLife.tcpReady(true, 41, 42)))
    }

    @Test fun saysWhatTheOwnerCanDo() {
        fun p(why: String? = null, usb: Boolean = true, wireless: Boolean = true, lost: Boolean = false, tcp: Boolean = false, running: Boolean = false) =
            HelperLife.problem(running, why, usb, wireless, lost, tcp)
        assertEquals(HelperLife.Problem.WIFI, p(why = "wifi", wireless = false))
        assertEquals(HelperLife.Problem.NETWORK, p(wireless = false))
        assertEquals(HelperLife.Problem.PAIRING, p(lost = true))
        assertEquals(HelperLife.Problem.DEBUGGING, p(usb = false, wireless = false))
        assertNull(p())
        assertNull(p(wireless = false, tcp = true))
        assertNull(p(why = "wifi", lost = true, running = true))
    }

    @Test fun androidsQuestionDoesNotComeBackEveryMinute() {
        val min = 60_000L
        assertFalse(HelperLife.mayTurnOnAgain(min, 0)); assertTrue(HelperLife.mayTurnOnAgain(2 * min, 0))
        assertFalse(HelperLife.mayTurnOnAgain(9 * min, 1)); assertTrue(HelperLife.mayTurnOnAgain(10 * min, 1))
        assertFalse(HelperLife.mayTurnOnAgain(59 * min, 2)); assertTrue(HelperLife.mayTurnOnAgain(60 * min, 2))
        assertFalse(HelperLife.mayTurnOnAgain(5 * 60 * min, 9)); assertTrue(HelperLife.mayTurnOnAgain(6 * 60 * min, 9))
    }

    @Test fun theKeyIsUsedOnceADay() {
        val h = 60 * 60_000L; val now = 1_000 * h
        assertTrue(HelperLife.trustDue(0, 0, now))                       // never used
        assertFalse(HelperLife.trustDue(now - 23 * h, 0, now)); assertTrue(HelperLife.trustDue(now - 24 * h, 0, now))
        assertFalse(HelperLife.trustDue(0, now - h / 2, now)); assertTrue(HelperLife.trustDue(0, now - h, now))   // failed try
        assertTrue(HelperLife.trustDue(now + 48 * h, now + 48 * h, now)) // the clock was set back
    }

    @Test fun onlyWirelessDebuggingKeepsTheHelperUp() {
        assertTrue(HelperLife.needsWifi(running = true, sdk = 33, usbDebugging = false))
        assertFalse(HelperLife.needsWifi(running = true, sdk = 33, usbDebugging = true))
        assertFalse(HelperLife.needsWifi(running = false, sdk = 33, usbDebugging = false))
        assertFalse(HelperLife.needsWifi(running = true, sdk = 29, usbDebugging = false))
    }

    @Test fun aSamsungHelperWithTheCableInStopsAtTheNextUnplug() {
        // Galaxy A54, 2026-11-28: USB debugging on, Wi-Fi off, cable in; unplugging it restarted adbd, the helper went with
        // it and could not start again: three calls without any audio, nothing said why. needsWifi was false all along.
        assertFalse(HelperLife.needsWifi(running = true, sdk = 37, usbDebugging = true))
        assertTrue(HelperLife.stopsOnUnplug(running = true, sdk = 37, usbDebugging = true, usbConnected = true, wifi = false, samsung = true, legacy = false))
        assertFalse("cable out: plugging it in does not restart adbd", HelperLife.stopsOnUnplug(true, 37, true, usbConnected = false, wifi = false, samsung = true, legacy = false))
        assertFalse("on Wi-Fi it starts again at once", HelperLife.stopsOnUnplug(true, 37, true, true, wifi = true, samsung = true, legacy = false))
        assertFalse("only seen on Samsung", HelperLife.stopsOnUnplug(true, 37, true, true, false, samsung = false, legacy = false))
        assertFalse("TCP debugging reaches the new adbd", HelperLife.stopsOnUnplug(true, 37, true, true, false, true, legacy = true))
        assertFalse("not running", HelperLife.stopsOnUnplug(false, 37, true, true, false, true, false))
    }

    @Test fun aCallWithoutTheHelperSaysWhy() {
        // The same calls: ringing / dialing with the helper down and no Wi-Fi.
        assertEquals("wifi", HelperLife.noCallAudio(callGoing = true, running = false, why = "wifi", audio = "full", adbPaired = true))
        assertEquals("wifi", HelperLife.noCallAudio(true, false, "wifi", "fallback", true))
        assertNull("no call", HelperLife.noCallAudio(false, false, "wifi", "full", true))
        assertNull("it runs", HelperLife.noCallAudio(true, true, null, "full", true))
        assertNull("it can start (Wi-Fi is on)", HelperLife.noCallAudio(true, false, null, "full", true))
        assertNull("no call audio on this Android version anyway", HelperLife.noCallAudio(true, false, "wifi", "unavailable", true))
        assertNull("this phone's calls are not bridged", HelperLife.noCallAudio(true, false, "wifi", "blocked", true))
        assertNull("call audio never set up", HelperLife.noCallAudio(true, false, "wifi", "full", false))
    }
}
