package dev.amatv.integration

import android.content.Context
import android.media.MediaCodec
import android.media.MediaDrm
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Surface
import androidx.annotation.StringRes
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.ExoPlayer
import dev.amatv.R
import dev.amatv.i18n.AppText
import dev.amatv.integration.audio.WidevineKeyUriCollector
import dev.amatv.integration.audio.appleWidevineHlsFactory
import dev.amatv.model.Track
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

/**
 * How a music video failed, and what the shared queue runtime should do about it. A video the
 * account or display cannot play is skipped like an unavailable song; transport failures retry.
 */
internal enum class MusicVideoFailure(val playbackKind: PlaybackFailureKind, @param:StringRes val message: Int) {
    Unavailable(PlaybackFailureKind.TrackUnavailable, R.string.music_video_unavailable),
    Network(PlaybackFailureKind.Network, R.string.music_video_network),
    // A rejected video licence is specific to this item: songs keep playing, so never ask to sign in.
    Authorization(PlaybackFailureKind.TrackUnavailable, R.string.music_video_authorization),
    Unsupported(PlaybackFailureKind.TrackUnavailable, R.string.music_video_unsupported),
    Unexpected(PlaybackFailureKind.Unexpected, R.string.music_video_failed);

    companion object {
        /** Exception messages and causes may include signed asset URLs: classify by code only. */
        fun of(errorCode: Int): MusicVideoFailure = when (errorCode) {
            in 2000..2999 -> Network
            in 6000..6999 -> Authorization
            in 3000..5999 -> Unsupported
            else -> Unexpected
        }
    }
}

/** A resolution failure, shaped as a catalog verdict so the runtime skips or retries it. */
internal fun musicVideoPreparationFailure(failure: MusicVideoFailure): CatalogRequestException =
    CatalogRequestException(when (failure.playbackKind) {
        PlaybackFailureKind.Network -> CatalogFailureReason.Transient
        PlaybackFailureKind.Authorization -> CatalogFailureReason.Authorization
        else -> CatalogFailureReason.Unavailable
    }, AppText.text(failure.message))

/**
 * One app-owned music video at a time, as an ordinary queue occurrence. Queue identity, engine
 * selection and request generations stay in MusicServices, exactly as for AppleHlsPlayer.
 */
@UnstableApi
internal class AppleMusicVideoEngine(context: Context) {
    private val appContext = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val sequence = AtomicLong()
    // Player, request, surface and listener access is serialized on the main looper.
    private var player: ExoPlayer? = null
    private var request: Request? = null
    private var listener: ((PlaybackSnapshot) -> Unit)? = null
    private var surface: Surface? = null
    private val mutableAspect = MutableStateFlow<Float?>(null)

    /** width * pixelWidthHeightRatio / height of the current video; null when none is current. */
    val aspect: StateFlow<Float?> = mutableAspect.asStateFlow()

    private class Request(val generation: Long, val track: Track, val entryId: Long?, val asset: AppleMusicVideoAsset) {
        val mediaId = "apple-mv-$generation"
        var ready = false
        var failure: MusicVideoFailure? = null
        var bufferingSince: Long? = null
        var outputProtectionRetries = 0
    }

    private val poll = object : Runnable {
        override fun run() {
            val owner = request ?: return
            val current = player ?: return
            if (!owns(owner, current)) return
            val buffering = current.playWhenReady && current.playbackState == Player.STATE_BUFFERING
            val now = SystemClock.elapsedRealtime()
            if (!buffering) owner.bufferingSince = null
            else if (owner.bufferingSince == null) owner.bufferingSince = now
            else if (now - checkNotNull(owner.bufferingSince) >= BUFFER_TIMEOUT_MS) {
                owner.failure = MusicVideoFailure.Network
                current.pause()
            }
            emit(owner, current)
            if (owns(owner, current) && owner.failure == null) main.postDelayed(this, POLL_MS)
        }
    }

    suspend fun preparePlayback(
        track: Track,
        asset: AppleMusicVideoAsset,
        developerToken: String,
        userToken: String,
        positionMs: Long = 0L,
        playWhenReady: Boolean = true,
        currentAppEntryId: Long? = null,
    ): Long {
        val generation = sequence.incrementAndGet()
        // Opening a MediaDrm session is not free: keep it off the main thread.
        val protectedOutput = displayOutputsProtectedHd()
        return withContext(Dispatchers.Main.immediate) {
            currentCoroutineContext().ensureActive()
            if (generation != sequence.get()) throw CancellationException("Playback replaced")
            closePlayer()
            val owner = Request(generation, track, currentAppEntryId, asset)
            request = owner
            try {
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
                val current = ExoPlayer.Builder(appContext)
                    .setLooper(Looper.getMainLooper())
                    .setAudioAttributes(VIDEO_ATTRIBUTES, true)
                    .setHandleAudioBecomingNoisy(true)
                    .setWakeMode(C.WAKE_MODE_NETWORK)
                    .setMediaSourceFactory(sources)
                    .build()
                player = current
                // Apple's HD variants require HDCP: a display reporting none gets the unprotected ladder.
                if (!protectedOutput) capVideoSize(current, asset.unprotectedMaxSize)
                current.setVideoSurface(surface?.takeIf { it.isValid })
                current.addListener(object : Player.Listener {
                    override fun onVideoSizeChanged(videoSize: VideoSize) {
                        if (!owns(owner, current) || videoSize.width <= 0 || videoSize.height <= 0) return
                        mutableAspect.value = videoSize.width * videoSize.pixelWidthHeightRatio / videoSize.height
                    }

                    override fun onEvents(player: Player, events: Player.Events) {
                        if (!owns(owner, current)) return
                        if (current.playbackState == Player.STATE_READY) owner.ready = true
                        emit(owner, current)
                    }

                    override fun onPlayerError(error: PlaybackException) {
                        if (!owns(owner, current) || owner.failure != null) return
                        if (recoverOutputProtection(owner, current, error)) return
                        owner.failure = if (error.isInsufficientOutputProtection()) MusicVideoFailure.Unsupported
                            else MusicVideoFailure.of(error.errorCode)
                        emit(owner, current)
                    }
                })
                val item = MediaItem.Builder().setMediaId(owner.mediaId)
                    .setUri(asset.manifestUrl).setMimeType(MimeTypes.APPLICATION_M3U8)
                    .setDrmConfiguration(MediaItem.DrmConfiguration.Builder(C.WIDEVINE_UUID).build())
                    .build()
                current.setMediaItem(item, positionMs.coerceAtLeast(0L))
                current.playWhenReady = playWhenReady
                current.prepare()
                main.post(poll)
                emit(owner, current)
                generation
            } catch (error: Throwable) {
                if (request === owner) closePlayer()
                throw error
            }
        }
    }

