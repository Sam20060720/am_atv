package dev.amatv.integration

import dev.amatv.model.CatalogKind
import dev.amatv.model.Track
import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PlaylistCoverResolverTest {
    private fun playlist(id: String = "p.one", artwork: String? = null) = Track("apple:$id", "Mine", "", "", 0L,
        emptyList(), emptyList(), catalogKind = CatalogKind.Playlist, artworkUrl = artwork,
        resourceId = id, resourceType = "library-playlists")
    private fun song(cover: String?) = Track("song", "Song", "", "", 0L, emptyList(), emptyList(), artworkUrl = cover)
    private fun cover(id: Int) = "https://example.test/$id.jpg"

    @Test fun mosaicTakesTheFirstFourDifferentCoversInPlaylistOrder() {
        val tracks = listOf(1, 1, 2, 1, 3, 4, 5).map { song(cover(it)) }
        assertEquals((1..4).map(::cover), distinctCovers(tracks))
    }

    @Test fun fewerThanFourCoversShowOnlyTheFirst() {
        assertEquals(listOf(cover(1)), distinctCovers(listOf(song(null), song("file:///x"), song(cover(1)), song(cover(2)), song(cover(3)))))
        assertEquals(emptyList<String>(), distinctCovers(listOf(song(null))))
    }

    @Test fun coversAreReadOncePerDayAndPerAccount() = runBlocking {
        var now = 0L
        var reads = 0
        val resolver = PlaylistCoverResolver(load = { _, _ -> reads++; listOf(cover(reads)) }, now = { now })
        assertNull(resolver.cached("a", playlist()))
        assertEquals(listOf(cover(1)), resolver.covers("a", playlist()))
        assertEquals(listOf(cover(1)), resolver.covers("a", playlist()))
        assertEquals(listOf(cover(1)), resolver.cached("a", playlist()))
        assertNull(resolver.cached("b", playlist()))
        assertEquals(listOf(cover(2)), resolver.covers("b", playlist()))
        now += 24 * 60 * 60_000L
        assertEquals(listOf(cover(3)), resolver.covers("a", playlist()))
    }

    @Test fun aPlaylistWithItsOwnArtworkIsNeverRead() = runBlocking {
        val resolver = PlaylistCoverResolver(load = { _, _ -> error("Must not fetch") })
        assertEquals(emptyList<String>(), resolver.covers("a", playlist(artwork = cover(9))))
        assertEquals(emptyList<String>(), resolver.covers("a", playlist(artwork = cover(9)).copy(catalogKind = CatalogKind.Album)))
    }

    @Test fun aFailedReadIsNotRememberedAsAPlaylistWithoutCovers() = runBlocking {
        var fail = true
        val resolver = PlaylistCoverResolver(load = { _, _ -> if (fail) throw IOException() else listOf(cover(1)) })
        assertEquals(emptyList<String>(), resolver.covers("a", playlist()))
        assertNull(resolver.cached("a", playlist()))
        fail = false
        assertEquals(listOf(cover(1)), resolver.covers("a", playlist()))
    }
}
