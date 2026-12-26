// SPDX-License-Identifier: GPL-3.0-or-later
package org.akanework.gramophone

import android.app.Activity
import android.app.Instrumentation
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.widget.ImageView
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.PixelCopy
import android.view.View
import android.widget.TextView
import androidx.core.view.descendants
import androidx.viewpager2.widget.ViewPager2
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import com.google.android.material.bottomsheet.BottomSheetBehavior
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.akanework.gramophone.logic.GramophonePlaybackService
import org.akanework.gramophone.logic.gramophoneApplication
import org.akanework.gramophone.logic.library.CatalogTrack
import org.akanework.gramophone.logic.library.MusicCatalog
import org.akanework.gramophone.logic.library.MusicSource
import org.akanework.gramophone.logic.utils.LastPlayedManager
import org.akanework.gramophone.logic.utils.SemanticLyrics
import org.akanework.gramophone.ui.MainActivity
import org.akanework.gramophone.ui.fragments.settings.NasSettingsActivity
import org.akanework.gramophone.ui.components.LyricsView
import org.akanework.gramophone.ui.components.SongResourceBadges
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.CompletableFuture
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/** Runs inside the personal debug application. No system input injection or storage grants. */
class PlaybackProbe : Instrumentation() {
    private lateinit var args: Bundle
    private lateinit var activity: MainActivity
    private lateinit var first: String
    private lateinit var second: String
    private var originalPosition: Long? = null
    private var savedQueue: List<MediaItem>? = null
    private var savedIndex = 0
    private val handler = Handler(Looper.getMainLooper())
    private val service: Player get() = checkNotNull(
        GramophonePlaybackService.instanceForWidgetAndLyricsOnly?.endedWorkaroundPlayer
    ) { "Playback service disconnected" }

    override fun onCreate(arguments: Bundle) {
        super.onCreate(arguments)
        args = arguments
        start()
    }

    private fun <T> ui(block: () -> T): T {
        val task = FutureTask { block() }
        handler.post(task)
        return task.get(8, TimeUnit.SECONDS)
    }

    private fun await(label: String, predicate: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + 10000
        while (SystemClock.elapsedRealtime() < end) {
            if (ui(predicate)) return
            Thread.sleep(120)
        }
        error("Timed out: $label")
    }

    private fun report(message: String) {
        sendStatus(1, Bundle().apply { putString("stream", "$message\n") })
    }

    private fun view(id: Int): View = checkNotNull(activity.findViewById(id)) {
        "Missing view " + activity.resources.getResourceEntryName(id)
    }

    private fun click(id: Int) {
        await("click " + targetContext.resources.getResourceEntryName(id)) {
            val v = view(id)
            v.isShown && v.isEnabled && v.width > 0 && v.performClick()
        }
    }

    @Volatile private var davProbe: DavProbe? = null

    override fun callActivityOnCreate(activity: Activity, icicle: Bundle?) {
        if (activity is NasSettingsActivity) davProbe?.install(activity)
        super.callActivityOnCreate(activity, icicle)
    }

    private fun checkNas() {
        val probe = DavProbe(activity.application)
        val monitor = addMonitor(NasSettingsActivity::class.java.name, null, false)
        davProbe = probe
        try {
            ui { activity.startActivity(Intent(activity, NasSettingsActivity::class.java)) }
            val screen = checkNotNull(waitForMonitorWithTimeout(monitor, 10000) as? NasSettingsActivity)
            try {
                probe.run(screen, { ui(it) }, ::await) { capture(it, screen) }
            } finally {
                ui { screen.finish() }
            }
            await("return from NAS settings") { activity.hasWindowFocus() && activity.getPlayer() != null }
            report("PASS NAS streaming, interrupted transfer resume, buffering, forward and paused backward seek, slider drag")
            report("PASS NAS settings, encrypted add/edit/remove, WebDAV scan, offline search and partial failure recovery")
        } finally {
            davProbe = null
            removeMonitor(monitor)
            probe.dispose()
        }
    }

