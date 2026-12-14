package dev.amatv.integration

import dev.amatv.integration.audio.appleHttpsUri
import dev.amatv.integration.audio.assetHttpsUri
import dev.amatv.model.CatalogKind
import dev.amatv.model.Track
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeout
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

/** Process-local. Never serialize or log its signed URLs or certificate. */
internal class AppleMusicVideoAsset(
    val adamId: String,
    val manifestUrl: String,
    val licenseEndpoint: String,
    val widevineCertificate: ByteArray?,
    /** Largest variant Apple serves without HDCP, for displays that cannot output protected HD. */
    val unprotectedMaxSize: Pair<Int, Int>?,
) {
    override fun toString(): String = "AppleMusicVideoAsset"
}

internal sealed interface MusicVideoResolution {
    data class Ready(val asset: AppleMusicVideoAsset) : MusicVideoResolution
    /** The account cannot stream this video, e.g. no subscription or not sold in its storefront. */
    data object Unavailable : MusicVideoResolution
    data object Failed : MusicVideoResolution
}

/**
 * Music videos are not exposed by the bundled MusicKit SDK. Apple's web playback service returns
 * the same Widevine HLS asset and license endpoint the web player uses for one video adamId.
 */
internal class AppleMusicVideoResolver {
    private val transport = CatalogHttpTransport(playbackCatalogHttpClient)

    suspend fun resolve(video: Track, developer: String, user: String): MusicVideoResolution {
        if (video.catalogKind != CatalogKind.MusicVideo) return MusicVideoResolution.Unavailable
        val adamId = video.catalogId?.takeIf { it.matches(NUMERIC) } ?: return MusicVideoResolution.Unavailable
        return try {
            withTimeout(15_000L) {
                val body = JSONObject().put("salableAdamId", adamId).toString()
                val reply = transport.execute(Request.Builder().url(WEB_PLAYBACK)
                    .post(body.toRequestBody("application/json".toMediaType()))
                    .header("Authorization", "Bearer $developer")
                    .header("X-Apple-Music-User-Token", user)
                    .header("Origin", "https://music.apple.com")
                    .header("Referer", "https://music.apple.com/")
                    .header("User-Agent", PLAYBACK_USER_AGENT)
                    .header("Accept", "application/json")
                    .build(), MAX_JSON_BYTES)
                if (reply.status == 401 || reply.status == 403) return@withTimeout MusicVideoResolution.Unavailable
                if (reply.status != 200) return@withTimeout MusicVideoResolution.Failed
                val item = JSONObject(reply.body).optJSONArray("songList")?.optJSONObject(0)
                    ?: return@withTimeout MusicVideoResolution.Unavailable
                if (item.optString("songId").takeIf { it.isNotBlank() }?.let { it != adamId } == true) {
                    return@withTimeout MusicVideoResolution.Failed
                }
                val manifest = item.optString("hls-playlist-url").takeIf { assetHttpsUri(it) != null }
                    ?: return@withTimeout MusicVideoResolution.Unavailable
                val license = item.optString("hls-key-server-url").takeIf { appleHttpsUri(it) != null }
                    ?: return@withTimeout MusicVideoResolution.Unavailable
                val certificate = item.optString("widevine-cert-url").takeIf { assetHttpsUri(it) != null }
                    ?.let { runCatching { readAppleCertificate(it) }.getOrNull() }
                val unprotected = runCatching { unprotectedMaxSize(manifest) }.getOrNull()
                MusicVideoResolution.Ready(AppleMusicVideoAsset(adamId, manifest, license, certificate, unprotected))
            }
        } catch (cancelled: CancellationException) {
            // A timeout is a failure; an external cancellation keeps propagating.
            if (cancelled is kotlinx.coroutines.TimeoutCancellationException) MusicVideoResolution.Failed
            else throw cancelled
        } catch (_: Exception) {
            // URLs, account data and server bodies never reach diagnostics or UI.
            MusicVideoResolution.Failed
        }
    }

    /** Reads only the public variant ladder; no account header goes to the asset host. */
    private suspend fun unprotectedMaxSize(manifest: String): Pair<Int, Int>? {
        val reply = transport.execute(Request.Builder().url(manifest).build(), MAX_PLAYLIST_BYTES)
        if (reply.status != 200) return null
        return unprotectedMaxSize(reply.body.lineSequence())
    }

    internal companion object {
        fun unprotectedMaxSize(lines: Sequence<String>): Pair<Int, Int>? = lines.map(String::trim)
            .filter { it.startsWith("#EXT-X-STREAM-INF:") }
            .map { it.substringAfter(':') }
            .filter { attribute ->
                val hdcp = Regex("(?:^|,)HDCP-LEVEL=([A-Z0-9-]+)").find(attribute)?.groupValues?.get(1)
                hdcp == null || hdcp == "NONE"
            }
            .mapNotNull { Regex("(?:^|,)RESOLUTION=(\\d+)x(\\d+)").find(it)?.destructured }
            .map { (width, height) -> width.toInt() to height.toInt() }
            .maxByOrNull { (width, height) -> width.toLong() * height }

        private const val MAX_PLAYLIST_BYTES = 2 * 1024 * 1024
        val NUMERIC = Regex("[0-9]+")
        const val WEB_PLAYBACK = "https://play.itunes.apple.com/WebObjects/MZPlay.woa/wa/webPlayback"
        const val MAX_JSON_BYTES = 512 * 1024
        const val PLAYBACK_USER_AGENT = "Mozilla/5.0 (Linux; Android 12; TV) " +
            "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/142 Safari/537.36"
    }
}
