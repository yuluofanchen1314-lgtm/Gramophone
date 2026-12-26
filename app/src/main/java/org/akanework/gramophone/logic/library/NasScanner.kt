// SPDX-License-Identifier: GPL-3.0-or-later
package org.akanework.gramophone.logic.library

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.Locale

internal data class ScanProgress(val folders: Int = 0, val songs: Int = 0, val pending: Int = 1)
internal class ScanLimit : IOException()

/** Traverse one WebDAV root. A partial walk, including a cancelled one, is never a snapshot. */
internal class NasScanner(private val browser: DavBrowser) {
    suspend fun scan(
        profile: DavProfile, external: Boolean,
        progress: suspend (ScanProgress) -> Unit = {}
    ): LibraryScan.Complete = withContext(Dispatchers.IO) {
        val pending = ArrayDeque<List<String>>()
        pending.add(emptyList())
        val tracks = mutableListOf<CatalogTrack>()
        var visited = 0
        while (pending.isNotEmpty()) {
            ensureActive()
            val path = pending.removeFirst()
            val entries = browser.list(profile, external, path)
            visited++
            for (entry in entries) {
                ensureActive()
                if (entry.directory) {
                    if (entry.name in ignoredFolders) continue
                    // Bound server-side aliases that lead back into the same directory.
                    if (path.size >= 64 || visited + pending.size >= 50_000) throw ScanLimit()
                    pending.addLast(path + entry.name)
                } else {
                    val song = song(profile.source, path, entry) ?: continue
                    if (tracks.size >= 100_000) throw ScanLimit()
                    tracks.add(song)
                }
            }
            progress(ScanProgress(visited, tracks.size, pending.size))
        }
        ensureActive()
        LibraryScan.Complete(tracks)
    }

    private fun song(source: MusicSource.Nas, path: List<String>, entry: DavEntry): CatalogTrack? {
        val name = entry.name
        if (name.startsWith("._") || entry.bytes == 0L) return null
        val mime = types[name.substringAfterLast('.', "").lowercase(Locale.ROOT)] ?: return null
        val stem = name.substringBeforeLast('.').trim().ifEmpty { return null }
        // Prefer an explicit separator. Keep hyphenated artist names and numbered titles intact.
        val split = stem.indexOf(" - ").takeIf { it > 0 }?.plus(1) ?: stem.indexOf('-')
        val left = if (split > 0) stem.take(split).trim() else ""
        val right = if (split > 0) stem.drop(split + 1).trim() else ""
        val pair = left.any { it.isLetter() } && right.isNotBlank()
        val artist = if (pair) left else path.getOrNull(path.size - 2)
        return CatalogTrack(
            source.key((path + name).joinToString("/")), if (pair) right else stem, artist,
            album = path.lastOrNull(), mimeType = mime, sizeBytes = entry.bytes, etag = entry.etag
        )
    }

    companion object {
        private val ignoredFolders = setOf("@eaDir", "#recycle", ".Trash", ".snapshot", ".recycle")
        private val types = mapOf(
            "mp3" to "audio/mpeg", "flac" to "audio/flac", "wav" to "audio/wav",
            "m4a" to "audio/mp4", "m4b" to "audio/mp4", "aac" to "audio/aac",
            "ogg" to "audio/ogg", "oga" to "audio/ogg", "opus" to "audio/opus",
            "aif" to "audio/aiff", "aiff" to "audio/aiff", "ape" to "audio/ape",
            "wma" to "audio/x-ms-wma", "dsf" to "audio/dsf", "dff" to "audio/dff",
            "mka" to "audio/x-matroska", "alac" to "audio/alac", "wv" to "audio/wavpack"
        )
    }
}
