// SPDX-License-Identifier: GPL-3.0-or-later
package org.akanework.gramophone.logic.utils

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.MediaStore
import android.util.LruCache
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.Locale

internal object DescriptionSettings {
    const val ENABLED = "song_description_enabled"
    const val COVERS = "song_local_covers"
    const val CLEAN = "song_description_clean"
    const val TREES = "song_description_trees"
    const val HINT = "song_description_hint_seen"
    const val PROVIDER = "com.android.externalstorage.documents"
}

internal data class SongFiles(val description: String?, val covers: List<Uri>)

internal class SongDescriptionReader(context: Context) {
    private val resolver = context.applicationContext.contentResolver
    private val cache = LruCache<String, ByteArray>(6)

    private class Source(
        val name: String, val uri: Uri, val size: Long, val modified: Long,
        val open: () -> InputStream?
    )

    // Storage providers can disappear between a query and open, e.g. an SD card is ejected.
    private inline fun <T> readSafely(block: () -> T): T? = try {
        block()
    } catch (e: IOException) {
        null
    } catch (e: SecurityException) {
        null
    } catch (e: IllegalArgumentException) {
        null
    } catch (e: android.database.SQLException) {
        null
    } catch (e: IllegalStateException) {
        if (e is java.util.concurrent.CancellationException) throw e
        null
    }

    // Share the directory listing even when both covers and notes are enabled.
    suspend fun read(
        song: File, title: String?, artist: String?, clean: Boolean, trees: Set<String>,
        notes: Boolean, covers: Boolean
    ): SongFiles {
        val dir = song.parentFile ?: return SongFiles(null, emptyList())
        val names = DescriptionNames(song.nameWithoutExtension, title, artist)
        val sources = mutableListOf<Source>()
        var needNotes = notes
        var needCovers = covers
        val matches: (String) -> Boolean = { name ->
            (needNotes && names.rank(name) != null) || (needCovers && names.coverRank(name) != null)
        }
        // A provider may expose images but hide text documents, or vice versa.
        fun needsMore(): Boolean {
            if (needNotes && sources.any { names.rank(it.name) != null }) needNotes = false
            if (needCovers && sources.any { names.coverRank(it.name) != null }) needCovers = false
            return needNotes || needCovers
        }
        val folderId = folderId(dir)
        if (folderId != null) {
            for (tree in trees) {
                currentCoroutineContext().ensureActive()
                readSafely { addTreeFiles(Uri.parse(tree), folderId, matches, sources) }
                if (!needsMore()) break
            }
        }
        currentCoroutineContext().ensureActive()
        if (needsMore()) readSafely {
            dir.list { _, name -> matches(name) }?.forEach { name ->
                val file = File(dir, name)
                if (file.isFile && file.canRead() && file.canonicalFile.parentFile == dir.canonicalFile) {
                    sources.add(Source(name, Uri.fromFile(file), file.length(), file.lastModified()) {
                        file.inputStream()
                    })
                }
            }
        }
        if (Build.VERSION.SDK_INT >= 29 && folderId != null && needsMore()) {
            currentCoroutineContext().ensureActive()
            readSafely { addMediaFiles(folderId, matches, sources) }
        }
        val images = if (!covers) emptyList() else sources
            .filter { it.size <= 16L * 1024 * 1024 && names.coverRank(it.name) != null }
            .sortedWith(compareBy<Source> { names.coverRank(it.name) }.thenBy { it.name })
            .map { it.uri }
        val text = if (notes) readText(sources, names, clean) else null
        return SongFiles(text, images)
    }

    private suspend fun readText(
        sources: List<Source>, names: DescriptionNames, clean: Boolean
    ): String? {
        val order = compareBy<Source> { names.rank(it.name) }.thenBy { it.name }
        for (file in sources.sortedWith(order)) {
            currentCoroutineContext().ensureActive()
            if (names.rank(file.name) == null || file.size > DescriptionText.MAX_BYTES) continue
            val bytes = readSafely { load(file) } ?: continue
            DescriptionText.parse(bytes, names, clean)?.let { return it }
        }
        return null
    }

