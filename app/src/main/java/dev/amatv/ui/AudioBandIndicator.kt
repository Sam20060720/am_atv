package dev.amatv.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import dev.amatv.integration.AudioSpectrum
import kotlin.math.abs
import kotlin.math.exp

/** True where no spectrum is captured, so [AudioBandIndicator] animates without one. */
internal val LocalSimulatedAudioBands = compositionLocalOf { false }

/**
 * A compact, bottom-anchored view of the playing song's measured low/mid/high bands.
 * With [simulated] (music motion turned off, or no capture permission) there is
 * nothing to measure, so the bars play a decorative rhythm while music plays.
 */
@Composable
internal fun AudioBandIndicator(
    isPlaying: Boolean,
    audioSpectrum: () -> AudioSpectrum,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    simulated: Boolean = LocalSimulatedAudioBands.current,
) {
    val started = rememberMotionLifecycleStarted()

    val envelope = remember { AudioBandEnvelope() }
    val redraw = remember { mutableIntStateOf(0) }
    val latestSpectrum by rememberUpdatedState(audioSpectrum)
    LaunchedEffect(isPlaying, enabled, started, simulated) {
        if (!enabled || !started) {
            if (envelope.reset()) redraw.intValue++
            return@LaunchedEffect
        }
        var previousFrame = 0L
        while (isPlaying || !envelope.isFlat) {
            withFrameNanos { now ->
                if (previousFrame != 0L && (now - previousFrame) < 30_000_000L) return@withFrameNanos
                val elapsedMs = if (previousFrame == 0L) 16.667f else (now - previousFrame) / 1_000_000f
                previousFrame = now
                val sample = if (isPlaying) latestSpectrum() else SilentAudioBands
                if (envelope.advance(sample, isPlaying, elapsedMs, simulated)) redraw.intValue++
            }
        }
    }

    Canvas(modifier.size(width = 13.dp, height = 12.dp)) {
        // The generation is observed only in drawing. Audio frames never
        // recompose or remeasure the neighbouring artist label or player card.
        redraw.intValue
        val width = size.width * (2.4f / 13f)
        val gap = size.width * (2.3f / 13f)
        val left = (size.width - width * 3f - gap * 2f) / 2f
        val restHeight = minOf(size.height, width * (1.4f / 2.4f))
        val tint = Color.White.copy(alpha = .76f)
        for (band in 0..2) {
            val amount = when (band) {
                0 -> envelope.bass
                1 -> envelope.mid
                else -> envelope.treble
            }
            val height = restHeight + (size.height - restHeight) * amount
            drawRoundRect(
                color = tint,
                topLeft = Offset(left + band * (width + gap), size.height - height),
                size = Size(width, height),
                cornerRadius = CornerRadius(width / 2f, width / 2f),
            )
        }
    }
}

private val SilentAudioBands = AudioSpectrum()

/**
 * Allocation-free visual envelope. Measured silence never supplies synthetic
 * movement; only an explicitly simulated indicator does, and only while playing.
 */
internal class AudioBandEnvelope {
    private val averageEnergy = FloatArray(3)
    private val initialized = BooleanArray(3)
    private var simulatedClockMs = 0f
    var bass = 0f
        private set
    var mid = 0f
        private set
    var treble = 0f
        private set
    val isFlat: Boolean get() = bass == 0f && mid == 0f && treble == 0f

    fun reset(): Boolean {
        val changed = !isFlat
        averageEnergy.fill(0f)
        initialized.fill(false)
        simulatedClockMs = 0f
        bass = 0f
        mid = 0f
        treble = 0f
        return changed
    }

    fun advance(sample: AudioSpectrum, playing: Boolean, elapsedMs: Float, simulated: Boolean = false): Boolean {
        val dt = elapsedMs.takeIf(Float::isFinite)?.coerceIn(0f, 50f) ?: 0f
        if (dt <= 0f) return false
        val synthetic = simulated && playing
        if (synthetic) simulatedClockMs = (simulatedClockMs + dt) % SIMULATED_LOOP_MS
        val measured = !synthetic && playing && sample.available && sample.captured
        val attack = 1f - exp(-dt / 40f)
        val release = 1f - exp(-dt / 100f)
        val averageBlend = 1f - exp(-dt / 900f)
        fun next(band: Int, current: Float, raw: Float): Float {
            val target = if (synthetic) {
                simulatedLevel(band, simulatedClockMs)
            } else if (measured && raw.isFinite() && raw > 0f) {
                // The source is already logarithmically compressed. Expand its
                // range rather than lifting ordinary levels toward full height.
                val level = raw.coerceAtMost(1f)
                val energy = level * level
                if (!initialized[band]) {
                    averageEnergy[band] = energy
                    initialized[band] = true
                } else {
                    averageEnergy[band] += (energy - averageEnergy[band]) * averageBlend
                }
                // Reserve most of the travel for measured changes in this band.
                // Sustained loud notes settle lower instead of pinning the bars;
                // the minimum excursion rejects tiny relative noise in quiet audio.
                val excursion = (energy - averageEnergy[band]).coerceAtLeast(0f)
                val transient = (excursion / maxOf(.12f, averageEnergy[band] * .65f)).coerceAtMost(1f)
                0.40f * energy + 0.55f * transient
            } else {
                initialized[band] = false
                averageEnergy[band] = 0f
                0f
            }
            val value = if (!playing) {
                // Explicit pause reaches its final dashes in at most 180 ms,
                // then the frame job ends instead of polling an idle player.
                (current - dt / 180f).coerceAtLeast(0f)
            } else {
                current + (target - current) * if (target > current) attack else release
            }
            return if (abs(target - value) < .001f) target else value
        }
        val low = next(0, bass, sample.bass)
        val middle = next(1, mid, sample.mid)
        val high = next(2, treble, sample.treble)
        val changed = low != bass || middle != mid || high != treble
        bass = low
        mid = middle
        treble = high
        return changed
    }

    private companion object {
        /** Every period divides this loop, so the clock wraps without a visible jump. */
        const val SIMULATED_LOOP_MS = 50_400f
        private const val TWO_PI = (2.0 * Math.PI).toFloat()

        // Two unrelated waves per bar, with periods that differ between bars, so
        // the three never move in step and the pattern does not read as a loop.
        private val SLOW_PERIOD_MS = floatArrayOf(1_400f, 1_050f, 1_200f)
        private val FAST_PERIOD_MS = floatArrayOf(560f, 420f, 360f)
        private val PHASE = floatArrayOf(0f, 2.1f, 4.2f)

        fun simulatedLevel(band: Int, clockMs: Float): Float {
            val slow = kotlin.math.sin(TWO_PI * clockMs / SLOW_PERIOD_MS[band] + PHASE[band])
            val fast = kotlin.math.sin(TWO_PI * clockMs / FAST_PERIOD_MS[band] + PHASE[band] * 1.7f)
            return (.46f + .26f * slow + .18f * fast).coerceIn(.08f, .92f)
        }
    }
}
