package dev.amatv.integration

import dev.amatv.model.CatalogKind
import dev.amatv.model.Track
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal const val PLAYLIST_COVER_TRACKS = 25
internal const val PLAYLIST_COVER_TILES = 4

/** Apple sends no artwork for most user playlists; their first tracks supply the covers. */
internal class PlaylistCoverResolver(
    private val load: suspend (Track) -> List<String>,
    private val cacheGeneration: () -> Long = { 0L },
    now: () -> Long = System::currentTimeMillis,
) {
    private val cache = EditorialLookupCache<List<String>>(now, capacity = 256) {
        if (it.isEmpty()) EMPTY_LIFETIME else COVER_LIFETIME
    }

    /** Null when nothing is known yet; an empty list is a known playlist without covers. */
    fun cached(scope: String, playlist: Track): List<String>? =
        if (playlist.needsTrackCovers()) cache.peek(key(scope, playlist)) else null

    /** [authorized] keeps the shared read on the account that [scope] names. */
    suspend fun covers(
        scope: String,
        playlist: Track,
        authorized: suspend (suspend () -> List<String>) -> List<String> = { it() },
    ): List<String> {
        if (!playlist.needsTrackCovers()) return emptyList()
        return try {
            cache.get(key(scope, playlist)) { authorized { load(playlist) } }.orEmpty()
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) {
            // Decorative: a failed read keeps the generated cover and is retried on a later visit.
            currentCoroutineContext().ensureActive()
            emptyList()
        }
    }

    private fun key(scope: String, playlist: Track): String =
        "${cacheGeneration()}:$scope:${collectionOccurrenceKey(playlist)}"

    private companion object {
        const val COVER_LIFETIME = 24 * 60 * 60_000L
        const val EMPTY_LIFETIME = 15 * 60_000L
    }
}

internal fun Track.needsTrackCovers(): Boolean =
    catalogKind == CatalogKind.Playlist && artworkUrl.isNullOrBlank()

/** Four different covers make a mosaic; with fewer, the first one stands alone. */
internal fun distinctCovers(tracks: List<Track>): List<String> {
    val covers = tracks.asSequence().mapNotNull { it.artworkUrl }.filter { it.startsWith("https://") }
        .distinct().take(PLAYLIST_COVER_TILES).toList()
    return if (covers.size == PLAYLIST_COVER_TILES) covers else covers.take(1)
}
