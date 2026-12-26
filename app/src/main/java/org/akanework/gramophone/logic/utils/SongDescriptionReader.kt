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
import org.akanework.gramophone.logic.utils.SongResourceIndex.Entry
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
    @Volatile private var index = SongResourceIndex()

    val indexHits get() = index.hits

    fun invalidate() {
        // An older scan can finish after a refresh, but only in its detached index.
        index = SongResourceIndex()
    }

    private class Source(
        val name: String, val uri: Uri, val size: Long,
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
        if (!notes && !covers) return SongFiles(null, emptyList())
        val current = index
        val modified = readSafely { dir.lastModified() } ?: 0L
        suspend fun lookup(key: String, scan: ((Entry) -> Unit) -> Boolean) =
            current.lookup(key, modified, names.lookupKeys(needNotes, needCovers), scan)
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
                readSafely {
                    val uri = Uri.parse(tree)
                    val id = treeFolder(uri, folderId) ?: return@readSafely
                    val children = DocumentsContract.buildChildDocumentsUriUsingTree(uri, id)
                    val prefix = id.trimEnd('/') + (if (id.endsWith(':')) "" else "/")
                    val entries = lookup(children.toString()) { listTree(children, prefix, it) }
                    for (entry in entries) {
                        val file = DocumentsContract.buildDocumentUriUsingTree(uri, prefix + entry.name)
                        sources.add(Source(entry.name, file, entry.size) { resolver.openInputStream(file) })
                    }
                }
                if (!needsMore()) break
            }
        }
        currentCoroutineContext().ensureActive()
        if (needsMore()) readSafely {
            val entries = lookup("file:" + dir.absolutePath) { add ->
                dir.list { _, name ->
                    add(Entry(name))
                    false
                } != null
            }
            for ((name) in entries) {
                val file = File(dir, name)
                if (file.isFile && file.canRead() && file.canonicalFile.parentFile == dir.canonicalFile) {
                    sources.add(Source(name, Uri.fromFile(file), file.length()) {
                        file.inputStream()
                    })
                }
            }
        }
        if (Build.VERSION.SDK_INT >= 29 && folderId != null && needsMore()) {
            currentCoroutineContext().ensureActive()
            readSafely {
                val volume = folderId.substringBefore(':').lowercase(Locale.ROOT)
                val uri = MediaStore.Files.getContentUri(
                    if (volume == "primary") MediaStore.VOLUME_EXTERNAL_PRIMARY else volume
                )
                val entries = lookup("media:$folderId") { listMedia(uri, folderId, it) }
                for (entry in entries) {
                    val file = ContentUris.withAppendedId(uri, entry.mediaId)
                    sources.add(Source(entry.name, file, entry.size) { resolver.openInputStream(file) })
                }
            }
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
        // Editing a TXT in place need not change the parent directory timestamp.
        // Reopen only the selected document, including after a grant is revoked.
        return file.open()?.use { stream ->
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
        }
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

    private fun treeFolder(tree: Uri, folder: String): String? {
        if (tree.authority != DescriptionSettings.PROVIDER) return null
        val root = DocumentsContract.getTreeDocumentId(tree)
        if (!treeContainsFolder(root, folder)) return null
        return root.substringBefore(':') + ":" + folder.substringAfter(':')
    }

    private fun listTree(children: Uri, prefix: String, add: (Entry) -> Unit): Boolean {
        val columns = arrayOf(Document.COLUMN_DISPLAY_NAME, Document.COLUMN_DOCUMENT_ID, Document.COLUMN_SIZE)
        resolver.query(children, columns, null, null, null)?.use { cursor ->
            while (cursor.moveToNext()) {
                val name = cursor.getString(0) ?: continue
                if ('/' in name || cursor.getString(1) != prefix + name) continue
                add(Entry(name, cursor.getLong(2)))
            }
            return cursor.extras?.getBoolean(DocumentsContract.EXTRA_LOADING) != true
        }
        return false
    }

    @androidx.annotation.RequiresApi(29)
    private fun listMedia(uri: Uri, folder: String, add: (Entry) -> Unit): Boolean {
        val path = folder.substringAfter(':').let { if (it.isEmpty()) "" else "$it/" }
        val columns = arrayOf(MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.SIZE)
        resolver.query(uri, columns, "relative_path = ? AND (_display_name LIKE ? OR media_type = ?)",
            arrayOf(path, "%.txt", MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE.toString()), null)?.use { cursor ->
            while (cursor.moveToNext()) {
                val name = cursor.getString(0) ?: continue
                add(Entry(name, cursor.getLong(2), cursor.getLong(1)))
            }
            return true
        }
        return false
    }
}
