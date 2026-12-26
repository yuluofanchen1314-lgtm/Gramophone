// SPDX-License-Identifier: GPL-3.0-or-later
package org.akanework.gramophone.logic.library

import android.database.sqlite.SQLiteException
import android.net.Uri
import android.util.Log
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch

/** Resolve a catalog key without doing I/O. Authentication belongs to the data source. */
internal fun interface NasRoute {
    fun uriFor(key: TrackKey): Uri
}

/** Live, playable items are separate from offline catalog records. */
internal class MusicLibrary(
    val deviceSongs: Flow<List<MediaItem>>,
    val catalog: MusicCatalog,
    scope: CoroutineScope,
    private val routes: Map<MusicSource.Nas, StateFlow<NasRoute?>> = emptyMap()
) {
    // Keep the original pauseable flow when the user only has a local library.
    val songs = routes.entries.fold(deviceSongs) { previous, (source, route) ->
        val remote = catalog.observe(source).combine(route) { tracks, active ->
            if (active == null) emptyList() else tracks.map { it.playable(active) }
        }.catch {
            if (it !is SQLiteException) throw it
            emit(emptyList())
        }.flowOn(Dispatchers.IO)
        previous.combine(remote) { first, second -> first + second }
    }

    private fun CatalogTrack.playable(route: NasRoute) = MediaItem.Builder()
        .setMediaId(key.mediaId)
        .setUri(route.uriFor(key))
        .setMimeType(mimeType)
        .setMediaMetadata(MediaMetadata.Builder()
            .setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC).setIsPlayable(true).setIsBrowsable(false)
            .setTitle(title ?: key.value.substringAfterLast('/')).setArtist(artist)
            .setAlbumTitle(album).setDurationMs(durationMs).build())
        .build()

    // One writer per application. Coalesce pending refreshes without blocking UI or playback.
    private val scans = Channel<List<MediaItem>>(Channel.CONFLATED)

    init {
        scope.launch(Dispatchers.IO) {
            for (items in scans) {
                try {
                    val tracks = items.map {
                        ensureActive()
                        CatalogTrack.fromDevice(it)
                    }
                    catalog.applyScan(MusicSource.Device, LibraryScan.Complete(tracks))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w("MusicLibrary", "Device catalog refresh failed: ${e.javaClass.simpleName}")
                }
            }
        }
    }

    fun onDeviceScan(items: List<MediaItem>) {
        scans.trySend(items)
    }

    suspend fun resolve(mediaId: String): MediaItem? {
        val key = TrackKey.fromMediaId(mediaId) ?: return null
        if (key.source == MusicSource.Device) return deviceSongs.first().firstOrNull { it.mediaId == mediaId }
        val route = routes[key.source]?.value ?: return null
        return try {
            catalog.find(key)?.playable(route)
        } catch (_: SQLiteException) {
            null
        }
    }

    fun search(query: Flow<String>) = songs.combine(query, ::matching)

    suspend fun search(query: String, deviceOnly: Boolean = false): List<MediaItem> =
        matching((if (deviceOnly) deviceSongs else songs).first(), query)

    private fun matching(items: List<MediaItem>, query: String): List<MediaItem> {
        val text = query.trim()
        if (text.isEmpty()) return items
        return items.filter {
            val metadata = it.mediaMetadata
            metadata.title?.contains(text, true) == true ||
                metadata.albumTitle?.contains(text, true) == true ||
                metadata.artist?.contains(text, true) == true
        }
    }
}
