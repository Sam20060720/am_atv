package dev.amatv.integration.audio

import android.media.MediaDrm
import android.util.Base64
import androidx.media3.common.C
import androidx.media3.common.DrmInitData
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.drm.DefaultDrmSessionManager
import androidx.media3.exoplayer.drm.ExoMediaDrm
import androidx.media3.exoplayer.drm.FrameworkMediaDrm
import androidx.media3.exoplayer.drm.UnsupportedDrmException
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.hls.playlist.HlsPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistParserFactory
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.ParsingLoadable
import java.io.ByteArrayInputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/** Apple's encrypted HLS is Widevine-only on Android; some TVs ship without that plugin. */
internal val widevineSupported: Boolean by lazy {
    runCatching { MediaDrm.isCryptoSchemeSupported(C.WIDEVINE_UUID) }.getOrDefault(false)
}

/**
 * One Apple Widevine HLS item: the license exchange, the service certificate and the
 * content reference each key request must carry. Shared by song and music video playback.
 *
 * [referenceFor] maps the Widevine init data ExoPlayer hands to the CDM back to the exact
 * key URI string Apple's license service expects as `uri`.
 */
@UnstableApi
internal fun appleWidevineHlsFactory(
    licenseEndpoint: String,
    certificate: ByteArray?,
    adamId: String,
    developerToken: String,
    userToken: String,
    assetSession: AssetPlaybackSession?,
    referenceFor: (ByteArray) -> String?,
    /** Raw text of each playlist before it is parsed; for collecting key URIs as variants load. */
    onPlaylistText: ((String) -> Unit)? = null,
    /** Apple's music-video audio, like its song audio, can carry all-zero key IDs. */
    substituteZeroKeyIds: Set<Int> = setOf(C.TRACK_TYPE_AUDIO),
): HlsMediaSource.Factory {
    val routes = ConcurrentHashMap<String, String>()
    val sessions = ConcurrentHashMap<String, String>()
    val callback = AppleWidevineCallback(licenseEndpoint, developerToken, userToken, adamId,
        contentReferenceForRequest = { challenge ->
            checkNotNull(routes.remove(digest(challenge))) { "Unmatched DRM request" }
        }, assetSession = assetSession)
    val manager = DefaultDrmSessionManager.Builder()
        .setUuidAndExoMediaDrmProvider(C.WIDEVINE_UUID) { uuid ->
            val framework = try {
                FrameworkMediaDrm.newInstance(uuid)
            } catch (error: UnsupportedDrmException) {
                // This runs on ExoPlayer's playback thread, which reports runtime exceptions
                // through onPlayerError but lets a checked one kill the process.
                throw IllegalStateException("Widevine is unavailable", error)
            }
            try {
                certificate?.let {
                    framework.setPropertyByteArray("serviceCertificate", it)
                    framework.setPropertyString("privacyMode", "enable")
                }
            } catch (error: Throwable) {
                // A failed provider is never handed to the session manager to release.
                framework.release()
                throw error
            }
            object : ExoMediaDrm by framework {
                override fun getKeyRequest(scope: ByteArray, schemeDatas: List<DrmInitData.SchemeData>?,
                    keyType: Int, optionalParameters: HashMap<String, String>?): ExoMediaDrm.KeyRequest {
                    val response = framework.getKeyRequest(scope, schemeDatas, keyType, optionalParameters)
                    val matches = schemeDatas.orEmpty().mapNotNull { scheme ->
                        scheme.data?.let(referenceFor)
                    }.distinct()
                    val scopeKey = digest(scope)
                    // Only a previously-bound session can resolve an init-data-free renewal.
                    val reference = matches.singleOrNull()
                        ?: sessions[scopeKey].takeIf { schemeDatas.isNullOrEmpty() }
                    if (reference != null) {
                        sessions[scopeKey] = reference
                        routes[digest(response.data)] = reference
                    }
                    return response
                }

                override fun closeSession(sessionId: ByteArray) {
                    sessions.remove(digest(sessionId))
                    framework.closeSession(sessionId)
                }
            }
        }
        .setMultiSession(true)
        // The caller owns any fallback; never loop on rejected authorization.
        .setLoadErrorHandlingPolicy(DefaultLoadErrorHandlingPolicy(0))
        .build(callback)
    val identifiers = HlsContentIdResolver()
    val playlists = identifiers.playlistFactory().let { parsers ->
        if (onPlaylistText == null) parsers else observingText(parsers, onPlaylistText)
    }
    return HlsMediaSource.Factory(identifiers.dataSourceFactory(DefaultHttpDataSource.Factory()
        .setConnectTimeoutMs(8_000).setReadTimeoutMs(8_000)))
        .setPlaylistParserFactory(playlists)
        .setExtractorFactory(ContentIdExtractorFactory(identifiers::currentId, substituteZeroKeyIds) { _, _ -> })
        .setDrmSessionManagerProvider { manager }
}

