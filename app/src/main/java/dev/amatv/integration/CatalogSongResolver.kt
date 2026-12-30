package dev.amatv.integration

import dev.amatv.R
import dev.amatv.i18n.AppText
import dev.amatv.model.CatalogKind
import dev.amatv.model.Track
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** One account/storefront cache for library links and ordinary catalog recordings. */
internal class CatalogSongResolver(
    private val accountToken: () -> String?,
    private val storefront: suspend () -> String,
    private val libraryCatalogId: suspend (String) -> String,
    private val equivalentCatalogId: suspend (String, String) -> String,
    private val authorizationMessage: () -> String,
    private val maxEntries: Int = 512,
    private val equivalentCatalogIds: suspend (String, List<String>) -> Map<String, String> = { _, _ -> emptyMap() },
    private val lookups: () -> LookupStore? = { null },
    private val now: () -> Long = System::currentTimeMillis,
) {
    private data class Scope(val accountToken: String, val storefront: String)
    private class Entry(val playable: String, val verifiedAt: Long)

    // Callers of one song share its lookup; a slow one never holds up another song.
    private val locks = Array(16) { Mutex() }
    private val entries = LinkedHashMap<String, Entry>(64, 0.75f, true)
    private var scope: Scope? = null

    init {
        require(maxEntries > 0)
    }

    suspend fun resolve(id: String): String = withContext(Dispatchers.Default) {
        val account = accountToken()?.takeIf(String::isNotBlank)
            ?: throw CatalogRequestException(CatalogFailureReason.Authorization, authorizationMessage())
        val currentScope = Scope(account, storefront())
        locks[Math.floorMod(id.hashCode(), locks.size)].withLock {
            ensureCurrentAccount(account)
            cached(currentScope, id)?.let { return@withLock it }
            val catalogId = if (id.startsWith("i.")) libraryCatalogId(id) else id
            val playable = cached(currentScope, catalogId)
                ?: equivalentCatalogId(currentScope.storefront, catalogId)
            ensureCurrentAccount(account)
            // Keep aliases and the canonical ID together. The lyrics/prepare
            // callers and a re-keyed current track therefore share one lookup.
            remember(currentScope, mapOf(id to playable, catalogId to playable))
            playable
        }
    }

    /**
     * Look up the songs of a page in one request, so that picking one need not wait for its own.
     * [songs] maps a catalog ID to its library ID, if any. Songs without a clear answer are left to [resolve].
     */
    suspend fun prefetch(songs: Map<String, String?>) = withContext(Dispatchers.Default) {
        val account = accountToken()?.takeIf(String::isNotBlank) ?: return@withContext
        val currentScope = Scope(account, storefront())
        val missing = songs.filter { (id, libraryId) -> cached(currentScope, libraryId ?: id) == null }
        if (missing.isEmpty()) return@withContext
        val found = missing.keys.mapNotNull { id -> cached(currentScope, id)?.let { id to it } }.toMap()
        val unknown = (missing.keys - found.keys).take(PREFETCH_LIMIT)
        val answers = found + if (unknown.isEmpty()) emptyMap() else equivalentCatalogIds(currentScope.storefront, unknown)
        ensureCurrentAccount(account)
        remember(currentScope, answers + answers.mapNotNull { (id, playable) -> missing[id]?.let { it to playable } })
    }

    private fun cached(current: Scope, id: String): String? = synchronized(entries) {
        if (scope != current) {
            entries.clear()
            scope = current
            restore(current)
        }
        entries[id]?.playable
    }

    /** An answer that arrives after an account or storefront change belongs to nobody. */
    private fun remember(current: Scope, answers: Map<String, String>) = synchronized(entries) {
        if (scope != current || answers.isEmpty()) return@synchronized
        val time = now()
        for ((id, playable) in answers) {
            entries[id] = Entry(playable, time)
            entries[playable] = Entry(playable, time)
        }
        while (entries.size > maxEntries) entries.remove(entries.keys.first())
        save(current)
    }

    private fun Scope.key() = "${appleAuthorizationCacheScope(this.accountToken)}:${this.storefront}"

    private fun restore(current: Scope) {
        val saved = lookups()?.read(LookupStore.SONG_IDS) ?: return
        val time = now()
        runCatching {
            val root = JSONObject(saved)
            if (root.optString("scope") != current.key()) return
            val songs = root.getJSONArray("songs")
            for (index in 0 until songs.length()) {
                val song = songs.getJSONArray(index)
                val verifiedAt = song.getLong(2)
                if (time - verifiedAt in 0 until SAVED_LIFETIME) entries[song.getString(0)] = Entry(song.getString(1), verifiedAt)
            }
        }
    }

    private fun save(current: Scope) {
        val store = lookups() ?: return
        val songs = JSONArray()
        for ((id, entry) in entries) songs.put(JSONArray().put(id).put(entry.playable).put(entry.verifiedAt))
        store.write(LookupStore.SONG_IDS, JSONObject().put("scope", current.key()).put("songs", songs).toString())
    }

    private suspend fun ensureCurrentAccount(expected: String) {
        currentCoroutineContext().ensureActive()
        if (accountToken() != expected) {
            throw CancellationException("Catalog account changed during song resolution")
        }
    }

    private companion object {
        const val PREFETCH_LIMIT = 100
        /** A release can be replaced, so a saved answer is checked again the next day. */
        const val SAVED_LIFETIME = 24 * 60 * 60_000L
    }
}

/** The library ID that durably identifies a song, or null for an ordinary catalog song. */
internal fun Track.librarySongId(): String? =
    resourceId?.takeIf { resourceType == "library-songs" && it.startsWith("i.") }
        ?: catalogId?.takeIf { it.startsWith("i.") }

/** Preserve resource provenance while adopting Apple's current playback identity. */
internal suspend fun resolvePlayableSongTrack(
    track: Track,
    resolveId: suspend (String) -> String,
): Track {
    if (track.catalogKind != CatalogKind.Song) return track
    val libraryId = track.librarySongId()
    val original = track.catalogId ?: libraryId ?: throw CatalogRequestException(
        CatalogFailureReason.Unavailable, AppText.text(R.string.services_track_unavailable))
    val resolved = resolveId(libraryId ?: original)
    if (resolved == track.catalogId) return track
    return track.copy(
        id = "apple:$resolved",
        catalogId = resolved,
        resourceId = track.resourceId ?: libraryId ?: original,
        resourceType = track.resourceType ?: if (libraryId != null) "library-songs" else "songs",
    )
}
