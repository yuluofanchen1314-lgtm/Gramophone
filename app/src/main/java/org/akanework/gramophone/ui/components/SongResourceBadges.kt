// SPDX-License-Identifier: GPL-3.0-or-later
package org.akanework.gramophone.ui.components

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.util.AttributeSet
import android.view.Gravity
import android.widget.ImageView
import android.widget.LinearLayout
import androidx.appcompat.widget.AppCompatTextView
import androidx.core.view.isVisible
import androidx.core.widget.TextViewCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.findViewTreeLifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.media3.common.MediaItem
import androidx.preference.PreferenceManager
import coil3.BitmapImage
import coil3.dispose
import coil3.imageLoader
import coil3.load
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.request.crossfade
import coil3.request.error
import com.google.android.material.color.MaterialColors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import org.akanework.gramophone.R
import org.akanework.gramophone.logic.ui.placeholderScaleToFit
import org.akanework.gramophone.logic.utils.DescriptionSettings
import org.akanework.gramophone.logic.utils.SongStatusReader

/** Only bound song rows show these indicators. Other adapters share the recycled view pool. */
internal class SongResourceBadges(context: Context, attrs: AttributeSet?) : LinearLayout(context, attrs) {
    private val density = resources.displayMetrics.density
    private val active = MaterialColors.getColor(this, com.google.android.material.R.attr.colorPrimaryContainer)
    private val onActive = MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnPrimaryContainer)
    private val inactive = MaterialColors.getColor(this, com.google.android.material.R.attr.colorSurfaceContainerHigh)
    private val onInactive = MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurfaceVariant)
    private val labels = listOf(R.string.badge_cover, R.string.badge_lyrics, R.string.badge_notes)
    private val chips = labels.map { label ->
        AppCompatTextView(context).apply {
            setText(label)
            gravity = Gravity.CENTER
            includeFontPadding = false
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            maxLines = 1
            TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(
                this, 8, 11, 1, android.util.TypedValue.COMPLEX_UNIT_SP)
            background = GradientDrawable().apply { cornerRadius = 5 * density }
            addView(this, LayoutParams(0, LayoutParams.MATCH_PARENT, 1f).apply {
                marginStart = (3 * density).toInt()
            })
        }
    }
    private var task: Job? = null
    private var start: (() -> Unit)? = null
    internal var mediaId: String? = null
        private set
    internal var status = Status()
        private set

    internal data class Status(val cover: Boolean? = null, val lyrics: Boolean? = null, val notes: Boolean? = null)

    internal fun show(value: Status) {
        status = value
        val values = listOf(value.cover, value.lyrics, value.notes)
        contentDescription = chips.mapIndexed { i, chip ->
            val found = values[i]
            (chip.background as GradientDrawable).setColor(if (found == true) active else inactive)
            chip.setTextColor(if (found == true) onActive else onInactive)
            chip.paint.isStrikeThruText = found == false
            chip.paint.alpha = if (found == true) 255 else 200
            chip.invalidate()
            val description = when (found) {
                true -> R.string.badge_found
                false -> R.string.badge_missing
                null -> R.string.badge_unknown
            }
            context.getString(description, chip.text)
        }.joinToString(", ")
    }

    fun bind(item: MediaItem, store: SongStatusReader, cover: ImageView, placeholder: Int) {
        clear()
        mediaId = item.mediaId
        isVisible = true
        show(Status())
        cover.dispose()
        cover.setImageResource(placeholder)
        start = {
            val owner = checkNotNull(findViewTreeLifecycleOwner())
            task = owner.lifecycleScope.launch {
                owner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                    store.snapshots.collectLatest { snapshot ->
                        load(item, store, snapshot, cover, placeholder)
                    }
                }
            }
        }
        if (isAttachedToWindow) start?.invoke()
    }

    private suspend fun load(
        item: MediaItem, store: SongStatusReader, snapshot: SongStatusReader.Snapshot,
        cover: ImageView, placeholder: Int
    ) = coroutineScope {
        show(Status())
        launch {
            val lyrics = store.lyrics(item, snapshot)
            show(status.copy(lyrics = lyrics))
        }
        val files = try {
            store.files(item, snapshot)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        show(status.copy(notes = files?.let { it.description != null }))
        val preferLocal = PreferenceManager.getDefaultSharedPreferences(context)
            .getBoolean(DescriptionSettings.COVERS, true)
        for (uri in files?.covers.orEmpty()) {
            val size = maxOf(cover.width, cover.height, (56 * density).toInt())
            val request = ImageRequest.Builder(context).data(uri).size(size, size)
                .memoryCachePolicy(CachePolicy.DISABLED).build()
            val result = context.imageLoader.execute(request)
            currentCoroutineContext().ensureActive()
            if (result !is SuccessResult || result.image !is BitmapImage) continue
            show(status.copy(cover = true))
            if (preferLocal) {
                cover.dispose()
                cover.setImageBitmap((result.image as BitmapImage).bitmap)
                return@coroutineScope
            }
            break
        }
        // The provider URI exists even for songs with no artwork. Count actual loads only.
        val alreadyFound = status.cover == true
        val result = cover.load(item.mediaMetadata.artworkUri) {
            placeholderScaleToFit(placeholder)
            crossfade(true)
            error(placeholder)
        }.job.await()
        currentCoroutineContext().ensureActive()
        show(status.copy(cover = alreadyFound || result is SuccessResult))
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        start?.invoke()
    }

    override fun onDetachedFromWindow() {
        task?.cancel()
        task = null
        super.onDetachedFromWindow()
    }

    fun clear() {
        task?.cancel()
        task = null
        start = null
        mediaId = null
        status = Status()
        contentDescription = null
        isVisible = false
    }
}
