package dev.amatv.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import coil3.request.crossfade
import dev.amatv.integration.needsTrackCovers
import dev.amatv.model.Track

/** Track covers for a playlist without its own artwork; null from [cached] means not loaded yet. */
internal class PlaylistCoverLoader(
    val cached: (Track) -> List<String>?,
    private val load: suspend (Track) -> List<String>,
) {
    suspend operator fun invoke(playlist: Track): List<String> = load(playlist)
}
internal val LocalPlaylistCoverLoader = staticCompositionLocalOf<PlaylistCoverLoader?> { null }

/** Only a composed, visible card asks; leaving it cancels a read that is still waiting for room. */
@Composable
internal fun rememberPlaylistCovers(track: Track): List<String> {
    val loader = LocalPlaylistCoverLoader.current
    if (loader == null || !track.needsTrackCovers()) return emptyList()
    val visible = LocalBrowseContentVisible.current
    var covers by remember(loader, track.id, track.resourceType, track.resourceId) {
        mutableStateOf(loader.cached(track))
    }
    if (covers == null && visible) LaunchedEffect(loader, track.id, track.resourceType, track.resourceId) {
        covers = loader(track)
    }
    return covers.orEmpty()
}

/** Decorative: the artwork surface beneath carries the description. One cover fills the square; four form a 2x2 grid in playlist order. */
@Composable
internal fun PlaylistCoverMosaic(covers: List<String>, modifier: Modifier = Modifier) {
    if (covers.size < 4) {
        covers.firstOrNull()?.let { CoverTile(it, modifier.fillMaxSize()) }
        return
    }
    Column(modifier.fillMaxSize()) {
        covers.take(4).chunked(2).forEach { row ->
            Row(Modifier.fillMaxWidth().weight(1f)) {
                row.forEach { CoverTile(it, Modifier.weight(1f).fillMaxHeight()) }
            }
        }
    }
}

@Composable
private fun CoverTile(url: String, modifier: Modifier) {
    val context = LocalContext.current
    val imageLoader = remember(context) { ArtworkImages.loader(context) }
    val request = remember(context, url) {
        ImageRequest.Builder(context).data(url).memoryCacheKey(url).placeholderMemoryCacheKey(url).crossfade(180).build()
    }
    AsyncImage(model = request, imageLoader = imageLoader, contentDescription = null,
        contentScale = ContentScale.Crop, modifier = modifier)
}
