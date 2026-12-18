package com.music.aurabeat.desktop

import com.music.aurabeat.data.visibleOrder
import com.music.aurabeat.data.DetailFilter
import com.music.aurabeat.data.spotify.SPOTIFY_PAGE_PREFIX
import com.music.aurabeat.data.settings.AppSettings
import com.music.aurabeat.data.settings.SongSort
import com.music.aurabeat.data.model.SPOTIFY_PENDING_PREFIX
import com.music.aurabeat.data.spotify.matchSpotifyRows
import com.music.aurabeat.data.spotify.SpotifyLibrary
import com.music.aurabeat.data.spotify.SpotifyTrack
import com.music.aurabeat.data.spotify.asPendingSong
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/** The Library row that opens the Spotify account's playlists; the phone's browse id. */
internal const val SPOTIFY_LIBRARY_ID = "app:spotify"

/** The Library grid's title for those playlists, which is also how the grid is told apart. */
internal const val SPOTIFY_SHELF = "Spotify"

/** Matches looked up at once; the phone's figure, gentle enough on YouTube Music's search. */
private const val MATCH_PARALLELISM = 4

/**
 * Fills a Spotify playlist page the way the phone's `MainViewModel` does: Spotify's tracks as each
 * page of them arrives, then every row swapped in place for its YouTube Music match, or marked as
 * having none. [update] applies a change to the page if it is still the one open.
 */
internal suspend fun loadSpotifyPlaylist(
    playlistId: String,
    update: ((DesktopCollection) -> DesktopCollection) -> Unit,
) = coroutineScope {
    launch {
        // The library card only had a thumbnail.
        runCatching { SpotifyLibrary.cover(playlistId) }.getOrNull()
            ?.let { cover -> update { it.copy(thumbnailUrl = cover) } }
    }
    val tracks = SpotifyLibrary.tracks(playlistId) { soFar ->
        update { it.copy(songs = soFar.map({ it.asPendingSong() }), loading = false) }
    }
    // A new playlist is empty: an empty page, whose menu can still add to, rename or delete it.
    if (tracks.isEmpty()) {
        update { it.copy(songs = emptyList(), loading = false) }
        return@coroutineScope
    }
    // Resolved in the order the page is sorted to, only what its search shows, re-read as either changes (the phone's openSpotifyPage).
    val rows = tracks.map { it.asPendingSong() }
    val pageId = SPOTIFY_PAGE_PREFIX + playlistId
    var orderKey: Pair<SongSort, String?>? = null
    var order = emptyList<Int>()
    matchSpotifyRows(
        tracks,
        MATCH_PARALLELISM,
        order = {
            val key = (AppSettings.detailSongSorts.value[pageId] ?: SongSort.DEFAULT) to DetailFilter.queries.value[pageId]
            if (key != orderKey) { orderKey = key; order = rows.visibleOrder(key.first, key.second) }
            order
        },
    ) { track, row ->
        update { page ->
            val at = page.songs.indexOfFirst { it.videoId == SPOTIFY_PENDING_PREFIX + track.id }
            if (at >= 0) page.copy(songs = page.songs.toMutableList().also { it[at] = row }) else page
        }
        true
    }
}

