// SPDX-License-Identifier: GPL-3.0-or-later
package org.akanework.gramophone

import android.app.Application
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.akanework.gramophone.logic.utils.DescriptionNames
import org.akanework.gramophone.logic.utils.SongDescriptionReader
import org.akanework.gramophone.logic.utils.SongResourceIndex
import org.akanework.gramophone.logic.utils.SongResourceIndex.Entry
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class SongResourceIndexTest {
    @get:Rule val folder = TemporaryFolder()

    private fun keys(stem: String) = DescriptionNames(stem, null, null).lookupKeys(true, true)

    @Test fun oneScanForDifferentSongsAndMisses() = runBlocking {
        val index = SongResourceIndex { 0 }
        var scans = 0
        suspend fun files(stem: String) = index.lookup("album", 100L, keys(stem)) { add ->
            scans++
            repeat(5000) {
                add(Entry("曲目${it}简介.txt"))
                add(Entry("曲目$it.jpg"))
            }
            true
        }
        repeat(1000) {
            val id = it * 5
            assertEquals(listOf("曲目${id}简介.txt", "曲目$id.jpg"), files("曲目$id").map { it.name })
        }
        assertTrue(files("其他").isEmpty())
        assertEquals(1, scans)
        assertEquals(1000, index.hits)
    }

    @Test fun imageFallbackDoesNotEvictNotesFromTheSameFolder() = runBlocking {
        val index = SongResourceIndex { 0 }
        var scans = 0
        fun listNotes(add: (Entry) -> Unit): Boolean {
            scans++
            repeat(10000) { add(Entry("曲目$it.txt")) }
            return true
        }
        repeat(3) {
            val song = DescriptionNames("曲目$it", null, null)
            val all = song.lookupKeys(true, true)
            val images = song.lookupKeys(false, true)
            assertEquals("曲目$it.txt", index.lookup("tree", 1, all, ::listNotes).single().name)
            assertTrue(index.lookup("file", 1, images, ::listNotes).isEmpty())
            assertTrue(index.lookup("media", 1, images, ::listNotes).isEmpty())
        }
        assertEquals(3, scans)
        // A later request for text must not treat an images-only listing as complete.
        assertEquals("曲目1.txt", index.lookup("file", 1, keys("曲目1"), ::listNotes).single().name)
    }

    @Test fun expiryChangesAndIncompleteResults() = runBlocking {
        var now = 0L
        var scans = 0
        val index = SongResourceIndex { now }
        suspend fun find(source: String, stamp: Long, complete: Boolean = true) =
            index.lookup(source, stamp, keys("Demo")) { add ->
                scans++
                if (complete) add(Entry("ＤＥＭＯ.PNG", mediaId = scans.toLong()))
                complete
            }.singleOrNull()?.mediaId
        assertNull(find("tree", 0, false))
        assertEquals(2L, find("tree", 0))
        assertEquals(2L, find("tree", 0))
        assertEquals(3L, find("other grant", 0))
        now += 30_000
        assertEquals(4L, find("tree", 0))
        assertEquals(5L, find("tree", 10))
        assertEquals(6L, find("tree", 11))
        now += 300_000
        assertEquals(7L, find("tree", 11))
    }

    @Test fun concurrentReadsAndEviction() = runBlocking {
        val index = SongResourceIndex { 0 }
        val scans = AtomicInteger()
        suspend fun find(source: String) = index.lookup(source, 0, keys("A")) { add ->
            scans.incrementAndGet()
            add(Entry("A.txt"))
            true
        }.single().name
        val reads = List(12) { async(Dispatchers.Default) { find("same") } }.awaitAll()
        assertTrue(reads.all { it == "A.txt" })
        assertEquals(1, scans.get())
        repeat(16) { find("other$it") }
        find("same")
        assertEquals(18, scans.get())
    }

    @Test fun oversizedDirectoryStillMatchesFilesAtBothEnds() = runBlocking {
        val index = SongResourceIndex { 0 }
        val found = index.lookup("huge", 0, keys("A")) { add ->
            add(Entry("A.txt"))
            repeat(17000) { add(Entry("$it.png")) }
            add(Entry("A.webp"))
            true
        }
        assertEquals(listOf("A.txt", "A.webp"), found.map { it.name })
        assertTrue(index.lookup("huge", 0, keys("A")) { true }.isEmpty())
    }

    @Test fun directFilesStayFreshWithoutReusingTextAcrossSongs() = runBlocking {
        val reader = SongDescriptionReader(RuntimeEnvironment.getApplication())
        val dir = folder.root
        val note = folder.newFile("甲简介.txt").apply { writeText("旧内容") }
        val cover = folder.newFile("歌手 - 乙.WebP")
        suspend fun read(title: String) = reader.read(
            File(dir, "歌手-$title.mp3"), title, "歌手", true, emptySet(), true, true)
        assertEquals("旧内容", read("甲").description)
        assertEquals(listOf(android.net.Uri.fromFile(cover)), read("乙").covers)
        assertTrue(reader.indexHits > 0)
        note.writeText("新内容")
        assertEquals("新内容", read("甲").description)
        assertNull(read("丙").description)
        val stamp = dir.lastModified()
        folder.newFile("丙.txt").writeText("新增")
        assertTrue(dir.setLastModified(stamp + 4000))
        assertEquals("新增", read("丙").description)
        assertTrue(cover.delete())
        assertTrue(read("乙").covers.isEmpty())
        reader.invalidate()
        assertEquals(0, reader.indexHits)
        assertEquals("新内容", read("甲").description)
    }
}
