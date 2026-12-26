// SPDX-License-Identifier: GPL-3.0-or-later
package org.akanework.gramophone

import android.app.Application
import android.content.Context
import android.content.ContentProvider
import android.content.ContentValues
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import android.widget.TextView
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.core.view.isVisible
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import org.akanework.gramophone.logic.utils.DescriptionSettings
import org.akanework.gramophone.logic.utils.SongDescriptionReader
import org.akanework.gramophone.ui.components.SongDescriptionPanel
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.fakes.RoboCursor
import org.robolectric.shadows.ShadowContentResolver
import uk.akane.libphonograph.items.EXTRA_FILE
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class SongDescriptionPanelTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun readFromAuthorizedParentFolder() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val resolver = shadowOf(context.contentResolver)
        val tree = DocumentsContract.buildTreeDocumentUri(DescriptionSettings.PROVIDER, "primary:Music")
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, "primary:Music/Album")
        val id = "primary:Music/Album/曲名简介.txt"
        val cursor = RoboCursor().apply {
            setResults(arrayOf(
                arrayOf<Any>("曲名简介.txt", id, 0L, 0L),
                arrayOf<Any>("曲名.jpg", "primary:Music/Album/曲名.jpg", 1200L, 1L),
                arrayOf<Any>("歌手-曲名.png", "primary:Music/Other/歌手-曲名.png", 123L, 1L)
            ))
        }
        resolver.setCursor(children, cursor)
        resolver.registerInputStream(DocumentsContract.buildDocumentUriUsingTree(tree, id),
            "来自已授权目录".byteInputStream())
        val reader = SongDescriptionReader(context)
        val song = File("/sdcard/Music/Album/歌手-曲名.mp3")
        val files = reader.read(song, "曲名", "歌手", true, setOf(tree.toString()), true, true)
        assertEquals("来自已授权目录", files.description)
        assertEquals(listOf(DocumentsContract.buildDocumentUriUsingTree(tree,
            "primary:Music/Album/曲名.jpg")), files.covers)
        assertTrue(cursor.isClosed)
        val denied = reader.read(song, "曲名", "歌手", true, emptySet(), true, true)
        assertNull(denied.description)
        assertTrue(denied.covers.isEmpty())
    }

    @Test
    fun imageOnlyListingStillFindsNotesFromMediaStore() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val resolver = shadowOf(context.contentResolver)
        val tree = DocumentsContract.buildTreeDocumentUri(DescriptionSettings.PROVIDER, "primary:Music")
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, "primary:Music/Album")
        resolver.setCursor(children, RoboCursor().apply {
            setResults(arrayOf(arrayOf<Any>("曲名.png", "primary:Music/Album/曲名.png", 12L, 1L)))
        })
        val media = android.provider.MediaStore.Files.getContentUri(android.provider.MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val mediaCursor = MatrixCursor(arrayOf("_display_name", "_id", "_size", "date_modified"))
        mediaCursor.addRow(arrayOf<Any>("曲名简介.txt", 42L, 0L, 0L))
        ShadowContentResolver.registerProviderInternal("media", object : ContentProvider() {
            override fun onCreate() = true
            override fun getType(uri: Uri) = null
            override fun insert(uri: Uri, values: ContentValues?) = error("Unexpected insert")
            override fun update(uri: Uri, values: ContentValues?, where: String?,
                args: Array<out String>?) = error("Unexpected update")
            override fun delete(uri: Uri, where: String?, args: Array<out String>?) = error("Unexpected delete")
            override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                args: Array<out String>?, sortOrder: String?): MatrixCursor {
                assertEquals(media, uri)
                assertEquals("Music/Album/", args?.first())
                return mediaCursor
            }
        })
        resolver.registerInputStream(android.content.ContentUris.withAppendedId(media, 42L),
            "歌曲介绍".byteInputStream())
        val files = SongDescriptionReader(context).read(File("/sdcard/Music/Album/曲名.mp3"),
            "曲名", null, true, setOf(tree.toString()), true, true)
        assertEquals(1, files.covers.size)
        assertTrue("Missing media query on API ${android.os.Build.VERSION.SDK_INT} at $media", mediaCursor.isClosed)
        assertEquals("歌曲介绍", files.description)
    }

    @Test fun coversAndNotesCanBeEnabledIndependently() = runBlocking {
        val reader = SongDescriptionReader(RuntimeEnvironment.getApplication())
        val song = File(folder.root, "歌手-曲名.mp3")
        folder.newFile("曲名简介.txt").writeText("介绍")
        val titleImage = folder.newFile("曲名.png")
        val stemImage = folder.newFile("歌手-曲名.WeBp")
        folder.newFile("其他.jpg")
        java.io.RandomAccessFile(folder.newFile("曲名.jpg"), "rw").use { it.setLength(17L * 1024 * 1024) }
        val covers = reader.read(song, "曲名", "歌手", true, emptySet(), false, true)
        assertNull(covers.description)
        assertEquals(listOf(stemImage, titleImage).map { android.net.Uri.fromFile(it) }, covers.covers)
        val notes = reader.read(song, "曲名", "歌手", true, emptySet(), true, false)
        assertEquals("介绍", notes.description)
        assertTrue(notes.covers.isEmpty())
    }

    @Test @Config(qualifiers = "w390dp-h830dp-port")
    fun portrait() = checkPlayer(390, 830)

    @Test @Config(qualifiers = "w830dp-h390dp-land-night")
    fun landscape() = checkPlayer(830, 390)

    private fun checkPlayer(width: Int, height: Int) = runBlocking {
        val context = ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.Theme_Gramophone)
        val root = ConstraintLayout(context)
        LayoutInflater.from(context).inflate(R.layout.full_player, root, true)
        val prefs = context.getSharedPreferences("test", Context.MODE_PRIVATE)
        var details = 0
        val controller = SongDescriptionPanel(root, this, prefs, expanded = { true }) { details++ }
        val cover = root.findViewById<View>(R.id.full_sheet_cover)!!
        val button = root.findViewById<View>(R.id.description_toggle)!!
        val panel = root.findViewById<View>(R.id.description_panel)!!
        val expand = root.findViewById<View>(R.id.description_expand)!!
        val back = root.findViewById<View>(R.id.description_back)!!
        val scroll = root.findViewById<android.widget.ScrollView>(R.id.description_scroll)!!
        val frame = panel.parent
        val body = root.findViewById<TextView>(R.id.description_body)!!
        val timer = root.findViewById<View>(R.id.timer)!!
        assertFalse(button.isVisible)
        fun media(title: String): MediaItem {
            val song = File(folder.root, "歌手-$title.mp3")
            val extras = Bundle().apply { putString(EXTRA_FILE, song.path) }
            return MediaItem.Builder().setMediaMetadata(MediaMetadata.Builder().setTitle(title)
                .setArtist("歌手").setExtras(extras).build()).build()
        }
        suspend fun finishReading() = coroutineContext.job.children.toList().joinAll()
        val article = (1..120).joinToString("\n") { "第一首 第${it}行" }
        folder.newFile("甲简介.txt").writeText(article)
        folder.newFile("歌手-乙简介.txt").writeText("第二首")
        folder.newFile("乙.txt").writeText("优先级较低")
        folder.newFolder("other").resolve("丙简介.txt").writeText("目录不同")
        controller.bind(media("甲"))
        finishReading()
        assertTrue(button.isVisible)
        assertFalse(panel.isVisible)
        assertEquals(article, body.text.toString())
        assertTrue(cover.performLongClick())
        assertEquals(1, details)
        assertFalse(controller.reading)
        assertTrue(cover.performClick())
        assertTrue(panel.isVisible)
        assertTrue(controller.reading)
        assertTrue(body.performClick())
        assertFalse(controller.reading)
        assertEquals(1, details)
        button.performClick()
        assertTrue(controller.reading)
        assertTrue(panel.isVisible)
        val density = context.resources.displayMetrics.density
        fun exact(dp: Int) = View.MeasureSpec.makeMeasureSpec((dp * density).toInt(), View.MeasureSpec.EXACTLY)
        root.measure(exact(width), exact(height))
        root.layout(0, 0, root.measuredWidth, root.measuredHeight)
        assertTrue(panel.width > 0 && panel.height > 0)
        assertTrue(button.bottom <= root.height && button.left >= 0)
        if (width > height) assertTrue(button.top >= timer.bottom)
        else assertTrue(button.right <= timer.left)
        fun layout() {
            root.measure(exact(width), exact(height))
            root.layout(0, 0, root.measuredWidth, root.measuredHeight)
        }
        assertTrue(expand.isVisible && !back.isVisible)
        scroll.scrollTo(0, 120)
        assertEquals(120, scroll.scrollY)
        assertTrue(expand.performClick())
        layout()
        assertTrue(controller.fullscreen && controller.reading)
        assertSame(root, panel.parent)
        assertEquals(root.width, panel.width)
        assertEquals(root.height, panel.height)
        assertEquals("甲", root.findViewById<TextView>(R.id.description_heading)!!.text.toString())
        assertEquals("歌手", root.findViewById<TextView>(R.id.description_artist)!!.text.toString())
        assertFalse(body.isClickable)
        assertTrue(back.isVisible && !expand.isVisible)
        scroll.scrollTo(0, 360)
        assertEquals(360, scroll.scrollY)
        assertTrue(back.performClick())
        layout()
        assertEquals(120, scroll.scrollY)
        assertFalse(controller.fullscreen)
        assertSame(frame, panel.parent)
        assertTrue(controller.reading && body.isClickable)
        assertTrue(expand.performClick())
        layout()
        assertEquals(360, scroll.scrollY)
        val saved = Bundle().also(controller::save)
        controller.close()
        controller.close()
        controller.restore(saved)
        layout()
        assertTrue(controller.fullscreen)
        assertEquals(360, scroll.scrollY)
        controller.bind(media("甲"))
        finishReading()
        layout()
        assertTrue(controller.fullscreen)
        assertEquals(360, scroll.scrollY)
        controller.close()
        layout()
        assertEquals(120, scroll.scrollY)
        expand.performClick()
        layout()
        controller.bind(media("乙"))
        finishReading()
        layout()
        assertFalse(controller.fullscreen)
        assertSame(frame, panel.parent)
        assertEquals(0, scroll.scrollY)
        assertTrue(panel.isVisible)
        assertEquals("第二首", body.text.toString())
        expand.performClick()
        assertTrue(controller.fullscreen)
        controller.bind(media("甲"))
        controller.bind(media("丙"))
        finishReading()
        assertFalse(panel.isVisible)
        assertFalse(button.isVisible)
        assertEquals("", body.text.toString())
        assertFalse(controller.fullscreen)
        cover.performClick()
        assertEquals(2, details)
        assertFalse(controller.reading)
        prefs.edit().putBoolean(DescriptionSettings.ENABLED, false).apply()
        controller.bind(media("甲"))
        finishReading()
        assertFalse(button.isVisible)
        cover.performClick()
        assertEquals(3, details)
        assertFalse(controller.reading)
    }
}
