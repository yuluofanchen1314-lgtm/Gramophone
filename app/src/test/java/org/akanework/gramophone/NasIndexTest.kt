// SPDX-License-Identifier: GPL-3.0-or-later
package org.akanework.gramophone

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.akanework.gramophone.logic.library.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class NasIndexTest {
    private val app = RuntimeEnvironment.getApplication()
    private val db = MusicCatalog(app)
    private val profile = DavProfile(UUID.randomUUID(), "NAS", "https://home.invalid/Music/",
        "https://relay.invalid/Music/", "", "")
    private val source = profile.source
    private fun file(name: String, etag: String = "v1") = DavEntry(name, false, 42, etag)
    private fun dir(name: String) = DavEntry(name, true, null)
    private fun fake(block: suspend (List<String>) -> List<DavEntry>) =
        NasScanner(DavBrowser { _, _, path -> block(path) })

    @After fun close() = db.close()

    @Test fun migrateV1WithoutDroppingDeviceRows() = runBlocking {
        val path = File(app.noBackupFilesDir, "music-catalog.db")
        SQLiteDatabase.openOrCreateDatabase(path, null).use {
            it.execSQL("CREATE TABLE sources(id TEXT PRIMARY KEY NOT NULL,revision INTEGER NOT NULL)")
            it.execSQL("""CREATE TABLE tracks(source TEXT NOT NULL REFERENCES sources(id) ON DELETE CASCADE,
                entry TEXT NOT NULL,title TEXT,artist TEXT,album TEXT,duration_ms INTEGER,mime TEXT,
                modified_seconds INTEGER,PRIMARY KEY(source,entry))""")
            it.execSQL("INSERT INTO sources VALUES('MediaStore',7)")
            it.execSQL("INSERT INTO tracks(source,entry,title) VALUES('MediaStore','42','原有歌曲')")
            it.version = 1
        }
        val local = MusicSource.Device.key("42")
        assertEquals("原有歌曲", db.find(local)?.title)
        assertEquals(7L, db.revision(MusicSource.Device))
        db.applyScan(source, fake { listOf(file("New.flac")) }.scan(profile, false))
        assertEquals("原有歌曲", db.find(local)?.title)
        assertEquals(42L, db.tracks(source).single().sizeBytes)
    }

    @Test fun nestedSearchSurvivesReopenAndMatchesLiteralTerms() = runBlocking {
        val seen = mutableListOf<List<String>>()
        val scan = fake { path ->
            seen.add(path)
            when (path.size) {
                0 -> listOf(dir("歌手"), dir("#recycle"), dir("@eaDir"), file("cover.jpg"))
                1 -> listOf(dir("专辑 #1"))
                else -> listOf(file("A-Team - 夏天_100%.FLAC"), file("01-序曲.mp3"), file("无损.dsf"),
                    file("歌手-歌曲简介.txt"), file("._track.mp3"), file("words.lrc"),
                    DavEntry("zero.wav", false, 0), file("poster.png"))
            }
        }.scan(profile, true)
        assertEquals(3, seen.size)
        assertEquals(3, scan.tracks.size)
        db.applyScan(source, scan)
        db.close()
        MusicCatalog(app).use { reopened ->
            assertEquals(3, reopened.nasStats(source)?.songs)
            val result = reopened.searchNas(setOf(source), " 专辑   a-team 夏天 ")
            val row = result.tracks.single()
            assertEquals("A-Team", row.artist)
            assertEquals("夏天_100%", row.title)
            assertEquals("专辑 #1", row.album)
            assertEquals("audio/flac", row.mimeType)
            assertEquals("歌手/专辑 #1/A-Team - 夏天_100%.FLAC", row.key.value)
            assertEquals(1, reopened.searchNas(setOf(source), "_100%", true).total)
            assertEquals(0, reopened.searchNas(setOf(source), "missing").total)
            assertEquals("01-序曲", reopened.searchNas(setOf(source), "序曲").tracks.single().title)
        }
    }

    @Test fun rescansUpdateOnlyChangedSourceAndDeleteIsScoped() = runBlocking {
        val other = MusicSource.Nas(UUID.randomUUID())
        val name = "Same.mp3"
        val local = CatalogTrack(MusicSource.Device.key("1"), "Same")
        db.applyScan(MusicSource.Device, LibraryScan.Complete(listOf(local)))
        db.applyScan(other, LibraryScan.Complete(listOf(CatalogTrack(other.key(name), "Same"))))
        val original = fake { listOf(file(name), file("Old.mp3")) }
        db.applyScan(source, original.scan(profile, false))
        db.applyScan(source, original.scan(profile, true))
        assertEquals(1L, db.revision(source))
        db.applyScan(source, fake { listOf(file(name, "v2"), file("New.ogg")) }.scan(profile, true))
        assertEquals(2L, db.revision(source))
        assertNull(db.find(source.key("Old.mp3")))
        assertEquals("v2", db.find(source.key(name))?.etag)
        assertEquals(2, db.searchNas(setOf(source, other), "same").total)
        db.applyScan(source, LibraryScan.Complete(emptyList()))
        assertEquals(0, db.nasStats(source)?.songs)
        db.forgetNas(other)
        assertNull(db.nasStats(other))
        assertTrue(db.tracks(other).isEmpty())
        assertEquals(local, db.find(local.key))
    }

    @Test fun interruptionAndPartialFailuresKeepLastCompleteSnapshot() = runBlocking {
        val old = fake { listOf(file("old.aac")) }.scan(profile, false)
        db.applyScan(source, old)
        val before = db.nasStats(source)
        val started = CompletableDeferred<Unit>()
        val scanner = fake {
            if (it.isEmpty()) listOf(file("new.mp3"), dir("offline"))
            else {
                started.complete(Unit)
                awaitCancellation()
            }
        }
        val task = launch { db.applyScan(source, scanner.scan(profile, false)) }
        withTimeout(5000) { started.await() }
        task.cancelAndJoin()
        val denied = fake { if (it.isEmpty()) listOf(dir("private")) else throw DavError(403) }
        assertTrue(runCatching { db.applyScan(source, denied.scan(profile, true)) }.exceptionOrNull() is DavError)
        assertEquals(before, db.nasStats(source))
        assertEquals(old.tracks, db.tracks(source))
    }

    @Test fun countsAndRowsUseTheSameUnicodeAndLiteralMetadata() = runBlocking {
        val rows = List(1500) { i ->
            CatalogTrack(source.key("folder/$i.mp3"), "Étude", "Björk",
                if (i % 3 == 0) "100%_live" else "10000live")
        }
        db.applyScan(source, LibraryScan.Complete(rows))
        val text = "BJÖRK étude 100%_"
        val count = db.searchNas(setOf(source), text, countOnly = true)
        assertTrue(count.tracks.isEmpty())
        assertEquals(500, count.total)
        assertEquals(count.total, db.searchNas(setOf(source), text).tracks.size)
        assertEquals(0, db.searchNas(setOf(source), "not'found").total)
    }

    @Test fun directoryAliasesCannotRunForever() = runBlocking {
        val loop = fake { listOf(dir("again")) }
        assertTrue(runCatching { loop.scan(profile, false) }.exceptionOrNull() is ScanLimit)
    }
}
