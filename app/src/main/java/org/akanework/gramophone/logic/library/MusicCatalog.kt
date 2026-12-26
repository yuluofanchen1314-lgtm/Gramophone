// SPDX-License-Identifier: GPL-3.0-or-later
package org.akanework.gramophone.logic.library

import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.File

/** Rebuildable metadata only. No audio, credentials, connection routes or expiring URLs. */
internal class MusicCatalog(context: Context, private val fileName: String = "music-catalog.db") : Closeable {
    // Serializes scans with profile removal across settings screens. Local playback is independent.
    val nasWriter = Mutex()
    private val app = context.applicationContext
    private val changes = MutableStateFlow(emptyMap<MusicSource, Long>())
    private val helper = lazy {
        object : SQLiteOpenHelper(app, File(app.noBackupFilesDir, fileName).path, null, 2) {
            override fun onConfigure(db: SQLiteDatabase) {
                db.setForeignKeyConstraintsEnabled(true)
            }

            override fun onCreate(db: SQLiteDatabase) {
                db.execSQL("CREATE TABLE sources (id TEXT PRIMARY KEY NOT NULL, revision INTEGER NOT NULL)")
                db.execSQL("""
                    CREATE TABLE tracks (
                        source TEXT NOT NULL REFERENCES sources(id) ON DELETE CASCADE,
                        entry TEXT NOT NULL, title TEXT, artist TEXT, album TEXT,
                        duration_ms INTEGER, mime TEXT, modified_seconds INTEGER,
                        PRIMARY KEY (source, entry)
                    )
                """.trimIndent())
                addNasColumns(db)
            }

            override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
                check(oldVersion == 1 && newVersion == 2)
                addNasColumns(db)
            }

            private fun addNasColumns(db: SQLiteDatabase) {
                db.execSQL("ALTER TABLE tracks ADD COLUMN size_bytes INTEGER")
                db.execSQL("ALTER TABLE tracks ADD COLUMN etag TEXT")
                db.execSQL("ALTER TABLE tracks ADD COLUMN search_text TEXT")
                db.execSQL("ALTER TABLE sources ADD COLUMN scanned_at INTEGER")
            }
        }
    }

    private fun Cursor.track(source: MusicSource) = CatalogTrack(
        source.key(getString(0)), getString(1), getString(2), getString(3),
        if (isNull(4)) null else getLong(4), getString(5), if (isNull(6)) null else getLong(6),
        if (isNull(7)) null else getLong(7), getString(8)
    )

    private fun SQLiteDatabase.rows(source: MusicSource, key: String? = null): Cursor {
        val sql = "SELECT $columns FROM tracks WHERE source=?"
        return if (key == null) rawQuery("$sql ORDER BY entry", arrayOf(source.id))
        else rawQuery("$sql AND entry=?", arrayOf(source.id, key))
    }

    suspend fun find(key: TrackKey): CatalogTrack? = withContext(Dispatchers.IO) {
        helper.value.readableDatabase.rows(key.source, key.value).use {
            if (it.moveToFirst()) it.track(key.source) else null
        }
    }

    suspend fun tracks(source: MusicSource): List<CatalogTrack> = withContext(Dispatchers.IO) {
        helper.value.readableDatabase.rows(source).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    ensureActive()
                    add(cursor.track(source))
                }
            }
        }
    }

    // First collection reads the last committed snapshot even if no server is reachable.
    fun observe(source: MusicSource) = changes.map { it[source] }.distinctUntilChanged()
        .map { tracks(source) }

    /** null means never scanned. A successfully indexed empty source still has a revision. */
    suspend fun revision(source: MusicSource): Long? = withContext(Dispatchers.IO) {
        helper.value.readableDatabase.rawQuery(
            "SELECT revision FROM sources WHERE id=?", arrayOf(source.id)
        ).use { if (it.moveToFirst()) it.getLong(0) else null }
    }

    internal data class NasStats(val songs: Int, val scannedAt: Long)
    internal data class Matches(val total: Int, val tracks: List<CatalogTrack>)

    suspend fun nasStats(source: MusicSource.Nas) = withContext(Dispatchers.IO) {
        helper.value.readableDatabase.rawQuery(
            """SELECT scanned_at, (SELECT count(*) FROM tracks WHERE source=sources.id)
               FROM sources WHERE id=? AND scanned_at IS NOT NULL""", arrayOf(source.id)
        ).use { if (it.moveToFirst()) NasStats(it.getInt(1), it.getLong(0)) else null }
    }

    // Normalize in Kotlin because SQLite's built-in lower() handles only ASCII.
    // The primary key narrows the scan to a source. No path leaves SQLite for count-only queries.
    private fun CatalogTrack.searchText() = if (key.source is MusicSource.Nas)
        listOfNotNull(key.value, title, artist, album).joinToString("\n").lowercase() else null

    suspend fun searchNas(
        sources: Set<MusicSource.Nas>, query: String, countOnly: Boolean = false
    ): Matches = withContext(Dispatchers.IO) {
        val terms = query.trim().lowercase().split(Regex("""\s+"""), limit = 64).filter { it.isNotEmpty() }
        val filters = terms.joinToString("") { " AND instr(coalesce(search_text,lower(entry)),?)>0" }
        val sql = if (countOnly) "SELECT count(*) FROM tracks WHERE source=?$filters"
            else "SELECT $columns FROM tracks WHERE source=?$filters ORDER BY entry"
        val songs = mutableListOf<CatalogTrack>()
        var total = 0
        for (source in sources) {
            ensureActive()
            helper.value.readableDatabase.rawQuery(sql, (listOf(source.id) + terms).toTypedArray()).use { cursor ->
                if (countOnly) {
                    if (cursor.moveToFirst()) total += cursor.getInt(0)
                } else while (cursor.moveToNext()) {
                    ensureActive()
                    total++
                    songs.add(cursor.track(source))
                }
            }
        }
        Matches(total, songs)
    }

    suspend fun forgetNas(source: MusicSource.Nas) = withContext(Dispatchers.IO) {
        helper.value.writableDatabase.delete("sources", "id=?", arrayOf(source.id))
        notifyChanged(source)
    }

    suspend fun applyScan(source: MusicSource, scan: LibraryScan) = withContext(Dispatchers.IO) {
        if (scan !is LibraryScan.Complete) return@withContext
        val changed = HashMap<String, CatalogTrack>(scan.tracks.size)
        for (track in scan.tracks) {
            ensureActive()
            require(track.key.source == source && changed.put(track.key.value, track) == null) {
                "Mixed sources or duplicate track in music scan"
            }
        }

        val db = helper.value.writableDatabase
        val removed = mutableListOf<String>()
        db.beginTransaction()
        try {
            db.rows(source).use { cursor ->
                while (cursor.moveToNext()) {
                    ensureActive()
                    val old = cursor.track(source)
                    val key = old.key.value
                    val new = changed[key]
                    if (new == null) removed.add(key)
                    else if (new == old) changed.remove(key)
                }
            }
            db.execSQL("INSERT OR IGNORE INTO sources(id,revision) VALUES(?,0)", arrayOf(source.id))
            if (changed.isNotEmpty() || removed.isNotEmpty()) {
                for (entry in removed) {
                    ensureActive()
                    db.delete("tracks", "source=? AND entry=?", arrayOf(source.id, entry))
                }
                for ((entry, row) in changed) {
                    ensureActive()
                    db.execSQL(
                        """INSERT OR REPLACE INTO tracks
                            (source,entry,title,artist,album,duration_ms,mime,modified_seconds,size_bytes,etag,search_text)
                            VALUES(?,?,?,?,?,?,?,?,?,?,?)""",
                        arrayOf<Any?>(source.id, entry, row.title, row.artist, row.album,
                            row.durationMs, row.mimeType, row.modifiedSeconds, row.sizeBytes, row.etag, row.searchText())
                    )
                }
                db.execSQL("UPDATE sources SET revision=revision+1 WHERE id=?", arrayOf(source.id))
            }
            ensureActive()
            if (source is MusicSource.Nas) {
                db.execSQL("UPDATE sources SET scanned_at=? WHERE id=?",
                    arrayOf<Any>(System.currentTimeMillis(), source.id))
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        if (changed.isNotEmpty() || removed.isNotEmpty()) notifyChanged(source)
    }

    private fun notifyChanged(source: MusicSource) {
        changes.update { it + (source to ((it[source] ?: 0L) + 1)) }
    }

    private companion object {
        const val columns = "entry,title,artist,album,duration_ms,mime,modified_seconds,size_bytes,etag"
    }

    override fun close() {
        if (helper.isInitialized()) helper.value.close()
    }
}
