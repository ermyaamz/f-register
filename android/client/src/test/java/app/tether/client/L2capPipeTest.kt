package app.tether.client

import app.tether.client.link.L2capPipe
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class L2capPipeTest {
    @Test fun aWriteFailureSignalsTheLinkEvenWhileTheReaderIsBlocked() {
        val readerEntered = CountDownLatch(1)
        val socketClosed = CountDownLatch(1)
        val ended = CountDownLatch(1)
        val input = object : InputStream() {
            override fun read(): Int {
                readerEntered.countDown()
                check(socketClosed.await(5, TimeUnit.SECONDS))
                return -1
            }
        }
        val output = object : OutputStream() {
            override fun write(value: Int) { throw IOException("stream closed during write") }
        }
        val pipe = L2capPipe({ input }, { output }, socketClosed::countDown)
        try {
            pipe.start({ _, _ -> error("no bytes expected") }, ended::countDown)
            assertTrue(readerEntered.await(5, TimeUnit.SECONDS))
            pipe.write(byteArrayOf(1))
            assertTrue("the writer must request recovery", ended.await(5, TimeUnit.SECONDS))
            assertEquals(0L, socketClosed.count)
        } finally {
            pipe.close()
        }
    }

    @Test fun endOfInputAlsoSignalsTheLink() {
        val ended = CountDownLatch(1)
        val pipe = L2capPipe({ ByteArrayInputStream(ByteArray(0)) }, { ByteArrayOutputStream() }, {})
        try {
            pipe.start({ _, _ -> error("no bytes expected") }, ended::countDown)
            assertTrue("the reader must request recovery", ended.await(5, TimeUnit.SECONDS))
        } finally {
            pipe.close()
        }
    }

    @Test fun aLossSeenByBothWorkersIsReportedOnce() {
        val ends = AtomicInteger()
        val bothFailed = CountDownLatch(2)
        val readerIn = CountDownLatch(1)
        val writeFailed = CountDownLatch(1)
        // Both workers inside their stream calls before either fails: the writer waits for the reader to be reading,
        // the reader fails after the writer. Otherwise whichever fails first closes the pipe and the other one never
        // touches its stream (that order made this test flaky on the slower CI runner).
        val input = object : InputStream() {
            override fun read(): Int {
                readerIn.countDown(); writeFailed.await(5, TimeUnit.SECONDS)
                bothFailed.countDown(); throw IOException("stream ended")
            }
        }
        val output = object : OutputStream() {
            override fun write(value: Int) {
                readerIn.await(5, TimeUnit.SECONDS)
                bothFailed.countDown(); writeFailed.countDown(); throw IOException("stream closed during write")
            }
        }
        val pipe = L2capPipe({ input }, { output }, {})
        try {
            pipe.start({ _, _ -> error("no bytes expected") }) { ends.incrementAndGet() }
            pipe.write(byteArrayOf(1))
            assertTrue(bothFailed.await(5, TimeUnit.SECONDS))
            Thread.sleep(200)
            assertEquals("one loss, one recovery", 1, ends.get())
        } finally {
            pipe.close()
        }
    }

    @Test fun aDeliberateCloseIsSilent() {
        val ends = AtomicInteger()
        val readerEntered = CountDownLatch(1)
        val released = CountDownLatch(1)
        val input = object : InputStream() {
            override fun read(): Int {
                readerEntered.countDown()
                released.await(5, TimeUnit.SECONDS)
                throw IOException("socket closed")
            }
        }
        val pipe = L2capPipe({ input }, { ByteArrayOutputStream() }, released::countDown)
        pipe.start({ _, _ -> error("no bytes expected") }) { ends.incrementAndGet() }
        assertTrue(readerEntered.await(5, TimeUnit.SECONDS))
        pipe.close()
        Thread.sleep(200)
        assertEquals("the session closed the pipe itself: no recovery", 0, ends.get())
    }
}
