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
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.File

/** Rebuildable metadata only. No audio, credentials, connection routes or expiring URLs. */
internal class MusicCatalog(context: Context) : Closeable {
    private val app = context.applicationContext
    private val changes = MutableStateFlow(emptyMap<MusicSource, Long>())
    private val helper = lazy {
        object : SQLiteOpenHelper(app, File(app.noBackupFilesDir, "music-catalog.db").path, null, 1) {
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
            }

            override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
                error("Missing music catalog migration from $oldVersion to $newVersion")
            }
        }
    }

    private fun Cursor.track(source: MusicSource) = CatalogTrack(
        source.key(getString(0)), getString(1), getString(2), getString(3),
        if (isNull(4)) null else getLong(4), getString(5), if (isNull(6)) null else getLong(6)
    )

    private fun SQLiteDatabase.rows(source: MusicSource, key: String? = null): Cursor {
        val sql = "SELECT entry,title,artist,album,duration_ms,mime,modified_seconds FROM tracks WHERE source=?"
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
                            (source,entry,title,artist,album,duration_ms,mime,modified_seconds)
                            VALUES(?,?,?,?,?,?,?,?)""",
                        arrayOf<Any?>(source.id, entry, row.title, row.artist, row.album,
                            row.durationMs, row.mimeType, row.modifiedSeconds)
                    )
                }
                db.execSQL("UPDATE sources SET revision=revision+1 WHERE id=?", arrayOf(source.id))
            }
            ensureActive()
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        if (changed.isNotEmpty() || removed.isNotEmpty()) {
            changes.update { it + (source to ((it[source] ?: 0L) + 1)) }
        }
    }

    override fun close() {
        if (helper.isInitialized()) helper.value.close()
    }
}
