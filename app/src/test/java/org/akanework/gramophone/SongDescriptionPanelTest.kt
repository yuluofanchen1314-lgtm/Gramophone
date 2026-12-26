// SPDX-License-Identifier: GPL-3.0-or-later
package org.akanework.gramophone

import android.app.Application
import android.content.Context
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
            setResults(arrayOf(arrayOf<Any>("曲名简介.txt", id, 0L, 0L)))
        }
        resolver.setCursor(children, cursor)
        resolver.registerInputStream(DocumentsContract.buildDocumentUriUsingTree(tree, id),
            "来自已授权目录".byteInputStream())
        val reader = SongDescriptionReader(context)
        val song = File("/sdcard/Music/Album/歌手-曲名.mp3")
        assertEquals("来自已授权目录", reader.read(song, "曲名", "歌手", true, setOf(tree.toString())))
        assertTrue(cursor.isClosed)
        assertNull(reader.read(song, "曲名", "歌手", true, emptySet()))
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
        val panel = root.findViewById<android.widget.ScrollView>(R.id.description_panel)!!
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
        folder.newFile("甲简介.txt").writeText("第一首")
        folder.newFile("歌手-乙简介.txt").writeText("第二首")
        folder.newFile("乙.txt").writeText("优先级较低")
        folder.newFolder("other").resolve("丙简介.txt").writeText("目录不同")
        controller.bind(media("甲"))
        finishReading()
        assertTrue(button.isVisible)
        assertFalse(panel.isVisible)
        assertEquals("第一首", body.text.toString())
        assertTrue(cover.performLongClick())
        assertEquals(1, details)
        assertFalse(controller.reading)
        assertTrue(cover.performClick())
        assertTrue(panel.isVisible)
        assertTrue(controller.reading)
        assertTrue(panel.getChildAt(0).performClick())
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
        controller.bind(media("乙"))
        finishReading()
        assertTrue(panel.isVisible)
        assertEquals("第二首", body.text.toString())
        controller.bind(media("甲"))
        controller.bind(media("丙"))
        finishReading()
        assertFalse(panel.isVisible)
        assertFalse(button.isVisible)
        assertEquals("", body.text.toString())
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
