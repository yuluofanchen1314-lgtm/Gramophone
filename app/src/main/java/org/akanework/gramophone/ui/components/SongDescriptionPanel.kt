// SPDX-License-Identifier: GPL-3.0-or-later
package org.akanework.gramophone.ui.components

import android.annotation.SuppressLint
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.os.Build
import android.view.MotionEvent
import android.view.View
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.widget.TooltipCompat
import androidx.core.content.edit
import androidx.core.view.isVisible
import androidx.media3.common.MediaItem
import com.google.android.material.button.MaterialButton
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.akanework.gramophone.R
import org.akanework.gramophone.logic.getFile
import org.akanework.gramophone.logic.utils.DescriptionSettings
import org.akanework.gramophone.logic.utils.SongDescriptionReader
import org.akanework.gramophone.ui.fragments.settings.PlayerSettingsActivity

internal class SongDescriptionPanel(
    private val root: View,
    private val scope: CoroutineScope,
    private val prefs: SharedPreferences,
    private val expanded: () -> Boolean
) {
    private val context = root.context
    private val reader = SongDescriptionReader(context)
    private val toggle = root.findViewById<MaterialButton>(R.id.description_toggle)!!
    private val cover = root.findViewById<View>(R.id.full_sheet_cover)!!
    private val panel = root.findViewById<ScrollView>(R.id.description_panel)!!
    private val heading = root.findViewById<TextView>(R.id.description_heading)!!
    private val body = root.findViewById<TextView>(R.id.description_body)!!
    private val coverAccessibility = cover.importantForAccessibility
    private var job: Job? = null
    private var suggestFolder = false
    var reading = false
        private set

    init {
        toggle.setOnClickListener { show(!reading, animate = true) }
        // Keep scrolling long notes from dragging the whole player down.
        @SuppressLint("ClickableViewAccessibility")
        panel.setOnTouchListener { view, event ->
            if (event.actionMasked == MotionEvent.ACTION_DOWN &&
                (view.canScrollVertically(1) || view.canScrollVertically(-1))
            ) view.parent.requestDisallowInterceptTouchEvent(true)
            false
        }
    }

    fun stop() {
        job?.cancel()
        suggestFolder = false
    }

    fun bind(item: MediaItem?) {
        stop()
        val reopen = reading
        show(false, animate = false)
        toggle.isVisible = false
        body.text = ""
        panel.scrollTo(0, 0)
        val song = item?.getFile() ?: return
        if (!prefs.getBoolean(DescriptionSettings.ENABLED, true)) return
        val clean = prefs.getBoolean(DescriptionSettings.CLEAN, true)
        val trees = prefs.getStringSet(DescriptionSettings.TREES, emptySet()).orEmpty()
        reading = reopen
        job = scope.launch {
            val metadata = item.mediaMetadata
            val text = withContext(Dispatchers.IO) {
                reader.read(song, metadata.title?.toString(), metadata.artist?.toString(), clean, trees)
            }
            if (text == null) {
                reading = false
                suggestFolder = trees.isEmpty()
                maybeHint()
            } else {
                body.text = text
                toggle.isVisible = true
                show(reading, animate = false)
            }
        }
    }

    fun maybeHint() {
        if (!suggestFolder || Build.VERSION.SDK_INT < 30 || !root.isShown ||
            !expanded() ||
            prefs.getBoolean(DescriptionSettings.HINT, false)
        ) return
        prefs.edit { putBoolean(DescriptionSettings.HINT, true) }
        Snackbar.make(root, R.string.description_hint, Snackbar.LENGTH_LONG)
            .setAction(R.string.description_settings) {
                context.startActivity(Intent(context, PlayerSettingsActivity::class.java))
            }.show()
    }

    fun restore(open: Boolean) {
        reading = open
        if (toggle.isVisible) show(open, animate = false)
    }

    fun close() = show(false, animate = true)

    private fun show(open: Boolean, animate: Boolean) {
        reading = open
        val label = context.getString(if (open) R.string.description_cover else R.string.song_description)
        toggle.contentDescription = label
        TooltipCompat.setTooltipText(toggle, label)
        toggle.setIconResource(if (open) R.drawable.ic_album else R.drawable.ic_song_description)
        cover.importantForAccessibility =
            if (open) View.IMPORTANT_FOR_ACCESSIBILITY_NO else coverAccessibility
        panel.animate().cancel()
        val target = if (open) 1f else 0f
        if (animate && (open || panel.isVisible)) {
            panel.isVisible = true
            panel.animate().alpha(target).setDuration(250L).withEndAction {
                panel.isVisible = open
            }.start()
        } else {
            panel.alpha = target
            panel.isVisible = open
        }
    }

    fun colors(surface: Int, onSurface: Int, primary: Int) {
        panel.setBackgroundColor(surface)
        body.setTextColor(onSurface)
        heading.setTextColor(primary)
        toggle.iconTint = ColorStateList.valueOf(onSurface)
    }
}
