package app.tether.link

import java.io.IOException
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class GattWriteTest {
    @Test fun aRecordKeepsTheWriterUntilItsLastChunkCompletes() {
        val chunks = LinkedBlockingQueue<ByteArray>()
        val pipe = GattTransport("test", { bytes -> chunks.add(bytes); GattCompat.SUCCESS })
        val worker = Executors.newSingleThreadExecutor()
        val record = ByteArray(39) { it.toByte() }

        try {
            val write = worker.submit { pipe.write(record) }
            assertArrayEquals(record.copyOfRange(0, 20), chunks.poll(1, TimeUnit.SECONDS))
            assertNull(chunks.poll(50, TimeUnit.MILLISECONDS))
            pipe.notificationSent(GattCompat.SUCCESS)
            assertArrayEquals(record.copyOfRange(20, 39), chunks.poll(1, TimeUnit.SECONDS))
            assertFalse("the writer must wait for the last notification", write.isDone)
            pipe.notificationSent(GattCompat.SUCCESS)
            write.get(1, TimeUnit.SECONDS)
        } finally {
            pipe.close()
            worker.shutdownNow()
        }
    }

    @Test fun aBusyStackRetriesTheSameChunk() {
        val chunks = LinkedBlockingQueue<ByteArray>()
        val attempts = AtomicInteger()
        val pipe = GattTransport("test", { bytes ->
            chunks.add(bytes)
            if (attempts.incrementAndGet() == 1) GattCompat.FAILED else GattCompat.SUCCESS
        })
        val worker = Executors.newSingleThreadExecutor()
        val record = byteArrayOf(12)

        try {
            val write = worker.submit { pipe.write(record) }
            assertArrayEquals(record, chunks.poll(1, TimeUnit.SECONDS))
            assertArrayEquals(record, chunks.poll(1, TimeUnit.SECONDS))
            pipe.notificationSent(GattCompat.SUCCESS)
            write.get(1, TimeUnit.SECONDS)
            assertEquals(2, attempts.get())
        } finally {
            pipe.close()
            worker.shutdownNow()
        }
    }

    @Test fun aWakeAndDataDoNotCompeteForTheSameCompletion() {
        val chunks = LinkedBlockingQueue<ByteArray>()
        val pipe = GattTransport("test", { bytes -> chunks.add(bytes); GattCompat.SUCCESS })
        val worker = Executors.newSingleThreadExecutor()
        val record = byteArrayOf(12)

        try {
            assertEquals("sent", pipe.wake { GattCompat.SUCCESS })
            val write = worker.submit { pipe.write(record) }
            assertNull(chunks.poll(50, TimeUnit.MILLISECONDS))
            pipe.notificationSent(GattCompat.SUCCESS)
            assertArrayEquals(record, chunks.poll(1, TimeUnit.SECONDS))
            assertEquals("GATT notification in flight", pipe.wake { error("data can already wake the peer") })
            assertFalse(write.isDone)
            pipe.notificationSent(GattCompat.SUCCESS)
            write.get(1, TimeUnit.SECONDS)
        } finally {
            pipe.close()
            worker.shutdownNow()
        }
    }

    @Test fun aMissingCompletionIsSkippedAndTheRecordGoesOn() {
        // A lost onNotificationSent must not end the session (a reconnect and a sync): the next chunk goes out.
        val chunks = LinkedBlockingQueue<ByteArray>()
        val pipe = GattTransport("test", { bytes -> chunks.add(bytes); GattCompat.SUCCESS }, notificationTimeoutMs = 30)
        val record = ByteArray(40) { it.toByte() }
        try {
            pipe.write(record)
            assertArrayEquals(record.copyOfRange(0, 20), chunks.poll())
            assertArrayEquals(record.copyOfRange(20, 40), chunks.poll())
            assertFalse(pipe.isClosed)
        } finally {
            pipe.close()
        }
    }

    @Test fun aCongestedCompletionCountsAsSent() {
        // Android reports GATT_CONNECTION_CONGESTED for a notification it queued on a congested link (a busy sync).
        val chunks = LinkedBlockingQueue<ByteArray>()
        val pipe = GattTransport("test", { bytes -> chunks.add(bytes); GattCompat.SUCCESS })
        val worker = Executors.newSingleThreadExecutor()
        try {
            val write = worker.submit { pipe.write(ByteArray(40)) }
            assertArrayEquals(ByteArray(20), chunks.poll(1, TimeUnit.SECONDS))
            pipe.notificationSent(android.bluetooth.BluetoothGatt.GATT_CONNECTION_CONGESTED)
            assertArrayEquals(ByteArray(20), chunks.poll(1, TimeUnit.SECONDS))
            pipe.notificationSent(GattCompat.SUCCESS)
            write.get(1, TimeUnit.SECONDS)
            assertFalse(pipe.isClosed)
        } finally {
            pipe.close()
            worker.shutdownNow()
        }
    }

    @Test fun aWakeWithoutCompletionDoesNotBlockDataOrLaterWakes() {
        val chunks = LinkedBlockingQueue<ByteArray>()
        val pipe = GattTransport("test", { bytes -> chunks.add(bytes); GattCompat.SUCCESS }, notificationTimeoutMs = 30)
        try {
            assertEquals("sent", pipe.wake { GattCompat.SUCCESS })
            Thread.sleep(50)   // its completion never comes
            assertEquals("sent", pipe.wake { GattCompat.SUCCESS })
            pipe.write(byteArrayOf(7))   // waits out the second wake, then goes (its own completion is skipped too)
            assertArrayEquals(byteArrayOf(7), chunks.poll())
            assertFalse(pipe.isClosed)
        } finally {
            pipe.close()
        }
    }

    @Test fun aNotificationAndroidRefusesEndsTheWriteAndFreesTheSlot() {
        // 2026-11-30: a 514-byte chunk threw on the writer thread and took the app down; now only this link ends.
        val pipe = GattTransport("test", { throw IllegalArgumentException("longer than max length") })
        try {
            val e = assertThrows(IOException::class.java) { pipe.write(byteArrayOf(1)) }
            assertTrue(e.message!!.startsWith("Android refused a 1-byte GATT notification"))
            assertEquals("sent", pipe.wake { GattCompat.SUCCESS })
        } finally {
            pipe.close()
        }
    }

    @Test fun aFailedCompletionStopsBeforeTheNextChunk() {
        val chunks = LinkedBlockingQueue<ByteArray>()
        val pipe = GattTransport("test", { bytes -> chunks.add(bytes); GattCompat.SUCCESS })
        val worker = Executors.newSingleThreadExecutor()

        try {
            val write = worker.submit { pipe.write(ByteArray(40)) }
            assertArrayEquals(ByteArray(20), chunks.poll(1, TimeUnit.SECONDS))
            pipe.notificationSent(GattCompat.FAILED)
            val failure = assertThrows(ExecutionException::class.java) { write.get(1, TimeUnit.SECONDS) }
            assertEquals("GATT notification failed (status 3)", failure.cause?.message)
            assertNull(chunks.poll())
        } finally {
            pipe.close()
            worker.shutdownNow()
        }
    }

    @Test fun closingThePipeReleasesAWaitingWriter() {
        val chunks = LinkedBlockingQueue<ByteArray>()
        val pipe = GattTransport("test", { bytes -> chunks.add(bytes); GattCompat.SUCCESS })
        val worker = Executors.newSingleThreadExecutor()

        try {
            val write = worker.submit { pipe.write(ByteArray(40)) }
            assertArrayEquals(ByteArray(20), chunks.poll(1, TimeUnit.SECONDS))
            pipe.close()
            val failure = assertThrows(ExecutionException::class.java) { write.get(1, TimeUnit.SECONDS) }
            assertEquals("closed", failure.cause?.message)
            assertNull(chunks.poll())
        } finally {
            pipe.close()
            worker.shutdownNow()
        }
    }
}
