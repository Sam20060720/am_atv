package dev.amatv.integration

import android.content.Context
import android.media.MediaCodec
import android.media.MediaDrm
import android.os.Build
import android.os.Looper
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.ExoPlayer
import dev.amatv.integration.audio.WidevineKeyUriCollector
import dev.amatv.integration.audio.appleWidevineHlsFactory

enum class MusicVideoFailure { Unavailable, Network, Authorization, Unsupported, Unexpected }

/** One resolved video with the credentials it was resolved for. Tokens never leave this object. */
@UnstableApi
class MusicVideoSession internal constructor(
    private val asset: AppleMusicVideoAsset,
    private val developerToken: String,
    private val userToken: String,
) {
    /**
     * Builds a player for this video. It owns audio focus while it plays, so it never
     * continues as background audio: the caller pauses it when its screen stops.
     */
    fun createPlayer(context: Context): ExoPlayer {
        val keys = WidevineKeyUriCollector()
        val sources = appleWidevineHlsFactory(
            licenseEndpoint = asset.licenseEndpoint,
            certificate = asset.widevineCertificate,
            adamId = asset.adamId,
            developerToken = developerToken,
            userToken = userToken,
            assetSession = null,
            referenceFor = keys::referenceFor,
            onPlaylistText = keys::observe,
            substituteZeroKeyIds = setOf(C.TRACK_TYPE_AUDIO, C.TRACK_TYPE_VIDEO),
        )
        val player = ExoPlayer.Builder(context.applicationContext)
            .setLooper(Looper.getMainLooper())
            .setAudioAttributes(VIDEO_ATTRIBUTES, true)
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .setMediaSourceFactory(sources)
            .build()
        if (!displayOutputsProtectedHd()) capToUnprotected(player)
        player.setMediaItem(MediaItem.Builder().setMediaId("apple-mv-${asset.adamId}")
            .setUri(asset.manifestUrl).setMimeType(MimeTypes.APPLICATION_M3U8)
            .setDrmConfiguration(MediaItem.DrmConfiguration.Builder(C.WIDEVINE_UUID).build())
            .build())
        return player
    }

    private var outputProtectionRetries = 0

    /**
     * Apple requires HDCP for its HD variants. A display without it fails decryption with
     * insufficient output protection: step down to the variants Apple serves without HDCP and
     * resume from the same position, instead of ending the video.
     */
    fun recover(player: ExoPlayer, error: PlaybackException): Boolean {
        if (!error.isInsufficientOutputProtection() || outputProtectionRetries >= MAX_PROTECTION_RETRIES) return false
        outputProtectionRetries++
        val failedHeight = (error as? ExoPlaybackException)?.rendererFormat?.height?.takeIf { it > 0 }
        val unprotected = asset.unprotectedMaxSize
        val parameters = player.trackSelectionParameters.buildUpon()
        if (unprotected != null && outputProtectionRetries == 1) {
            parameters.setMaxVideoSize(unprotected.first, unprotected.second)
        } else if (failedHeight != null) {
            parameters.setMaxVideoSize(Int.MAX_VALUE, failedHeight - 1)
        } else {
            return false
        }
        player.trackSelectionParameters = parameters.build()
        player.prepare()
        return true
    }

    private fun capToUnprotected(player: ExoPlayer) {
        val (width, height) = asset.unprotectedMaxSize ?: return
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setMaxVideoSize(width, height).build()
    }

    override fun toString(): String = "MusicVideoSession"

    companion object {
        private const val MAX_PROTECTION_RETRIES = 4
        private val VIDEO_ATTRIBUTES = AudioAttributes.Builder().setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build()

        /** Apple music videos are Widevine-only on Android. */
        fun deviceSupported(): Boolean = runCatching { MediaDrm.isCryptoSchemeSupported(C.WIDEVINE_UUID) }
            .getOrDefault(false)

        /** False only when the connected display reports no HDCP; unknown is not a reason to downgrade. */
        private fun displayOutputsProtectedHd(): Boolean {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return true
            val drm = runCatching { MediaDrm(C.WIDEVINE_UUID) }.getOrNull() ?: return true
            return try {
                drm.connectedHdcpLevel != MediaDrm.HDCP_NONE
            } catch (_: Exception) {
                true
            } finally {
                drm.close()
            }
        }

        private fun PlaybackException.isInsufficientOutputProtection(): Boolean {
            var cause: Throwable? = this
            while (cause != null) {
                if (cause is MediaCodec.CryptoException &&
                    cause.errorCode == MediaCodec.CryptoException.ERROR_INSUFFICIENT_OUTPUT_PROTECTION) return true
                cause = cause.cause
            }
            return false
        }

        /** Exception messages and causes may include signed asset URLs: classify only. */
        fun classify(error: PlaybackException): MusicVideoFailure = when (error.errorCode) {
            in 2000..2999 -> MusicVideoFailure.Network
            in 6000..6999 -> MusicVideoFailure.Authorization
            in 4000..4999 -> MusicVideoFailure.Unsupported
            in 3000..3999, in 5000..5999 -> MusicVideoFailure.Unsupported
            else -> MusicVideoFailure.Unexpected
        }
    }
}

class MusicVideoUnavailable(val failure: MusicVideoFailure) : Exception("Music video unavailable: $failure")
