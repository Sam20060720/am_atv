package dev.amatv.integration

import android.util.Log
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

/**
 * Lets only one key request per song run at a time.
 *
 * The SDK remembers a single open key exchange per song id, but it starts another request for
 * the same song whenever it rebuilds its preloaded item, for example after a seek, while the
 * discarded one is still running. An answer is then paired with the other request's exchange,
 * and the song fails with component error -42668 as soon as it starts.
 */
internal class SongKeyRequests(private val maxWaitMs: Long = 10_000L) {
    private val locks = Array(16) { ReentrantLock() }

    fun <T> run(songId: String, request: () -> T): T {
        val lock = locks[Math.floorMod(songId.hashCode(), locks.size)]
        val held = try {
            lock.tryLock(maxWaitMs, TimeUnit.MILLISECONDS)
        } catch (discarded: InterruptedException) {
            // The SDK interrupts a load that it no longer needs.
            Thread.currentThread().interrupt()
            throw CancellationException("Key request discarded")
        }
        // The SDK's key connections have no timeout, so a dead one must not block the song forever.
        try { return request() } finally { if (held) lock.unlock() }
    }

    /** [real]'s request method takes the song id as its first text argument. */
    fun wrap(api: Class<*>, real: Any): Any =
        Proxy.newProxyInstance(api.classLoader, arrayOf(api)) { _, method, args ->
            fun call(): Any? = try {
                method.invoke(real, *args.orEmpty())
            } catch (error: InvocationTargetException) { throw error.targetException }
            val songId = args?.firstNotNullOfOrNull { it as? String }
            if (songId == null) call() else run(songId, ::call)
        }

    companion object {
        private const val TAG = "AMATV-MusicKit"
        private const val KEY_SESSION = "com.apple.android.music.foothill.a"

        /** The SDK shares one key session between all its players, so one replacement covers them. */
        @Synchronized
        fun installInSdk() {
            runCatching {
                val holder = Class.forName(KEY_SESSION)
                val real = checkNotNull(holder.getMethod("a").invoke(null))
                if (Proxy.isProxyClass(real.javaClass)) return
                val shared = holder.getDeclaredField("a").apply { isAccessible = true }
                shared.set(null, SongKeyRequests().wrap(shared.type, real))
            }.onFailure { Log.w(TAG, "Key requests stay unordered (${it.javaClass.simpleName})") }
        }
    }
}
