// SPDX-License-Identifier: GPL-3.0-or-later
package org.akanework.gramophone.ui.components

import android.annotation.SuppressLint
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.widget.TooltipCompat
import androidx.core.content.edit
import androidx.core.view.ViewCompat
import androidx.core.view.children
import androidx.core.view.doOnLayout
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
    private val root: ViewGroup,
    private val scope: CoroutineScope,
    private val prefs: SharedPreferences,
    private val expanded: () -> Boolean,
    private val openDetails: () -> Unit
) {
    private val context = root.context
    private val reader = SongDescriptionReader(context)
    private val toggle = root.findViewById<MaterialButton>(R.id.description_toggle)!!
    private val cover = root.findViewById<View>(R.id.full_sheet_cover)!!
    private val panel = root.findViewById<View>(R.id.description_panel)!!
    private val frame = panel.parent as ViewGroup
    private val inlineParams = panel.layoutParams
    private val scroll = root.findViewById<ScrollView>(R.id.description_scroll)!!
    private val expand = root.findViewById<MaterialButton>(R.id.description_expand)!!
    private val back = root.findViewById<MaterialButton>(R.id.description_back)!!
    private val artist = root.findViewById<TextView>(R.id.description_artist)!!
    private val accessibility = mutableMapOf<View, Int>()
    private var title: CharSequence? = null
    private var track: String? = null
    private var inlineY = 0
    private var fullY = 0
    private var reopenFull = false
    val fullscreen get() = panel.parent === root
    private val heading = root.findViewById<TextView>(R.id.description_heading)!!
    private val body = root.findViewById<TextView>(R.id.description_body)!!
    private val coverAccessibility = cover.importantForAccessibility
    private var job: Job? = null
    private var suggestFolder = false
    private var loadingNotes = false
    private var pendingCoverTap = false
    var reading = false
        private set

    init {
        expand.setOnClickListener {
            if (reading && !fullscreen) {
                rememberPosition()
                setFullscreen(true)
            }
        }
        back.setOnClickListener { close() }
        toggle.setOnClickListener { if (reading) close() else show(true, animate = true) }
        cover.setOnClickListener {
            when {
                toggle.isVisible -> show(true, animate = true)
                loadingNotes -> pendingCoverTap = true
                else -> openDetails()
            }
        }
        cover.setOnLongClickListener {
            pendingCoverTap = false
            openDetails()
            true
        }

        // A drag lets ScrollView intercept and cancel the child's click. Only block
        // ancestors above ScrollView so the bottom sheet doesn't steal the gesture.
        body.setOnClickListener { if (reading && !fullscreen) close() }
        @SuppressLint("ClickableViewAccessibility")
        body.setOnTouchListener { _, event ->
            if (event.actionMasked == MotionEvent.ACTION_DOWN &&
                (scroll.canScrollVertically(1) || scroll.canScrollVertically(-1))
            ) scroll.parent.requestDisallowInterceptTouchEvent(true)
            false
        }
    }

    internal val indexHits get() = reader.indexHits

    fun stop() {
        cancelRead()
        reader.invalidate()
    }

    private fun cancelRead() {
        job?.cancel()
        loadingNotes = false
        pendingCoverTap = false
        suggestFolder = false
    }

    fun bind(item: MediaItem?, showCovers: suspend (List<Uri>) -> Unit = {}) {
        cancelRead()
        val reopen = reading
        val song = item?.getFile()
        rememberPosition()
        val sameSong = song != null && track == song.path
        reopenFull = sameSong && (fullscreen || reopenFull)
        if (fullscreen) setFullscreen(false)
        show(false, animate = false)
        if (!sameSong) {
            inlineY = 0
            fullY = 0
        }
        track = song?.path
        toggle.isVisible = false
        cover.contentDescription = context.getString(R.string.details)
        body.text = ""
        title = null
        artist.text = ""
        scroll.scrollTo(0, 0)
        val notes = prefs.getBoolean(DescriptionSettings.ENABLED, true)
        val covers = prefs.getBoolean(DescriptionSettings.COVERS, true)
        if (!notes) reopenFull = false
        if (song == null || (!notes && !covers)) {
            job = scope.launch { showCovers(emptyList()) }
            return
        }
        val clean = prefs.getBoolean(DescriptionSettings.CLEAN, true)
        val trees = prefs.getStringSet(DescriptionSettings.TREES, emptySet()).orEmpty()
        loadingNotes = notes
        reading = notes && reopen
        job = scope.launch {
            val metadata = item.mediaMetadata
            val files = withContext(Dispatchers.IO) {
                reader.read(song, metadata.title?.toString(), metadata.artist?.toString(),
                    clean, trees, notes, covers)
            }
            loadingNotes = false
            val text = files.description
            val tapped = pendingCoverTap && root.isShown && expanded()
            pendingCoverTap = false
            if (text == null) {
                reading = false
                reopenFull = false
                suggestFolder = notes && trees.isEmpty()
                if (tapped) openDetails() else maybeHint()
            } else {
                title = metadata.title?.takeIf { it.isNotBlank() } ?: song.nameWithoutExtension
                artist.text = metadata.artist
                body.text = text
                toggle.isVisible = true
                cover.contentDescription = context.getString(R.string.description_cover_actions)
                show(reading || tapped, animate = tapped)
                if (reading && reopenFull) setFullscreen(true)
                reopenFull = false
            }
            showCovers(files.covers)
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

    private fun rememberPosition() {
        // During a rebind the scroll view may still report the old mode's offset.
        if (!reading || !panel.isVisible || !scroll.isLaidOut || scroll.isLayoutRequested) return
        if (fullscreen) fullY = scroll.scrollY else inlineY = scroll.scrollY
    }

    fun save(state: Bundle) {
        rememberPosition()
        state.putBoolean("Description", reading)
        state.putBoolean("DescriptionFull", fullscreen || reopenFull)
        state.putString("DescriptionTrack", track)
        state.putInt("DescriptionInlineY", inlineY)
        state.putInt("DescriptionFullY", fullY)
    }

    fun restore(state: Bundle) {
        val savedTrack = state.getString("DescriptionTrack")
        if (track != null && track != savedTrack) return
        track = savedTrack
        reading = state.getBoolean("Description")
        reopenFull = reading && state.getBoolean("DescriptionFull")
        inlineY = state.getInt("DescriptionInlineY")
        fullY = state.getInt("DescriptionFullY")
        if (toggle.isVisible) {
            show(reading, animate = false)
            if (reopenFull) setFullscreen(true)
            reopenFull = false
        }
    }

    fun close() {
        reopenFull = false
        rememberPosition()
        if (fullscreen) setFullscreen(false) else show(false, animate = true)
    }

    // Move the same scroll view so large notes are laid out only once per mode.
    private fun setFullscreen(full: Boolean) {
        if (fullscreen == full) return
        panel.animate().cancel()
        panel.alpha = 1f
        (panel.parent as ViewGroup).removeView(panel)
        if (full) {
            for (view in root.children) {
                accessibility[view] = view.importantForAccessibility
                view.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            }
            root.addView(panel, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        } else {
            for ((view, value) in accessibility) view.importantForAccessibility = value
            accessibility.clear()
            frame.addView(panel, inlineParams)
        }
        panel.translationZ = if (full) 16 * context.resources.displayMetrics.density else 0f
        expand.isVisible = !full
        back.isVisible = full
        heading.text = if (full) title else context.getString(R.string.song_description)
        artist.isVisible = full && artist.text.isNotBlank()
        body.textSize = if (full) 18f else 16f
        body.isClickable = !full
        ViewCompat.setAccessibilityPaneTitle(panel, if (full) title else null)
        restorePosition()
    }

    private fun restorePosition() {
        scroll.doOnLayout { scroll.scrollTo(0, if (fullscreen) fullY else inlineY) }
    }

    private fun show(open: Boolean, animate: Boolean) {
        reading = open
        if (open) restorePosition()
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
        artist.setTextColor(onSurface)
        back.iconTint = ColorStateList.valueOf(onSurface)
        expand.setTextColor(primary)
        expand.iconTint = ColorStateList.valueOf(primary)
        toggle.iconTint = ColorStateList.valueOf(onSurface)
    }
}