    /**
     * The latest surface binds to the current and any later video. Null (or an invalid surface)
     * detaches it synchronously when called on the main thread; audio keeps playing.
     */
    fun setSurface(value: Surface?) = onMain {
        surface = value
        player?.setVideoSurface(value?.takeIf { it.isValid })
    }

    fun setPlaybackListener(value: ((PlaybackSnapshot) -> Unit)?) = onMain {
        listener = value
        val owner = request
        val current = player
        if (value != null && owner != null && current != null && owns(owner, current)) emit(owner, current)
    }

    fun play() = command { it.play() }
    fun pause() = command { it.pause() }
    fun seekTo(positionMs: Long) = command { it.seekTo(positionMs.coerceAtLeast(0L)) }

    fun release() {
        val released = sequence.incrementAndGet()
        mutableAspect.value = null
        onMain { if (sequence.get() == released) closePlayer() }
    }

    private fun command(action: (ExoPlayer) -> Unit) {
        val generation = sequence.get()
        onMain {
            val owner = request ?: return@onMain
            val current = player ?: return@onMain
            if (owner.generation == generation && owns(owner, current) && owner.failure == null) {
                owner.bufferingSince = null
                action(current)
                emit(owner, current)
            }
        }
    }

    /**
     * A display without HDCP fails decryption with insufficient output protection: step down to
     * the variants Apple serves without HDCP and resume at the same position, instead of failing.
     */
    private fun recoverOutputProtection(owner: Request, current: ExoPlayer, error: PlaybackException): Boolean {
        if (!error.isInsufficientOutputProtection() || owner.outputProtectionRetries >= MAX_PROTECTION_RETRIES) return false
        owner.outputProtectionRetries++
        val failedHeight = (error as? ExoPlaybackException)?.rendererFormat?.height?.takeIf { it > 0 }
        val unprotected = owner.asset.unprotectedMaxSize
        when {
            unprotected != null && owner.outputProtectionRetries == 1 -> capVideoSize(current, unprotected)
            failedHeight != null -> capVideoSize(current, Int.MAX_VALUE to failedHeight - 1)
            else -> return false
        }
        owner.bufferingSince = null
        current.prepare()
        return true
    }

    private fun capVideoSize(current: ExoPlayer, size: Pair<Int, Int>?) {
        val (width, height) = size ?: return
        current.trackSelectionParameters = current.trackSelectionParameters.buildUpon()
            .setMaxVideoSize(width, height).build()
    }

    private fun owns(owner: Request, current: ExoPlayer): Boolean =
        request === owner && player === current && owner.generation == sequence.get()

    private fun emit(owner: Request, current: ExoPlayer) {
        if (!owns(owner, current)) return
        val failure = owner.failure
        listener?.invoke(PlaybackSnapshot(
            currentTrack = owner.track,
            hasPlayerCurrentTrack = current.currentMediaItem?.mediaId == owner.mediaId,
            positionMs = current.currentPosition.coerceAtLeast(0L),
            durationMs = current.duration.takeIf { it > 0L } ?: owner.track.durationMs,
            isPlaying = failure == null && current.isPlaying,
            isBuffering = failure == null && current.playbackState == Player.STATE_BUFFERING,
            canSkipNext = false,
            canSkipPrevious = false,
            errorMessage = failure?.let { AppText.text(it.message) },
            isEnded = failure == null && current.playbackState == Player.STATE_ENDED,
            requestGeneration = owner.generation,
            isPrepared = owner.ready && failure == null,
            failureKind = failure?.playbackKind,
            canSeek = current.isCurrentMediaItemSeekable,
            appQueueEntryId = owner.entryId,
        ))
    }

    private fun closePlayer() {
        request = null
        mutableAspect.value = null
        main.removeCallbacks(poll)
        val previous = player
        player = null
        previous?.release()
    }

    private fun onMain(action: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) action() else main.post(action)
    }

    companion object {
        private const val POLL_MS = 250L
        private const val BUFFER_TIMEOUT_MS = 30_000L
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
            var depth = 0
            while (cause != null && depth++ < 8) {
                if (cause is MediaCodec.CryptoException &&
                    cause.errorCode == MediaCodec.CryptoException.ERROR_INSUFFICIENT_OUTPUT_PROTECTION) return true
                cause = cause.cause
            }
            return false
        }
    }
}
