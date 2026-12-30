package dev.amatv.integration

import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SongKeyRequestsTest {
    interface KeySession { fun a(context: Any?, songId: String, keyUri: String): String? }

    private val threads = Executors.newCachedThreadPool()
    @After fun stop() { threads.shutdownNow() }

    /** Like the SDK: one open exchange per song, used up by the first answer that arrives. */
    private class SharedExchangeSession : KeySession {
        private val open = ConcurrentHashMap<String, Int>()
        private val next = AtomicInteger()
        override fun a(context: Any?, songId: String, keyUri: String): String? {
            val mine = next.incrementAndGet()
            open[songId] = mine
            Thread.sleep(20)
            return if (open.remove(songId) == mine) "valid" else null
        }
    }

    private fun wrapped(real: KeySession, maxWaitMs: Long = 5_000L) =
        SongKeyRequests(maxWaitMs).wrap(KeySession::class.java, real) as KeySession

    @Test fun everyAnswerMeetsItsOwnExchangeWhenAPreloadIsRebuilt() {
        val session = wrapped(SharedExchangeSession())
        val answers = List(6) { threads.submit<String?> { session.a(null, "1441154440", "key") } }
        assertEquals(List(6) { "valid" }, answers.map { it.get(5, TimeUnit.SECONDS) })
    }

    @Test fun differentSongsDoNotWaitForEachOther() {
        val both = CountDownLatch(2)
        val session = wrapped(object : KeySession {
            override fun a(context: Any?, songId: String, keyUri: String): String {
                both.countDown()
                return both.await(3, TimeUnit.SECONDS).toString()
            }
        })
        val answers = listOf("1", "2").map { id -> threads.submit<String?> { session.a(null, id, "key") } }
        assertEquals(listOf("true", "true"), answers.map { it.get(5, TimeUnit.SECONDS) })
    }

    @Test fun aDiscardedWaiterLeavesWithoutARequest() {
        val requests = SongKeyRequests()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val first = threads.submit { requests.run("1") { started.countDown(); release.await() } }
        assertTrue(started.await(3, TimeUnit.SECONDS))
        var asked = false
        var failure: Throwable? = null
        val waiter = Thread { failure = runCatching { requests.run("1") { asked = true } }.exceptionOrNull() }
        waiter.start()
        waiter.interrupt()
        waiter.join(3_000)
        assertTrue(failure is CancellationException)
        assertFalse(asked)
        release.countDown()
        first.get(3, TimeUnit.SECONDS)
    }

    @Test fun aStuckRequestDoesNotBlockTheSongForever() {
        val requests = SongKeyRequests(maxWaitMs = 50L)
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val stuck = threads.submit { requests.run("1") { started.countDown(); release.await() } }
        assertTrue(started.await(3, TimeUnit.SECONDS))
        assertEquals("fresh", requests.run("1") { "fresh" })
        release.countDown()
        stuck.get(3, TimeUnit.SECONDS)
    }

    @Test fun theSdkSeesItsOwnErrors() {
        val session = wrapped(object : KeySession {
            override fun a(context: Any?, songId: String, keyUri: String): String = error("own")
        })
        assertEquals("own", assertThrows(IllegalStateException::class.java) { session.a(null, "1", "key") }.message)
    }
}