    private fun capture(name: String, target: Activity = activity) {
        val result = CompletableFuture<Bitmap>()
        ui {
            val root = target.window.decorView
            val bitmap = Bitmap.createBitmap(540, 540 * root.height / root.width, Bitmap.Config.ARGB_8888)
            PixelCopy.request(target.window, bitmap, { code ->
                if (code == PixelCopy.SUCCESS) result.complete(bitmap)
                else result.completeExceptionally(IllegalStateException("PixelCopy $code"))
            }, handler)
        }
        val bitmap = result.get(5, TimeUnit.SECONDS)
        try {
            File(targetContext.cacheDir, "gp-probe-$name.png").outputStream().use {
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally {
            bitmap.recycle()
        }
        report("FRAME $name")
    }

    private fun hash(text: String) = MessageDigest.getInstance("SHA-256")
        .digest(text.toByteArray()).joinToString("") { "%02x".format(it) }

    private fun checkMusicCatalog() = runBlocking {
        val library = activity.gramophoneApplication.musicLibrary
        withTimeout(10000) {
            val expected = listOf(first, second).map { id ->
                val item = checkNotNull(library.resolve(id))
                check(item.mediaId == id)
                CatalogTrack.fromDevice(item)
            }
            // Reopen through a different SQLite helper to check committed data, not a memory cache.
            MusicCatalog(targetContext).use { disk ->
                while (expected.any { disk.find(it.key) != it }) delay(100)
                check((disk.revision(MusicSource.Device) ?: 0) > 0)
            }
            val title = checkNotNull(expected.first().title)
            check(library.search(title).any { it.mediaId == first })
        }
        report("PASS persisted song metadata, lookup and search")
    }

    private fun checkResourceRows() {
        val pager = ui { activity.findViewById<ViewPager2>(R.id.fragment_viewpager) }
        val previous = ui {
            val adapter = checkNotNull(pager.adapter)
            val songs = (0 until adapter.itemCount).first { adapter.getItemId(it) == R.id.songs.toLong() }
            pager.currentItem.also { pager.setCurrentItem(songs, false) }
        }
        fun row(id: String) = pager.descendants.filterIsInstance<SongResourceBadges>()
            .firstOrNull { it.mediaId == id && it.isShown && it.getGlobalVisibleRect(android.graphics.Rect()) }
        try {
            await("resource badges on both test songs") {
                val a = row(first)?.status ?: return@await false
                val b = row(second)?.status ?: return@await false
                a.notes == true && a.lyrics == true && a.cover != null && b.notes == false &&
                    b.cover != null && b.lyrics != null && (!args.containsKey("coverRgb") || a.cover == true)
            }
            Thread.sleep(300)
            capture("resources")
            report(ui { "PASS resource badges ${row(first)?.status} / ${row(second)?.status}" })
        } finally {
            ui { pager.setCurrentItem(previous, false) }
        }
    }

    private fun setup() {
        check(targetContext.packageName == "local.personal.gramophone.debug")
        first = "MediaStore:" + args.getString("first")!!.toLong()
        second = "MediaStore:" + args.getString("second")!!.toLong()
        check(first != second)
        // On MIUI, launching the first Activity from a background test process can be blocked.
        val monitor = addMonitor(MainActivity::class.java.name, null, false)
        report("READY_FOR_LAUNCH")
        activity = checkNotNull(waitForMonitorWithTimeout(monitor, 30000) as? MainActivity) {
            "No foreground launch from the host within 30 seconds"
        }
        args.getString("temporaryCount")?.toInt()?.let { count ->
            await("original queue loaded") {
                activity.hasWindowFocus() && activity.getPlayer()?.mediaItemCount == count &&
                    GramophonePlaybackService.instanceForWidgetAndLyricsOnly?.endedWorkaroundPlayer != null
            }
            val item = runBlocking {
                withTimeout(10_000) { checkNotNull(activity.gramophoneApplication.musicLibrary.resolve(first)) }
            }
            ui {
                val player = service
                check(!player.playWhenReady && !player.shuffleModeEnabled && player.mediaItemCount == count)
                val items = List(count) { player.getMediaItemAt(it) }
                check(items.all { it.mediaId.startsWith("MediaStore:") })
                savedIndex = player.currentMediaItemIndex
                savedQueue = items
                originalPosition = player.currentPosition
                player.setMediaItem(item)
                player.prepare()
            }
        }
        await("paused test song restored") {
            activity.hasWindowFocus() && activity.getPlayer()?.currentMediaItem?.mediaId == first &&
                GramophonePlaybackService.instanceForWidgetAndLyricsOnly?.endedWorkaroundPlayer != null
        }
        ui {
            val player = service
            check(!player.playWhenReady && player.mediaItemCount == 1 &&
                player.currentMediaItem?.mediaId == first && !player.shuffleModeEnabled) {
                "Start with just the first test track paused, shuffle off"
            }
            if (savedQueue == null) originalPosition = player.currentPosition
            player.prepare()
            player.seekTo(61000)
        }
        await("player sheet settled") {
            val sheet = activity.playerBottomSheet
            sheet.visibleAndExpanded ||
                (sheet.isLaidOut && sheet.visible &&
                    BottomSheetBehavior.from(sheet).state == BottomSheetBehavior.STATE_COLLAPSED)
        }
        checkMusicCatalog()
        checkResourceRows()
        if (!ui { activity.playerBottomSheet.visibleAndExpanded }) click(R.id.player_layout)
        await("expanded player") { activity.playerBottomSheet.visibleAndExpanded }
        report("PASS launch and expand")
        checkCover(true)
        if (args.containsKey("coverRgb")) capture("cover")
    }

    // Dispatch through the real window so hit testing, child clicks and scroll interception run.
    private fun coverGesture(drag: Boolean = false, target: Int = R.id.album_cover_frame) {
        val bounds = ui {
            val frame = view(target)
            val origin = IntArray(2)
            frame.getLocationInWindow(origin)
            floatArrayOf(origin[0] + frame.width / 2f, origin[1] + frame.height / 2f, frame.height / 4f)
        }
        val start = SystemClock.uptimeMillis()
        fun send(action: Int, offset: Float) = ui {
            val event = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action,
                bounds[0], bounds[1] - offset, 0)
            try {
                check(activity.dispatchTouchEvent(event)) { "Unhandled cover gesture" }
            } finally {
                event.recycle()
            }
        }
        send(MotionEvent.ACTION_DOWN, 0f)
        if (drag) {
            for (step in 1..8) {
                Thread.sleep(30)
                send(MotionEvent.ACTION_MOVE, bounds[2] * step / 8f)
            }
        }
        Thread.sleep(80)
        send(MotionEvent.ACTION_UP, if (drag) bounds[2] else 0f)
    }

    private fun description() {
        await("description button (check folder grant and TXT)") { view(R.id.description_toggle).isShown }
        coverGesture()
        await("visible description") {
            view(R.id.description_body).isShown && view(R.id.description_panel).alpha == 1f
        }
        val body = ui { (view(R.id.description_body) as TextView).text.toString() }
        check(body.isNotBlank() && hash(body).equals(args.getString("body"), ignoreCase = true)) {
            "Description differs from expected text"
        }
        capture("description")
        if (ui { view(R.id.description_scroll).canScrollVertically(1) }) {
            coverGesture(drag = true)
            await("swipe scrolls notes") { view(R.id.description_scroll).scrollY > 0 }
            Thread.sleep(500)
            check(ui { view(R.id.description_panel).isShown && activity.playerBottomSheet.visibleAndExpanded })
            report("PASS swipe scrolls without closing")
            ui { view(R.id.description_scroll).scrollTo(0, view(R.id.description_body).height) }
            await("end of text") {
                val panel = view(R.id.description_scroll)
                panel.scrollY > 0 && !panel.canScrollVertically(1)
            }
            Thread.sleep(300)
            capture("end")
            report("PASS scroll to end")
        } else report("SKIP scroll: all text fits")
        fullscreen(body)
        coverGesture()
        await("tap notes to return") {
            !view(R.id.description_panel).isShown && view(R.id.full_sheet_cover).isShown
        }
        report("PASS tap cover to read and tap notes to return")
        click(R.id.description_toggle)
        await("book still opens notes") {
            view(R.id.description_panel).isShown && view(R.id.description_panel).alpha == 1f
        }
        click(R.id.description_toggle)
        await("back to cover") { !view(R.id.description_panel).isShown && view(R.id.full_sheet_cover).isShown }
        report("PASS description " + body.length + " characters and return to cover")
    }

    private fun fullscreen(expected: String) {
        val offset = ui { view(R.id.description_scroll).scrollY }
        click(R.id.description_expand)
        await("full screen notes") {
            val player = view(R.id.full_player)
            val panel = view(R.id.description_panel)
            view(R.id.description_back).isShown && !view(R.id.description_expand).isShown &&
                panel.parent === player && panel.height == player.height - player.paddingTop - player.paddingBottom &&
                panel.width == player.width - player.paddingLeft - player.paddingRight
        }
        check(ui {
            val metadata = service.currentMediaItem!!.mediaMetadata
            (view(R.id.description_heading) as TextView).text.toString() == metadata.title.toString() &&
                (view(R.id.description_artist) as TextView).text.toString() == metadata.artist?.toString().orEmpty() &&
                (view(R.id.description_body) as TextView).text.toString() == expected
        })
        capture("reading")
        coverGesture(target = R.id.description_scroll)
        // Exercise scrolling even on a tall screen with a short fixture. Only change
        // the rendered text for this gesture, never the file or the reader cache.
        val needsLongText = ui { !view(R.id.description_scroll).canScrollVertically(1) }
        try {
            if (needsLongText) ui {
                (view(R.id.description_body) as TextView).text =
                    (1..120).joinToString("\n") { "Scroll test $it" }
            }
            await("scrollable article") { view(R.id.description_scroll).canScrollVertically(1) }
            coverGesture(drag = true, target = R.id.description_scroll)
            await("full screen scrolling") { view(R.id.description_scroll).scrollY > 0 }
            report("PASS full screen scroll")
        } finally {
            if (needsLongText) ui { (view(R.id.description_body) as TextView).text = expected }
        }
        check(ui { view(R.id.description_back).isShown && activity.playerBottomSheet.visibleAndExpanded })
        click(R.id.description_back)
        await("back to the same place in the card") {
            view(R.id.description_expand).isShown && view(R.id.description_scroll).scrollY == offset &&
                view(R.id.description_panel).parent === view(R.id.album_cover_frame)
        }
        click(R.id.description_expand)
        await("reopen full screen") { view(R.id.description_back).isShown }
        ui { activity.onBackPressedDispatcher.onBackPressed() }
        await("system back returns to notes") {
            view(R.id.description_expand).isShown && activity.playerBottomSheet.visibleAndExpanded
        }
        report("PASS full screen text, gestures, toolbar and system back, card position")
    }

    private fun checkCover(firstTrack: Boolean) {
        val expected = args.getString("coverRgb")?.toInt(16) ?: return
        await("cover on both player views, first track = $firstTrack") {
            listOf(R.id.full_sheet_cover, R.id.preview_album_cover).all { id ->
                val drawable = (view(id) as ImageView).drawable
                val bitmap = (drawable as? BitmapDrawable)?.bitmap
                val matches = bitmap != null && bitmap.config != Bitmap.Config.HARDWARE &&
                    (bitmap.getPixel(bitmap.width / 2, bitmap.height / 2) and 0xffffff) == expected
                drawable != null && matches == firstTrack
            }
        }
        report("PASS both covers, first track = $firstTrack")
    }

    private fun switchTracks() {
        ui {
            checkNotNull(activity.getPlayer()).addMediaItem(MediaItem.Builder().setMediaId(second).build())
        }
        await("second fixture in queue") {
            service.mediaItemCount == 2 && service.getMediaItemAt(1).mediaId == second
        }
        click(R.id.description_toggle)
        await("open before next") { view(R.id.description_panel).isShown && view(R.id.description_panel).alpha == 1f }
        click(R.id.sheet_next_song)
        await("next without description") {
            service.currentMediaItem?.mediaId == second && !view(R.id.description_toggle).isShown &&
                !view(R.id.description_panel).isShown && (view(R.id.description_body) as TextView).text.isEmpty()
        }
        Thread.sleep(1100)
        check(ui { service.currentMediaItem?.mediaId == second && !view(R.id.description_toggle).isShown })
        checkCover(false)
        val panel = ui { activity.playerBottomSheet.fullPlayer.descriptionPanel }
        val hits = ui { panel.indexHits }
        click(R.id.sheet_previous_song)
        await("previous with description") {
            service.currentMediaItem?.mediaId == first && view(R.id.description_toggle).isShown
        }
        checkCover(true)
        val reused = ui { panel.indexHits } - hits
        check(reused > 0) { "Previous track did not reuse its resource index" }
        report("PASS resource index reused $reused listing(s)")
        report("PASS next, clear stale notes, previous")
        click(R.id.description_toggle)
        await("notes before external skip") { view(R.id.description_expand).isShown }
        click(R.id.description_expand)
        await("reading before external skip") { view(R.id.description_back).isShown }
        ui { service.seekToNextMediaItem() }
        await("skip while reading clears text") {
            service.currentMediaItem?.mediaId == second && !view(R.id.description_panel).isShown &&
                !activity.playerBottomSheet.fullPlayer.descriptionPanel.reading &&
                (view(R.id.description_body) as TextView).text.isEmpty() &&
                view(R.id.description_panel).parent === view(R.id.album_cover_frame)
        }
        click(R.id.sheet_previous_song)
        await("return after external skip") {
            service.currentMediaItem?.mediaId == first && view(R.id.description_toggle).isShown &&
                !view(R.id.description_panel).isShown
        }
        report("PASS changing tracks during full screen reading")
        ui {
            activity.playerBottomSheet.fullPlayer.refreshSongResources()
            check(panel.indexHits == 0)
        }
        await("resource index rebuilt after refresh") {
            view(R.id.description_toggle).isShown &&
                hash((view(R.id.description_body) as TextView).text.toString())
                    .equals(args.getString("body"), ignoreCase = true)
        }
        checkCover(true)
        report("PASS resource refresh and notes reload")
    }

    private fun lyrics() {
        ui { service.seekTo(62000) }
        click(R.id.lyrics)
        val field = LyricsView::class.java.getDeclaredField("lyrics").apply { isAccessible = true }
        await("synchronized lyrics") {
            val frame = view(R.id.lyric_frame)
            frame.isShown && field.get(frame) is SemanticLyrics.SyncedLyrics
        }
        fun lineAt(ms: Long) = ui {
            val parsed = field.get(view(R.id.lyric_frame)) as SemanticLyrics.SyncedLyrics
            parsed.text.last { it.start.toLong() <= ms && !it.isTranslated }.text
        }
        check(hash(lineAt(62000)).equals(args.getString("line1"), true)) { "First LRC cue mismatch" }
        check(hash(lineAt(70500)).equals(args.getString("line2"), true)) { "Second LRC cue mismatch" }
        Thread.sleep(1200)
        val y = ui { view(R.id.lyric_view).scrollY }
        capture("before")
        ui { service.play() }
        await("lyrics playback") { service.isPlaying && service.currentPosition in 69500..74999 }
        ui { service.pause() }
        await("lyrics auto-scroll") { !service.isPlaying && view(R.id.lyric_view).scrollY > y }
        Thread.sleep(600)
        capture("after")
        report("PASS two LRC cues and timed scrolling")
        ui { activity.onBackPressedDispatcher.onBackPressed() }
        await("close lyrics") { !view(R.id.lyric_frame).isShown && view(R.id.sheet_mid_button).isShown }
    }

    private fun background() {
        click(R.id.sheet_mid_button)
        await("play button") { service.isPlaying }
        Thread.sleep(600)
        click(R.id.sheet_mid_button)
        await("pause button") { !service.playWhenReady }
        report("PASS play and pause buttons")
        click(R.id.sheet_mid_button)
        await("resume") { service.isPlaying }
        check(ui { activity.moveTaskToBack(true) }) { "Unable to move player to background" }
        await("activity stopped") { !activity.hasWindowFocus() && activity.getPlayer() == null && service.isPlaying }
        val start = ui { service.currentPosition }
        Thread.sleep(3300)
        val delta = ui {
            check(!activity.hasWindowFocus() && service.isPlaying)
            (service.currentPosition - start).also { service.pause() }
        }
        check(delta > 2000) { "Background playback stalled" }
        report("PASS background playback advanced $delta ms")
    }

    private fun restore(position: Long) {
        ui {
            val p = service
            p.pause()
            savedQueue?.let {
                p.setMediaItems(it, savedIndex, position)
                p.prepare()
                return@ui
            }
            check(p.mediaItemCount in 1..2 && p.getMediaItemAt(0).mediaId == first)
            if (p.mediaItemCount == 2) {
                check(p.getMediaItemAt(1).mediaId == second)
                p.removeMediaItem(1)
            }
            p.seekTo(0, position)
        }
        val expected = savedQueue?.map { it.mediaId } ?: listOf(first)
        await("restored queue") {
            !service.playWhenReady && service.currentMediaItemIndex == savedIndex &&
                List(service.mediaItemCount) { service.getMediaItemAt(it).mediaId } == expected &&
                abs(service.currentPosition - position) < 500
        }
        // A paused seek does not trigger onIsPlayingChanged. Flush the normal player store
        // before Android terminates this instrumented process, then check it again on restart.
        val save = ui {
            val owner = checkNotNull(GramophonePlaybackService.instanceForWidgetAndLyricsOnly)
            val manager = owner.javaClass.getDeclaredField("lastPlayedManager").apply {
                isAccessible = true
            }.get(owner) as LastPlayedManager
            manager.save()
            LastPlayedManager::class.java.getDeclaredField("job").apply {
                isAccessible = true
            }.get(manager) as Job
        }
        runBlocking { withTimeout(5000) { save.join() } }
        val store = targetContext.getSharedPreferences("LastPlayedManager", Context.MODE_PRIVATE)
        check(!save.isCancelled && store.edit().commit() &&
            abs(store.getLong("last_played_pos", -10000) - position) < 500) { "Queue was not saved" }
        check(store.getInt("last_played_idx", -1) == savedIndex)
        report("RESTORED_MS=$position")
    }

    override fun onStart() {
        var ok = false
        try {
            setup()
            description()
            switchTracks()
            lyrics()
            checkNas()
            background()
            ok = true
        } catch (error: Throwable) {
            report("FAIL " + error.stackTraceToString().take(2500))
            runCatching {
                if (::activity.isInitialized && ui { activity.hasWindowFocus() }) capture("failure")
            }
        } finally {
            originalPosition?.let {
                try {
                    restore(it)
                } catch (error: Throwable) {
                    ok = false
                    report("RESTORE FAILED " + error.stackTraceToString().take(1200))
                }
            }
            finish(if (ok) Activity.RESULT_OK else Activity.RESULT_CANCELED,
                Bundle().apply { putString("stream", if (ok) "PROBE_PASS\n" else "PROBE_FAILED\n") })
        }
    }
}
