package dev.amatv.ui

import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density

/**
 * Android TV's reference canvas: a 1080p panel at xhdpi or a 2160p panel at
 * xxxhdpi both measure 960 x 540 dp. Televisions that report another density
 * (160, 213 or 240 dpi at 1080p, or 320 dpi at 2160p) would otherwise draw the
 * whole interface smaller or larger than designed.
 */
internal const val TV_CANVAS_WIDTH_DP = 960f
internal const val TV_CANVAS_HEIGHT_DP = 540f

/** Pixels per dp that fit the reference canvas inside the window, whatever density the TV reports. */
internal fun tvCanvasDensity(widthPx: Int, heightPx: Int, fallback: Float): Float {
    if (widthPx <= 0 || heightPx <= 0) return fallback
    // A portrait-reporting display still shows a landscape television canvas.
    val landscapeWidth = maxOf(widthPx, heightPx).toFloat()
    val landscapeHeight = minOf(widthPx, heightPx).toFloat()
    return minOf(landscapeWidth / TV_CANVAS_WIDTH_DP, landscapeHeight / TV_CANVAS_HEIGHT_DP)
}

/** Gives every screen the same physical proportions on every television. */
@Composable
internal fun TvCanvas(content: @Composable () -> Unit) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val system = LocalDensity.current
        val width = if (constraints.hasBoundedWidth) constraints.maxWidth else 0
        val height = if (constraints.hasBoundedHeight) constraints.maxHeight else 0
        val density = remember(width, height, system.density, system.fontScale) {
            // The listener's own font size setting still applies on top of the canvas.
            Density(tvCanvasDensity(width, height, system.density), system.fontScale)
        }
        CompositionLocalProvider(LocalDensity provides density) { content() }
    }
}
