// SPDX-License-Identifier: GPL-3.0-or-later
package org.akanework.gramophone

import android.os.SystemClock
import android.view.MotionEvent
import android.view.ViewGroup
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.core.view.descendants
import androidx.media3.common.Player
import androidx.media3.datasource.DataSource
import okhttp3.Credentials
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.akanework.gramophone.logic.GramophonePlaybackService
import org.akanework.gramophone.logic.library.CatalogTrack
import org.akanework.gramophone.logic.library.DavProfileStore
import org.akanework.gramophone.logic.library.MusicCatalog
import org.akanework.gramophone.logic.library.NasDataSource
import org.akanework.gramophone.ui.fragments.settings.NasSettingsActivity
import java.util.concurrent.CopyOnWriteArrayList

/** 120 seconds of silent 16-bit mono PCM, generated entirely in memory. */
internal object NasStreamProbe {
    private const val RATE = 44100
    const val SIZE = 44 + RATE * 2 * 120

    private fun wave() = Buffer().apply {
        writeUtf8("RIFF").writeIntLe(SIZE - 8).writeUtf8("WAVEfmt ").writeIntLe(16)
        writeShortLe(1).writeShortLe(1).writeIntLe(RATE).writeIntLe(RATE * 2)
        writeShortLe(2).writeShortLe(16).writeUtf8("data").writeIntLe(SIZE - 44)
        val silence = ByteArray(8192)
        while (size < SIZE) write(silence, 0, minOf(SIZE - size.toInt(), silence.size))
    }

    fun verify(screen: NasSettingsActivity, song: CatalogTrack, catalog: MusicCatalog,
               store: DavProfileStore, secret: String, ui: (() -> Unit) -> Unit,
               await: (String, () -> Boolean) -> Unit, capture: (String) -> Unit) {
        val data = wave()
        val requests = CopyOnWriteArrayList<Long>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            check(request.method == "GET" && request.url.host == "relay.invalid")
            check(request.url.pathSegments.last() == song.key.value.substringAfterLast('/'))
            check(request.header("Authorization") == Credentials.basic("listener", secret))
            val offset = request.header("Range")!!.removePrefix("bytes=").removeSuffix("-").toLong()
            requests.add(offset)
            if (offset >= SIZE) return@addInterceptor Response.Builder().request(request)
                .protocol(Protocol.HTTP_1_1).code(416).message("Range Not Satisfiable")
                .header("Content-Range", "bytes */$SIZE").body(ByteArray(0).toResponseBody()).build()
            val bytes = data.clone()
            bytes.skip(offset)
            // WAV metadata probing can reopen at the start of the data chunk.
            // Interrupt the audio itself, not just the initial header request.
            if (offset < 100 && requests.none { it in 100_000L..500_000L }) bytes.resizePrefix()
            if (offset > RATE * 2 * 80) Thread.sleep(650)
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(206)
                .header("Content-Range", "bytes $offset-${SIZE - 1}/$SIZE")
                .message("Partial Content").body(object : ResponseBody() {
                    override fun contentType() = null
                    override fun contentLength() = SIZE - offset
                    override fun source() = bytes
                }).build()
        }.build()
        val owner = checkNotNull(GramophonePlaybackService.instanceForWidgetAndLyricsOnly)
        val player = checkNotNull(owner.endedWorkaroundPlayer)
        // The production session, extractor, retry policy, decoder and player are unchanged.
        val field = owner.javaClass.getDeclaredField("nasSources").apply { isAccessible = true }
        val original = field.get(owner)
        var restore: () -> Unit = {}
        try {
            ui {
                check(!player.playWhenReady)
                val items = List(player.mediaItemCount) { player.getMediaItemAt(it) }
                val index = player.currentMediaItemIndex
                val position = player.currentPosition
                val title = checkNotNull(player.currentTitle)
                val pinned = player.currentIsPinned
                val initial = player.currentIsOriginal
                restore = {
                    player.pause()
                    player.setMediaItems(items, index, position, title, pinned, initial,
                        null, false, null, null, null)
                    player.prepare()
                }
                field.set(owner, DataSource.Factory { NasDataSource(catalog, { store.load() }, client) })
                screen.play(song, true)
            }
            await("stream resume after truncated body") {
                check(player.playerError == null) { "NAS error ${player.playerError?.errorCode} offsets=$requests" }
                player.currentMediaItem?.mediaId == song.key.mediaId && player.isPlaying &&
                    player.currentPosition > 300 && player.bufferedPosition > 10_000 && requests.any { it in 100_000L..500_000L }
            }
            check(requests[0] == 0L && requests.any { it in 390_000L..400_044L }) { "Offsets $requests" }
            val beforeSeek = requests.size
            ui {
                check(player.isCurrentMediaItemSeekable && player.duration in 119_990..120_010)
                player.seekTo(95_000)
            }
            await("NAS rebuffer on forward seek") { player.playbackState == Player.STATE_BUFFERING }
            await("NAS ranged playback") {
                player.isPlaying && player.currentPosition in 95_300..99_999 &&
                    requests.drop(beforeSeek).any { it in RATE * 2 * 94L..RATE * 2 * 96L }
            }
            ui { player.pause() }
            Thread.sleep(450)
            capture("stream")
            ui { player.seekTo(12_000) }
            await("paused backward seek") {
                !player.playWhenReady && player.currentPosition in 11_900..12_100 &&
                    player.playbackState == Player.STATE_READY
            }
            Thread.sleep(450)
            dragSlider(screen, ui)
            await("dragging the NAS slider keeps playback paused") {
                !player.playWhenReady && player.currentPosition in 55_000..65_000 &&
                    player.playbackState == Player.STATE_READY
            }
        } finally {
            ui {
                field.set(owner, original)
                restore()
            }
        }
    }

    // Locate the real Compose slider independent of screen density and insets.
    private fun dragSlider(screen: NasSettingsActivity, ui: (() -> Unit) -> Unit) {
        fun slider(node: SemanticsNode): Rect? =
            if (node.config.contains(SemanticsActions.SetProgress)) node.boundsInWindow
            else node.children.firstNotNullOfOrNull { slider(it) }
        lateinit var bounds: Rect
        ui {
            val root = (screen.window.decorView as ViewGroup).descendants
                .filterIsInstance<RootForTest>().first()
            bounds = checkNotNull(slider(root.semanticsOwner.rootSemanticsNode))
        }
        val start = SystemClock.uptimeMillis()
        fun send(action: Int, fraction: Float) = ui {
            val event = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action,
                bounds.left + bounds.width * fraction, bounds.center.y, 0)
            try {
                check(screen.dispatchTouchEvent(event))
            } finally {
                event.recycle()
            }
        }
        send(MotionEvent.ACTION_DOWN, .1f)
        for (step in 1..8) {
            Thread.sleep(30)
            send(MotionEvent.ACTION_MOVE, .1f + .05f * step)
        }
        send(MotionEvent.ACTION_UP, .5f)
    }

    private fun Buffer.resizePrefix() {
        val prefix = readByteArray(400_000)
        clear()
        write(prefix)
    }
}
