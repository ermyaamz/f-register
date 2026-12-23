package app.tether.adb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread

/** Finding adbd among the open ports of this phone without waiting 10 s on each of the others. */
class AdbProbeTest {
    private fun server(reply: ByteArray?): ServerSocket {
        val s = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))
        thread(isDaemon = true) {
            runCatching { while (true) { val c = s.accept(); c.getInputStream().read(ByteArray(64)); reply?.let { c.getOutputStream().write(it); c.getOutputStream().flush() } } }
        }
        return s
    }

    @Test fun findsAdbdAmongOtherPorts() {
        val adbd = server("STLS".toByteArray() + ByteArray(20)); val web = server("HTTP/1.1 400".toByteArray()); val silent = server(null)
        val t = System.nanoTime()
        assertEquals(listOf(adbd.localPort), AdbProbe.among(listOf(web.localPort, silent.localPort, adbd.localPort)))
        assertTrue("took too long", System.nanoTime() - t < 6_000_000_000)
        listOf(adbd, web, silent).forEach { it.close() }
        assertFalse(AdbProbe.isAdbTls(adbd.localPort))
        assertEquals(emptyList<Int>(), AdbProbe.among(emptyList()))
    }

    @Test fun firstMessageIsAdbs() {
        val h = AdbProbe.hello()
        assertEquals("CNXN", String(h, 0, 4)); assertEquals(24 + 7, h.size)
        for (i in 0 until 4) assertEquals(0xff, (h[i].toInt() xor h[20 + i].toInt()) and 0xff)
    }
}
