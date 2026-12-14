package dev.amatv.ui

import android.view.KeyEvent
import android.view.SurfaceView
import androidx.annotation.OptIn
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import dev.amatv.R
import dev.amatv.integration.MusicVideoFailure
import dev.amatv.integration.MusicVideoSession
import dev.amatv.integration.MusicVideoUnavailable
import dev.amatv.model.Track
import kotlinx.coroutines.delay

private const val SEEK_STEP_MS = 10_000L
private const val CONTROLS_TIMEOUT_MS = 4_000L

/**
 * Full-screen music video. It owns its own window so remote transport keys reach the video,
 * not the paused song behind it. Back closes it; leaving the app pauses it.
 */
@OptIn(UnstableApi::class)
@Composable
internal fun MusicVideoScreen(
    video: Track,
    open: suspend (Track) -> Result<MusicVideoSession>,
    onClose: () -> Unit,
) {
    Dialog(onDismissRequest = onClose, properties = DialogProperties(
        usePlatformDefaultWidth = false, decorFitsSystemWindows = false, dismissOnClickOutside = false,
        windowTitle = "AMATV.MusicVideo",
    )) {
        val context = LocalContext.current
        var session by remember(video) { mutableStateOf<MusicVideoSession?>(null) }
        var failure by remember(video) { mutableStateOf<MusicVideoFailure?>(null) }
        LaunchedEffect(video) {
            open(video).fold(
                onSuccess = { session = it },
                onFailure = { failure = (it as? MusicVideoUnavailable)?.failure ?: MusicVideoFailure.Network },
            )
        }
        val player = remember(session) { session?.createPlayer(context) }
        var isPlaying by remember { mutableStateOf(false) }
        var paused by remember { mutableStateOf(false) }
        var buffering by remember { mutableStateOf(true) }
        var ended by remember { mutableStateOf(false) }
        var positionMs by remember { mutableLongStateOf(0L) }
        var durationMs by remember(video) { mutableLongStateOf(video.durationMs) }
        var aspect by remember { mutableFloatStateOf(16f / 9f) }
        var scrubMs by remember { mutableStateOf<Long?>(null) }
        DisposableEffect(player) {
            val current = player ?: return@DisposableEffect onDispose { }
            val listener = object : Player.Listener {
                override fun onEvents(player: Player, events: Player.Events) {
                    isPlaying = current.isPlaying
                    paused = !current.playWhenReady
                    buffering = current.playbackState == Player.STATE_BUFFERING ||
                        current.playbackState == Player.STATE_IDLE && failure == null
                    ended = current.playbackState == Player.STATE_ENDED
                    current.duration.takeIf { it > 0L }?.let { durationMs = it }
                }

                override fun onVideoSizeChanged(videoSize: VideoSize) {
                    if (videoSize.width > 0 && videoSize.height > 0) {
                        aspect = videoSize.width * videoSize.pixelWidthHeightRatio / videoSize.height
                    }
                }

                override fun onPlayerError(error: PlaybackException) {
                    if (session?.recover(current, error) == true) return
                    failure = MusicVideoSession.classify(error)
                }
            }
            current.addListener(listener)
            current.playWhenReady = true
            current.prepare()
            onDispose {
                current.removeListener(listener)
                current.release()
            }
        }
        LaunchedEffect(player) {
            val current = player ?: return@LaunchedEffect
            while (true) {
                positionMs = current.currentPosition.coerceAtLeast(0L)
                delay(250L)
            }
        }
        // Never continue as background audio: leaving the app pauses the video.
        val lifecycle = LocalLifecycleOwner.current.lifecycle
        val currentPlayer by rememberUpdatedState(player)
        DisposableEffect(lifecycle) {
            val observer = LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_STOP) currentPlayer?.pause()
            }
            lifecycle.addObserver(observer)
            onDispose { lifecycle.removeObserver(observer) }
        }

        var controlsVisible by remember { mutableStateOf(true) }
        var interactions by remember { mutableIntStateOf(0) }
        fun reveal() {
            controlsVisible = true
            interactions++
        }
        LaunchedEffect(interactions, isPlaying, failure, scrubMs) {
            if (isPlaying && failure == null && scrubMs == null) {
                delay(CONTROLS_TIMEOUT_MS)
                controlsVisible = false
            }
        }
        // Any pause, including leaving the app, keeps the controls up so the state is visible.
        LaunchedEffect(paused) { if (paused) reveal() }
        fun togglePlay() {
            val current = player ?: return
            if (ended) current.seekTo(0L)
            if (current.isPlaying) current.pause() else current.play()
            reveal()
        }
        fun seekBy(deltaMs: Long) {
            val current = player ?: return
            if (!current.isCurrentMediaItemSeekable) return
            val target = (current.currentPosition + deltaMs).coerceIn(0L, durationMs.coerceAtLeast(0L))
            current.seekTo(target)
            positionMs = target
            reveal()
        }

        val focus = remember { FocusRequester() }
        val windowFocused = LocalWindowInfo.current.isWindowFocused
        LaunchedEffect(windowFocused) {
            if (!windowFocused) return@LaunchedEffect
            repeat(4) {
                withFrameNanos { }
                if (runCatching { focus.requestFocus() }.getOrDefault(false)) return@LaunchedEffect
            }
        }

        Box(
            Modifier
                .fillMaxSize()
                .background(Color.Black)
                .automationId("music-video")
                .focusRequester(focus)
                .focusable()
                .onPreviewKeyEvent { event ->
                    val key = event.nativeKeyEvent
                    // Consumed here, before the viewport's own input tracking sees it.
                    LastInput.observe(key)
                    // Back reaches the dialog's own dismissal.
                    if (key.keyCode == KeyEvent.KEYCODE_BACK) return@onPreviewKeyEvent false
                    if (key.action != KeyEvent.ACTION_DOWN) return@onPreviewKeyEvent true
                    when (key.keyCode) {
                        KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER,
                        KeyEvent.KEYCODE_SPACE, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_HEADSETHOOK ->
                            if (key.repeatCount == 0) togglePlay()
                        KeyEvent.KEYCODE_MEDIA_PLAY -> { player?.play(); reveal() }
                        KeyEvent.KEYCODE_MEDIA_PAUSE -> { player?.pause(); reveal() }
                        KeyEvent.KEYCODE_MEDIA_STOP -> onClose()
                        KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_MEDIA_REWIND -> seekBy(-SEEK_STEP_MS)
                        KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> seekBy(SEEK_STEP_MS)
                        KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_VOLUME_MUTE ->
                            return@onPreviewKeyEvent false
                        else -> reveal()
                    }
                    true
                },
            contentAlignment = Alignment.Center,
        ) {
            if (player != null) {
                BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    val fitsWidth = maxWidth / maxHeight < aspect
                    AndroidView(
                        factory = { SurfaceView(it).apply { keepScreenOn = true } },
                        update = { player.setVideoSurfaceView(it) },
                        onRelease = { player.clearVideoSurfaceView(it) },
                        modifier = Modifier.aspectRatio(aspect, matchHeightConstraintsFirst = !fitsWidth),
                    )
                }
            }
            TvBrowseViewport {
                MusicVideoOverlay(
                    video = video,
                    controlsVisible = controlsVisible || failure != null || player == null,
                    loading = failure == null && (player == null || buffering),
                    isPlaying = isPlaying,
                    failure = failure,
                    positionMs = scrubMs ?: positionMs,
                    durationMs = durationMs,
                    scrubbing = scrubMs != null,
                    onTap = { if (controlsVisible) controlsVisible = false else reveal() },
                    onTogglePlay = ::togglePlay,
                    onClose = onClose,
                    onScrub = { fraction ->
                        if (player?.isCurrentMediaItemSeekable == true && durationMs > 0L) {
                            scrubMs = (durationMs * fraction).toLong()
                            reveal()
                        }
                    },
                    onScrubEnd = { commit ->
                        val target = scrubMs
                        scrubMs = null
                        if (commit && target != null) {
                            player?.seekTo(target)
                            positionMs = target
                        }
                        reveal()
                    },
                )
            }
        }
    }
}