    private fun load(file: Source): ByteArray? {
        val key = file.uri.toString() + "|" + file.modified + "|" + file.size
        val cacheable = file.modified > 0 && file.size > 0
        if (cacheable) cache.get(key)?.let { return it }
        val bytes = file.open()?.use { stream ->
            // Providers may omit the length or underreport it. Bound the actual read too.
            val data = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                val count = stream.read(buffer)
                if (count <= 0) break
                if (data.size() + count > DescriptionText.MAX_BYTES) return null
                data.write(buffer, 0, count)
            }
            data.toByteArray()
        } ?: return null
        if (cacheable) cache.put(key, bytes)
        return bytes
    }

    @Suppress("DEPRECATION")
    private fun folderId(dir: File): String? {
        val root = Environment.getExternalStorageDirectory()
        return when {
            dir.startsWith(root) -> "primary:" + dir.relativeTo(root).invariantSeparatorsPath
            dir.startsWith(File("/sdcard")) -> "primary:" + dir.relativeTo(File("/sdcard")).invariantSeparatorsPath
            dir.invariantSeparatorsPath.startsWith("/storage/") -> {
                val rel = dir.invariantSeparatorsPath.removePrefix("/storage/")
                val volume = rel.substringBefore('/')
                if (volume == "emulated" || volume == "self") return null
                volume + ":" + rel.substringAfter('/', "")
            }
            else -> null
        }
    }

    private fun addTreeFiles(
        tree: Uri, folder: String, matches: (String) -> Boolean, results: MutableList<Source>
    ) {
        if (tree.authority != DescriptionSettings.PROVIDER) return
        val root = DocumentsContract.getTreeDocumentId(tree)
        if (!treeContainsFolder(root, folder)) return
        val id = root.substringBefore(':') + ":" + folder.substringAfter(':')
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, id)
        val projection = arrayOf(Document.COLUMN_DISPLAY_NAME, Document.COLUMN_DOCUMENT_ID,
            Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED)
        resolver.query(children, projection, null, null, null)?.use { cursor ->
            while (cursor.moveToNext()) {
                val name = cursor.getString(0) ?: continue
                if (!matches(name)) continue
                val document = cursor.getString(1) ?: continue
                if (document != id.trimEnd('/') + (if (id.endsWith(':')) "" else "/") + name) continue
                val uri = DocumentsContract.buildDocumentUriUsingTree(tree, document)
                results.add(Source(name, uri, cursor.getLong(2), cursor.getLong(3)) {
                    resolver.openInputStream(uri)
                })
            }
        }
    }

    @androidx.annotation.RequiresApi(29)
    private fun addMediaFiles(
        folder: String, matches: (String) -> Boolean, results: MutableList<Source>
    ) {
        val volume = folder.substringBefore(':').lowercase(Locale.ROOT)
        val uri = MediaStore.Files.getContentUri(
            if (volume == "primary") MediaStore.VOLUME_EXTERNAL_PRIMARY else volume
        )
        val path = folder.substringAfter(':').let { if (it.isEmpty()) "" else "$it/" }
        val columns = arrayOf(MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.SIZE, MediaStore.MediaColumns.DATE_MODIFIED)
        resolver.query(uri, columns, "relative_path = ? AND (_display_name LIKE ? OR media_type = ?)",
            arrayOf(path, "%.txt", MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE.toString()), null)?.use { cursor ->
            while (cursor.moveToNext()) {
                val name = cursor.getString(0) ?: continue
                if (!matches(name)) continue
                val file = ContentUris.withAppendedId(uri, cursor.getLong(1))
                results.add(Source(name, file, cursor.getLong(2), cursor.getLong(3)) {
                    resolver.openInputStream(file)
                })
            }
        }
    }
}
