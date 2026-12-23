package app.tether.adb

import java.io.DataInputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Callable
import java.util.concurrent.Executors

/**
 * F register: is adbd's Wireless debugging service behind a port on this phone? It gets the first message of an adb
 * connection (CNXN) and adbd answers STLS at once; any other app's port says something else or nothing. Takes a
 * moment instead of the 10 s a real connect waits for a port that never answers.
 */
object AdbProbe {
    private const val CNXN = 0x4e584e43
    private const val STLS = 0x534c5453

    fun hello(): ByteArray {
        val body = "host::\u0000".toByteArray()
        return ByteBuffer.allocate(24 + body.size).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(CNXN).putInt(0x01000001).putInt(4096).putInt(body.size)
            .putInt(body.sumOf { it.toInt() and 0xff }).putInt(CNXN.inv()).put(body).array()
    }

    fun isAdbTls(port: Int, timeoutMs: Int = 1500): Boolean = runCatching {
        Socket().use { s ->
            s.connect(InetSocketAddress("127.0.0.1", port), 300)
            s.soTimeout = timeoutMs
            s.getOutputStream().apply { write(hello()); flush() }
            val head = ByteArray(4)
            DataInputStream(s.getInputStream()).readFully(head)
            ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN).int == STLS
        }
    }.getOrDefault(false)

    /** Those of [ports] where adbd answers, asked side by side. */
    fun among(ports: List<Int>): List<Int> {
        if (ports.isEmpty()) return emptyList()
        val pool = Executors.newFixedThreadPool(minOf(16, ports.size))
        try {
            return pool.invokeAll(ports.map { p -> Callable { p.takeIf { isAdbTls(it) } } }).mapNotNull { it.get() }
        } finally { pool.shutdownNow() }
    }
}
