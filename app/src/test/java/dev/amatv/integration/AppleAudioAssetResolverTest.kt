package dev.amatv.integration

import dev.amatv.model.Track
import java.util.Base64
import java.util.Collections
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test

class AppleAudioAssetResolverTest {
    private val song = Track("apple:1", "Song", "Artist", "Album", 1, emptyList(), emptyList(), catalogId = "1")
    private val paths: MutableList<String> = Collections.synchronizedList(mutableListOf())

    /** The song exists but lists no enhanced playlist, as most songs do. */
    private val calls = OkHttpClient.Builder().addInterceptor { chain ->
        val url = chain.request().url
        paths += url.encodedPath
        val attributes = if (url.host == "amp-api.music.apple.com") "{}"
            else """{"playParams":{"id":"1","kind":"song"}}"""
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
            .body("""{"data":[{"id":"1","attributes":$attributes}]}""".toResponseBody("application/json".toMediaType()))
            .build()
    }.build()

    private fun webToken(): AppleWebPlaybackTokenClient {
        fun encode(value: String) = Base64.getUrlEncoder().withoutPadding().encodeToString(value.toByteArray())
        val token = "${encode("""{"alg":"ES256"}""")}.${encode("""{"exp":4102444800}""")}.fixture"
        return AppleWebPlaybackTokenClient { url -> if (url.endsWith("/browse")) "<script src='/assets/a.js'></script>" else token }
    }

    @Test fun aSongWithoutAtmosNeverOpensAPlaybackSession() = runBlocking {
        val resolver = AppleAudioAssetResolver({ "tw" }, webToken(), calls)
        assertNull(resolver.resolve(song, "developer", "user", AudioQualitySelection(atmosEnabled = true)))
        assertTrue("/v1/catalog/tw/songs/1" in paths)
        assertFalse(paths.any { "play/assets" in it })
    }

    @Test fun theDefaultQualityAsksNothing() = runBlocking {
        val resolver = AppleAudioAssetResolver({ "tw" }, webToken(), calls)
        assertNull(resolver.resolve(song, "developer", "user", AudioQualitySelection()))
        assertTrue(paths.isEmpty())
    }
}
