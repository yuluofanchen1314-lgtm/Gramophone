// SPDX-License-Identifier: GPL-3.0-or-later
package org.akanework.gramophone

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.akanework.gramophone.logic.library.CatalogTrack
import org.akanework.gramophone.logic.library.LibraryScan
import org.akanework.gramophone.logic.library.MusicCatalog
import org.akanework.gramophone.logic.library.MusicLibrary
import org.akanework.gramophone.logic.library.MusicSource
import org.akanework.gramophone.logic.library.NasRoute
import org.akanework.gramophone.logic.library.TrackKey
import org.akanework.gramophone.ui.adapters.SongAdapter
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
class MusicCatalogTest {
    private val app = RuntimeEnvironment.getApplication()
    private val db = MusicCatalog(app)
    private val device = MusicSource.Device
    private val nas = MusicSource.Nas(UUID.randomUUID())
    private val other = MusicSource.Nas(UUID.randomUUID())
    private val local = CatalogTrack(device.key("42"), "Local")
    private val remote = CatalogTrack(nas.key("歌手/100% #1's.flac"), "同名", "歌手", "专辑",
        215000L, "audio/flac", 12345L)

    @After fun close() = db.close()

    private fun complete(vararg tracks: CatalogTrack) = LibraryScan.Complete(tracks.toList())

    @Test fun stableIdentityDoesNotDependOnPlaybackRoute() {
        assertEquals("MediaStore:42", local.key.mediaId)
        assertEquals(local.key, TrackKey.fromMediaId("MediaStore:42"))
        assertEquals(remote.key, TrackKey.fromMediaId(remote.key.mediaId))
        assertNotEquals(remote.key, other.key(remote.key.value))
        assertNull(TrackKey.fromMediaId("Nas:bad:track"))
        assertNull(TrackKey.fromMediaId("MediaStore:0042"))
        for (path in listOf("", "/root", "a/../b", "./a", "x//y", "a\\b", "https://example.org/music")) {
            assertTrue(runCatching { nas.key(path) }.isFailure)
        }
    }

    @Test fun sourceIsolationAndDurableReopen() = runBlocking {
        val copy = remote.copy(key = other.key(remote.key.value), title = "Other")
        db.applyScan(nas, complete(remote))
        db.applyScan(other, complete(copy))
        db.applyScan(device, complete(local))
        db.close()
        MusicCatalog(app).use { reopened ->
            assertEquals(listOf(remote), reopened.tracks(nas))
            assertEquals(copy, reopened.find(copy.key))
            assertEquals(local, reopened.find(local.key))
            assertEquals(1L, reopened.revision(nas))
        }
    }

    @Test fun incrementalChangeRemovalAndOfflineAreDistinct() = runBlocking {
        assertNull(db.revision(nas))
        val second = remote.copy(key = nas.key("other.mp3"))
        db.applyScan(nas, complete(remote, second))
        db.applyScan(nas, complete(second, remote))
        assertEquals(1L, db.revision(nas))
        val update = remote.copy(artist = "New")
        db.applyScan(nas, complete(update))
        assertEquals(2L, db.revision(nas))
        assertNull(db.find(second.key))
        db.applyScan(nas, LibraryScan.Unavailable)
        assertEquals(update, db.find(remote.key))
        assertEquals(2L, db.revision(nas))
        db.applyScan(nas, complete())
        assertTrue(db.tracks(nas).isEmpty())
        assertEquals(3L, db.revision(nas))
    }

    @Test fun invalidBatchCannotReplaceGoodData() = runBlocking {
        db.applyScan(nas, complete(remote))
        for (scan in listOf(complete(local), complete(remote, remote))) {
            assertTrue(runCatching { db.applyScan(nas, scan) }.exceptionOrNull() is IllegalArgumentException)
        }
        assertEquals(listOf(remote), db.tracks(nas))
    }

    @Test fun failedInsertRollsBackPriorDeletes() = runBlocking {
        db.applyScan(nas, complete(remote))
        SQLiteDatabase.openDatabase(File(app.noBackupFilesDir, "music-catalog.db").path,
            null, SQLiteDatabase.OPEN_READWRITE).use {
            it.execSQL("""CREATE TRIGGER fail_insert BEFORE INSERT ON tracks
                BEGIN SELECT RAISE(ABORT, 'simulated write failure'); END""")
        }
        val next = remote.copy(key = nas.key("replacement.flac"))
        assertTrue(runCatching { db.applyScan(nas, complete(next)) }.isFailure)
        assertEquals(listOf(remote), db.tracks(nas))
        assertEquals(1L, db.revision(nas))
    }

    @Test fun observersReceiveOnlyCommittedSourceChanges() = runBlocking {
        db.applyScan(nas, complete(remote))
        withTimeout(5000) {
            val started = kotlinx.coroutines.CompletableDeferred<Unit>()
            val changes = async {
                val result = mutableListOf<List<CatalogTrack>>()
                db.observe(nas).take(2).collect {
                    result.add(it)
                    started.complete(Unit)
                }
                result
            }
            started.await()
            db.applyScan(device, complete(local))
            db.applyScan(nas, LibraryScan.Unavailable)
            db.applyScan(nas, complete(remote))
            db.applyScan(nas, complete())
            assertEquals(listOf(listOf(remote), emptyList<CatalogTrack>()), changes.await())
        }
    }

    @Test fun localWriterAndUnifiedQueriesUseTheRightSource() = runBlocking {
        val job = Job()
        fun item(track: CatalogTrack, route: String) = MediaItem.Builder()
            .setMediaId(track.key.mediaId).setUri(route)
            .setMediaMetadata(MediaMetadata.Builder().setTitle(track.title).setArtist(track.artist)
                .setAlbumTitle(track.album).build()).build()
        val phone = item(local, "content://media/external/audio/media/42")
        MusicCatalog(app).use { it.applyScan(nas, complete(remote)) }
        val feed = MutableStateFlow<NasRoute?>(NasRoute { Uri.parse("https://lan.invalid/song") })
        val library = MusicLibrary(flowOf(listOf(phone)), db, CoroutineScope(job + Dispatchers.IO),
            mapOf(nas to feed))
        try {
            library.onDeviceScan(listOf(phone))
            withTimeout(5000) {
                while (db.find(local.key) == null) delay(20)
            }
            assertEquals(local, db.find(local.key))
            val lan = checkNotNull(library.resolve(remote.key.mediaId))
            assertEquals("lan.invalid", lan.localConfiguration?.uri?.host)
            assertEquals(listOf(phone, lan), library.songs.first())
            assertEquals(listOf(lan), library.search(flowOf(" 歌手 ")).first())
            assertEquals(listOf(lan), library.search("专辑"))
            assertEquals(listOf(phone), library.search("LOCAL"))
            assertTrue(library.search("歌手", deviceOnly = true).isEmpty())
            feed.value = null
            assertNull(library.resolve(remote.key.mediaId))
            assertEquals(listOf(phone), library.songs.first())
            assertEquals(remote, db.find(remote.key))
            feed.value = NasRoute { Uri.parse("https://relay.invalid/song") }
            val away = checkNotNull(library.resolve(remote.key.mediaId))
            assertEquals("relay.invalid", away.localConfiguration?.uri?.host)
            assertEquals(lan.mediaId, away.mediaId)
            assertEquals(remote.key.value, SongAdapter.MediaItemHelper.getFilePath(away))
        } finally {
            job.cancelAndJoin()
        }
    }
}