/** Static references read from one prefetched rendition playlist. */
internal fun staticReferenceLookup(references: List<String>): (ByteArray) -> String? {
    val decoded = references.distinct().map { it to Base64.decode(it.substringAfter(','), Base64.DEFAULT) }
    require(decoded.isNotEmpty()) { "Missing content reference" }
    return { data -> decoded.singleOrNull { (_, init) -> init.contentEquals(data) }?.first }
}

/** Collects Widevine `data:` key URIs from every playlist the player loads. */
internal class WidevineKeyUriCollector {
    private val byInitData = ConcurrentHashMap<String, String>()

    fun observe(playlist: String) {
        playlist.lineSequence().map(String::trim)
            .filter { it.startsWith("#EXT-X-KEY:") || it.startsWith("#EXT-X-SESSION-KEY:") }
            .map { it.substringAfter(':') }
            .filter { hlsAttribute(it, "KEYFORMAT") == WIDEVINE_KEY_FORMAT }
            .mapNotNull { hlsAttribute(it, "URI") }
            .filter { it.startsWith("data:") && ";base64," in it }
            .forEach { uri ->
                runCatching { Base64.decode(uri.substringAfter(','), Base64.DEFAULT) }.getOrNull()
                    ?.takeIf { it.isNotEmpty() }
                    ?.let { byInitData[digest(it)] = uri }
            }
    }

    fun referenceFor(initData: ByteArray): String? = byInitData[digest(initData)]

    val isEmpty: Boolean get() = byInitData.isEmpty()
}

internal const val WIDEVINE_KEY_FORMAT = "urn:uuid:edef8ba9-79d6-4ace-a3c8-27dcd51d21ed"

internal fun hlsAttribute(value: String, name: String): String? =
    Regex("(?:^|,)\\s*$name\\s*=\\s*(?:\"([^\"]*)\"|([^,]*))").find(value)
        ?.let { it.groups[1]?.value ?: it.groups[2]?.value?.trim() }

private const val MAX_PLAYLIST_BYTES = 4 * 1024 * 1024

@UnstableApi
private fun observingText(original: HlsPlaylistParserFactory, observe: (String) -> Unit): HlsPlaylistParserFactory {
    fun wrap(parser: ParsingLoadable.Parser<HlsPlaylist>) = ParsingLoadable.Parser<HlsPlaylist> { uri, input ->
        val bytes = input.readNBytesCompat(MAX_PLAYLIST_BYTES)
        observe(String(bytes, Charsets.UTF_8))
        parser.parse(uri, ByteArrayInputStream(bytes))
    }
    return object : HlsPlaylistParserFactory {
        override fun createPlaylistParser() = wrap(original.createPlaylistParser())
        override fun createPlaylistParser(multivariantPlaylist: HlsMultivariantPlaylist,
            previousMediaPlaylist: HlsMediaPlaylist?) =
            wrap(original.createPlaylistParser(multivariantPlaylist, previousMediaPlaylist))
    }
}

private fun java.io.InputStream.readNBytesCompat(limit: Int): ByteArray {
    val output = java.io.ByteArrayOutputStream()
    val buffer = ByteArray(16 * 1024)
    while (true) {
        val count = read(buffer)
        if (count < 0) break
        if (output.size() + count > limit) throw IOException("Playlist exceeds size limit")
        output.write(buffer, 0, count)
    }
    return output.toByteArray()
}

private fun digest(data: ByteArray): String = Base64.encodeToString(
    MessageDigest.getInstance("SHA-256").digest(data), Base64.NO_WRAP)
