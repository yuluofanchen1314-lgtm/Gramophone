// SPDX-License-Identifier: GPL-3.0-or-later
package org.akanework.gramophone

import android.app.Application
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import android.view.View.MeasureSpec
import android.widget.FrameLayout
import android.widget.TextView
import androidx.core.view.isVisible
import androidx.media3.common.Metadata
import androidx.media3.extractor.metadata.vorbis.VorbisComment
import org.akanework.gramophone.logic.utils.SongStatusReader
import org.akanework.gramophone.ui.components.SongResourceBadges
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class SongStatusTest {
    private val context = ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.Theme_Gramophone)

    @Test fun embeddedLyricsNeedReadableText() {
        val reader = SongStatusReader(context)
        fun has(key: String, value: String) =
            reader.hasLyrics(Metadata(VorbisComment(key, value)), 44100, "audio/flac")
        assertTrue(has("LYRICS", "[00:01.00]测试文字"))
        assertTrue(has("LYRICS", "Unsynced text"))
        assertFalse(has("LYRICS", "  "))
        assertFalse(has("TITLE", "Track title"))
    }

    @Test fun rowsDistinguishMissingFromUnknownAndClearForReuse() {
        val badges = SongResourceBadges(context, null)
        badges.isVisible = true
        badges.show(SongResourceBadges.Status(true, false, null))
        fun struck(index: Int) = (badges.getChildAt(index) as TextView).paint.isStrikeThruText
        assertFalse(struck(0))
        assertTrue(struck(1))
        assertFalse(struck(2))
        assertTrue(badges.contentDescription.contains(
            context.getString(R.string.badge_missing, context.getString(R.string.badge_lyrics))))
        badges.show(SongResourceBadges.Status(lyrics = true))
        assertFalse(struck(1))
        badges.clear()
        assertFalse(badges.isVisible)
        assertNull(badges.contentDescription)
        assertEquals(SongResourceBadges.Status(), badges.status)
    }

    @Test fun badgesFitListLargeListAndCompactGrid() {
        for (layout in listOf(R.layout.adapter_list_card, R.layout.adapter_list_card_larger,
            R.layout.adapter_grid_card)) {
            val grid = layout == R.layout.adapter_grid_card
            val row = LayoutInflater.from(context).inflate(layout, FrameLayout(context), false)
            val badges = row.findViewById<SongResourceBadges>(R.id.song_resource_badges)
            assertFalse(badges.isVisible)
            badges.isVisible = true
            badges.show(SongResourceBadges.Status(true, false, true))
            row.findViewById<View>(R.id.now_playing).isVisible = true
            val width = ((if (grid) 112 else 360) * context.resources.displayMetrics.density).toInt()
            row.measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
                if (grid) MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
                else MeasureSpec.makeMeasureSpec(row.layoutParams.height, MeasureSpec.EXACTLY))
            row.layout(0, 0, width, row.measuredHeight)
            assertTrue(badges.left >= 0 && badges.right <= width && badges.width > 0)
            assertTrue(badges.top >= 0 && badges.bottom <= row.height)
            if (grid) {
                val frame = row.findViewById<View>(R.id.cover_frame)
                assertTrue(badges.left >= frame.left && badges.right <= frame.right)
            } else {
                val title = row.findViewById<View>(R.id.title)
                val artist = row.findViewById<View>(R.id.artist)
                val playing = row.findViewById<View>(R.id.now_playing)
                assertTrue(title.width > artist.width && title.right <= playing.left)
                assertTrue(artist.width > 0 && artist.right <= badges.left)
                assertTrue(badges.right <= row.findViewById<View>(R.id.more).left)
                assertTrue(playing.bottom <= badges.top + 1)
            }
        }
    }
}
