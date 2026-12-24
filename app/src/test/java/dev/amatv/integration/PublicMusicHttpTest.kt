package dev.amatv.integration

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Timeout
import org.junit.Assert.*
import org.junit.Test

class PublicMusicHttpTest {
    private class PendingCall(private val value: Request) : Call {
        lateinit var callback: Callback
        var cancelled = false
        override fun request() = value
        override fun execute(): Response = error("Blocking I/O forbidden")
        override fun enqueue(responseCallback: Callback) { callback = responseCallback }
        override fun cancel() { cancelled = true }
        override fun isExecuted() = true
        override fun isCanceled() = cancelled
        override fun timeout() = Timeout()
        override fun clone(): Call = PendingCall(value)
        fun reply(status: Int, location: String? = null) {
            callback.onResponse(this, Response.Builder().request(value).protocol(Protocol.HTTP_1_1)
                .code(status).message("Fixture").body("page".toResponseBody())
                .apply { location?.let { header("Location", it) } }.build())
        }
    }

    @Test fun cancelAfterRedirectClosesTheCurrentAnonymousCall() = runBlocking {
        val calls = mutableListOf<PendingCall>()
        val factory = Call.Factory { request ->
            assertNull(request.header("Music-User-Token"))
            assertNull(request.header("Authorization"))
            assertNull(request.header("Cookie"))
            PendingCall(request).also { calls += it }
        }
        val pending = async(start = CoroutineStart.UNDISPATCHED) {
            fetchPublicMusicHtml("https://music.apple.com/tw/new", "zh-Hant-TW", calls = factory)
        }
        calls.first().reply(302, "/tw/radio")
        // The callback resumes the same undispatched coroutine on the test loop.
        kotlinx.coroutines.yield()
        assertEquals(2, calls.size)
        pending.cancelAndJoin()
        assertTrue(calls.last().cancelled)
    }

    @Test fun redirectCannotChangeStorefrontOrHost() = runBlocking {
        for (destination in listOf("/cn/new", "https://example.test/tw/new")) {
            var call: PendingCall? = null
            var count = 0
            val pending = async(start = CoroutineStart.UNDISPATCHED) { runCatching {
                fetchPublicMusicHtml("https://music.apple.com/tw/new", "en", calls = Call.Factory {
                    count++; PendingCall(it).also { created -> call = created }
                })
            } }
            call!!.reply(302, destination)
            assertTrue(pending.await().isFailure)
            assertEquals(1, count)
        }
    }

    @Test fun regionalRedirectReportsTheStorefrontThatServedTheSamePage() = runBlocking {
        val calls = mutableListOf<PendingCall>()
        val pending = async(start = CoroutineStart.UNDISPATCHED) {
            fetchPublicMusicPage("https://music.apple.com/tr/new", "zh-Hans-CN",
                calls = Call.Factory { PendingCall(it).also { created -> calls += created } },
                followRegionalRedirect = true)
        }
        calls.first().reply(302, "https://music.apple.com/cn/new")
        kotlinx.coroutines.yield()
        assertEquals("https://music.apple.com/cn/new", calls.last().request().url.toString())
        calls.last().reply(200)
        assertEquals(PublicMusicHtml("page", "cn"), pending.await())
    }

    @Test fun regionalRedirectToTheStorefrontRootStillLoadsTheRequestedPage() = runBlocking {
        for (root in listOf("/cn", "/cn/", "https://music.apple.com/cn")) {
            val calls = mutableListOf<PendingCall>()
            val pending = async(start = CoroutineStart.UNDISPATCHED) {
                fetchPublicMusicPage("https://music.apple.com/tr/new", "zh-Hans-CN", maxRequests = 3,
                    calls = Call.Factory { PendingCall(it).also { created -> calls += created } },
                    followRegionalRedirect = true)
            }
            calls.first().reply(302, root)
            kotlinx.coroutines.yield()
            assertEquals(listOf("https://music.apple.com/tr/new", "https://music.apple.com/cn/new"),
                calls.map { it.request().url.toString() })
            calls.last().reply(200)
            assertEquals(PublicMusicHtml("page", "cn"), pending.await())
        }
    }

    @Test fun regionalRedirectCannotChangeThePageHostOrStorefrontTwice() = runBlocking {
        for (redirects in listOf(listOf("/cn/radio"), listOf("https://example.test/cn/new"),
            listOf("https://example.test/cn"), listOf("/tr"), listOf("/cn/new", "/jp/new"), listOf("/cn", "/jp"))) {
            val calls = mutableListOf<PendingCall>()
            val pending = async(start = CoroutineStart.UNDISPATCHED) { runCatching {
                fetchPublicMusicPage("https://music.apple.com/tr/new", "en",
                    calls = Call.Factory { PendingCall(it).also { created -> calls += created } },
                    followRegionalRedirect = true)
            } }
            redirects.forEach { destination ->
                calls.last().reply(302, destination)
                kotlinx.coroutines.yield()
            }
            assertTrue(pending.await().isFailure)
            assertEquals(redirects.size, calls.size)
        }
    }
}