@Composable
private fun MusicVideoOverlay(
    video: Track,
    controlsVisible: Boolean,
    loading: Boolean,
    isPlaying: Boolean,
    failure: MusicVideoFailure?,
    positionMs: Long,
    durationMs: Long,
    scrubbing: Boolean,
    onTap: () -> Unit,
    onTogglePlay: () -> Unit,
    onClose: () -> Unit,
    onScrub: (Float) -> Unit,
    onScrubEnd: (Boolean) -> Unit,
) {
    val touch = LastInput.touch
    Box(Modifier.fillMaxSize().pointerInput(Unit) { detectTapGestures { onTap() } }) {
        if (loading) CircularProgressIndicator(Modifier.align(Alignment.Center).size(40.dp),
            color = Color.White, strokeWidth = 3.dp)
        failure?.let {
            Column(Modifier.align(Alignment.Center).widthIn(max = 520.dp).padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(stringResource(failure.message()), color = Color.White, fontSize = 20.sp,
                    lineHeight = 27.sp, fontWeight = FontWeight.SemiBold)
                if (!touch) Text(stringResource(R.string.music_video_back_hint),
                    color = Color.White.copy(alpha = .6f), fontSize = 14.sp)
            }
        }
        AnimatedVisibility(controlsVisible, Modifier.fillMaxSize(), enter = fadeIn(), exit = fadeOut()) {
            Box(Modifier.fillMaxSize()) {
                Box(Modifier.fillMaxWidth().height(200.dp).align(Alignment.BottomCenter)
                    .background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = .78f)))))
                if (touch) Box(Modifier.align(Alignment.TopStart).padding(start = 32.dp, top = 24.dp)) {
                    OverlayButton(onClose, 44.dp, "music-video-close") {
                        Icon(Icons.Rounded.KeyboardArrowDown, stringResource(R.string.player_close),
                            tint = Color.White, modifier = Modifier.size(30.dp))
                    }
                }
                if (failure == null && !loading && (touch || !isPlaying)) Box(Modifier.align(Alignment.Center)) {
                    OverlayButton(onTogglePlay, 72.dp, "music-video-play") {
                        Icon(if (isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                            stringResource(if (isPlaying) R.string.music_video_pause else R.string.music_video_play),
                            tint = Color.White, modifier = Modifier.size(44.dp))
                    }
                }
                Column(Modifier.align(Alignment.BottomStart).fillMaxWidth()
                    .padding(start = 48.dp, end = 48.dp, bottom = 30.dp)) {
                    Text(video.title, color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.Bold,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(video.artist, color = Color.White.copy(alpha = .7f), fontSize = 15.sp,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Spacer(Modifier.height(14.dp))
                    if (failure == null) {
                        VideoProgress(positionMs, durationMs, scrubbing, onScrub, onScrubEnd)
                        Row(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text(formatVideoTime(positionMs), color = Color.White.copy(alpha = .7f), fontSize = 13.sp)
                            Text("-" + formatVideoTime((durationMs - positionMs).coerceAtLeast(0L)),
                                color = Color.White.copy(alpha = .7f), fontSize = 13.sp)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun VideoProgress(
    positionMs: Long,
    durationMs: Long,
    scrubbing: Boolean,
    onScrub: (Float) -> Unit,
    onScrubEnd: (Boolean) -> Unit,
) {
    val scrub by rememberUpdatedState(onScrub)
    val end by rememberUpdatedState(onScrubEnd)
    val fraction = if (durationMs > 0L) (positionMs.toFloat() / durationMs).coerceIn(0f, 1f) else 0f
    // A tall touch target around a thin bar; tapping or dragging scrubs, lifting seeks.
    Box(Modifier.fillMaxWidth().height(24.dp).automationId("music-video-progress").pointerInput(Unit) {
        awaitEachGesture {
            val down = awaitFirstDown()
            down.consume()
            scrub((down.position.x / size.width).coerceIn(0f, 1f))
            var committed = false
            while (true) {
                val event = awaitPointerEvent()
                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                change.consume()
                if (!change.pressed) { committed = true; break }
                scrub((change.position.x / size.width).coerceIn(0f, 1f))
            }
            end(committed)
        }
    }, contentAlignment = Alignment.CenterStart) {
        val height = if (scrubbing) 8.dp else 4.dp
        val shape = RoundedCornerShape(50)
        Box(Modifier.fillMaxWidth().height(height).background(Color.White.copy(alpha = .25f), shape))
        Box(Modifier.fillMaxWidth(fraction).height(height).background(Color.White, shape))
    }
}

@Composable
private fun OverlayButton(onClick: () -> Unit, size: androidx.compose.ui.unit.Dp, id: String,
    content: @Composable () -> Unit) {
    val click by rememberUpdatedState(onClick)
    Box(Modifier.automationId(id).size(size).background(Color.Black.copy(alpha = .45f), CircleShape)
        .pointerInput(Unit) { detectTapGestures { click() } }, contentAlignment = Alignment.Center) {
        content()
    }
}

private fun MusicVideoFailure.message(): Int = when (this) {
    MusicVideoFailure.Unavailable -> R.string.music_video_unavailable
    MusicVideoFailure.Network -> R.string.music_video_network
    MusicVideoFailure.Authorization -> R.string.music_video_authorization
    MusicVideoFailure.Unsupported -> R.string.music_video_unsupported
    MusicVideoFailure.Unexpected -> R.string.music_video_failed
}

private fun formatVideoTime(ms: Long): String {
    val seconds = ms.coerceAtLeast(0L) / 1_000L
    return "%d:%02d".format(seconds / 60, seconds % 60)
}
