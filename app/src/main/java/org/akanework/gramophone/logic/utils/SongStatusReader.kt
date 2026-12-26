// SPDX-License-Identifier: GPL-3.0-or-later
package org.akanework.gramophone.logic.utils

import android.content.Context
import android.util.LruCache
import androidx.concurrent.futures.await
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Metadata
import androidx.media3.exoplayer.MetadataRetriever
import androidx.preference.PreferenceManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.akanework.gramophone.logic.getFile
import uk.akane.libphonograph.items.modifiedDate

/** Visible song rows share listings and a small cache of embedded lyric checks. */
internal class SongStatusReader(context: Context) {
    private val app = context.applicationContext
    private val prefs = PreferenceManager.getDefaultSharedPreferences(app)
    private val permits = Semaphore(2)
    private val options = LrcUtils.LrcParserOptions(trim = true, multiLine = true, errorText = null)

    class Snapshot(context: Context) {
        val files = SongDescriptionReader(context)
        val embedded = LruCache<String, Boolean>(128)
    }

    val snapshots = MutableStateFlow(Snapshot(app))

    fun refresh() {
        snapshots.value = Snapshot(app)
    }

    suspend fun files(item: MediaItem, snapshot: Snapshot): SongFiles? = withContext(Dispatchers.IO) {
        val file = item.getFile() ?: return@withContext null
        val metadata = item.mediaMetadata
        snapshot.files.read(file, metadata.title?.toString(), metadata.artist?.toString(),
            prefs.getBoolean(DescriptionSettings.CLEAN, true),
            prefs.getStringSet(DescriptionSettings.TREES, emptySet()).orEmpty(),
            notes = true, covers = true)
    }

    // null means the file couldn't be inspected. Never cache this as a negative result.
    suspend fun lyrics(item: MediaItem, snapshot: Snapshot): Boolean? = permits.withPermit {
        withContext(Dispatchers.IO) {
            val file = item.getFile()
            val config = item.localConfiguration ?: return@withContext null
            if (config.uri.scheme !in listOf("content", "file")) return@withContext null
            try {
                if (file != null && LrcUtils.loadAndParseLyricsFile(
                        app, file, config.mimeType, options, limitBytes = 1024 * 1024
                    )?.unsyncedText?.any { it.first.isNotBlank() } == true
                ) return@withContext true

                val key = "${config.uri}|${item.mediaMetadata.modifiedDate}"
                snapshot.embedded.get(key)?.let { return@withContext it }
                val found = withTimeoutOrNull(4000L) {
                    @Suppress("DEPRECATION")
                    MetadataRetriever.Builder(app, item).build().use { retriever ->
                        val groups = retriever.retrieveTrackGroups().await()
                        for (i in 0 until groups.length) {
                            val group = groups[i]
                            if (group.type != C.TRACK_TYPE_AUDIO) continue
                            for (j in 0 until group.length) {
                                val format = group.getFormat(j)
                                val metadata = format.metadata ?: continue
                                if (hasLyrics(metadata, format.sampleRate, format.sampleMimeType))
                                    return@use true
                            }
                        }
                        false
                    }
                }
                if (found != null) snapshot.embedded.put(key, found)
                found
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
        }
    }

    internal fun hasLyrics(metadata: Metadata, sampleRate: Int, mime: String?): Boolean =
        LrcUtils.extractAndParseLyrics(sampleRate.coerceAtLeast(0), mime, metadata, options)
            .any { lyric -> lyric.unsyncedText.any { it.first.isNotBlank() } }
}
