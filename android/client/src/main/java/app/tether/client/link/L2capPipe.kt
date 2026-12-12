package app.tether.client.link

import android.os.Process
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** L2CAP uses a writer thread that can block on credits and a separate reader thread. */
internal class L2capPipe(
    private val inputStream: () -> InputStream,
    private val outputStream: () -> OutputStream,
    private val closeSocket: () -> Unit,
) : Pipe {
    override val label = "l2cap"
    private val queue = LinkedBlockingQueue<ByteArray>()
    private val queued = AtomicInteger(0)
    private val closed = AtomicBoolean(false)
    override val backlog get() = queued.get()

    fun start(onBytes: (ByteArray, Int) -> Unit, onEnd: () -> Unit) {
        Thread({
            try {
                val out = outputStream()
                while (!closed.get()) {
                    val bytes = queue.poll(1, TimeUnit.SECONDS) ?: continue
                    queued.addAndGet(-bytes.size)
                    out.write(bytes)
                    out.flush()
                }
            } catch (_: Exception) {
                // A failed write can close the socket before the reader notices it.
                if (closeOnce()) onEnd()
            }
        }, "l2cap-tx").apply { priority = Thread.MAX_PRIORITY }.start()

        Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            val buffer = ByteArray(4096)
            try {
                val input = inputStream()
                while (!closed.get()) {
                    val size = input.read(buffer)
                    if (size < 0) break
                    if (size > 0) onBytes(buffer, size)
                }
            } catch (_: IOException) {
            } finally {
                if (closeOnce()) onEnd()
            }
        }, "l2cap-rx").start()
    }

    override fun write(bytes: ByteArray) {
        if (closed.get()) return
        queued.addAndGet(bytes.size)
        queue.put(bytes)
    }

    override fun close() { closeOnce() }

    /** A deliberate close is silent. Only the first worker to detect stream loss reports it. */
    private fun closeOnce(): Boolean {
        if (!closed.compareAndSet(false, true)) return false
        queue.clear()
        runCatching { closeSocket() }
        return true
    }
}
