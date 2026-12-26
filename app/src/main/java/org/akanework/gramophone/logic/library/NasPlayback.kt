// SPDX-License-Identifier: GPL-3.0-or-later
package org.akanework.gramophone.logic.library

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy.LoadErrorInfo
import kotlinx.coroutines.runBlocking
import okhttp3.Credentials
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException

/** Saved queues contain a route and a library key, never an endpoint or credentials. */
internal enum class PlaybackRoute(val host: String) : NasRoute {
    LAN("lan"), RELAY("relay");

    override fun uriFor(key: TrackKey): Uri = Uri.Builder()
        .scheme(SCHEME).authority(host).appendPath(key.mediaId).build()

    companion object {
        const val SCHEME = "gramophone-nas"
    }
}

internal class StreamFailure(val retry: Boolean = false) : IOException("NAS stream unavailable")

// Media3 resumes progressive loads at the extractor's last consumed byte. Its loader
// owns the delay so seeking, replacing a track and releasing the player cancel retries.
internal class NasRetryPolicy : DefaultLoadErrorHandlingPolicy(4) {
    override fun getRetryDelayMsFor(info: LoadErrorInfo): Long {
        val failure = info.exception as? StreamFailure ?: return super.getRetryDelayMsFor(info)
        return delayMs(failure, info.errorCount)
    }

    fun delayMs(failure: StreamFailure, count: Int): Long =
        if (failure.retry && count in 1..4) 500L shl (count - 1) else C.TIME_UNSET
}

/** One instance per progressive period. Only the loader thread accesses the stream. */
internal class NasDataSource(
    private val catalog: MusicCatalog,
    private val profiles: suspend () -> List<DavProfile>,
    private val client: OkHttpClient = sharedClient
) : BaseDataSource(true) {
    private var uri: Uri? = null
    private var response: Response? = null
    private var input: InputStream? = null
    private var remaining = 0L
    private var openedAddress: Uri? = null
    private var version: String? = null
    private var total: Long? = null

    override fun getUri(): Uri? = uri

    override fun open(dataSpec: DataSpec): Long {
        transferInitializing(dataSpec)
        val address = dataSpec.uri
        val route = PlaybackRoute.entries.firstOrNull { it.host == address.authority }
            ?: throw StreamFailure()
        val key = TrackKey.fromMediaId(address.lastPathSegment.orEmpty()) ?: throw StreamFailure()
        if (key.source !is MusicSource.Nas || route.uriFor(key) != address ||
            key.value.any(Char::isISOControl)) throw StreamFailure()

        val request = try {
            runBlocking {
                val track = catalog.find(key) ?: throw StreamFailure()
                val profile = profiles().singleOrNull { it.source == key.source } ?: throw StreamFailure()
                val url = profile.endpoint(route == PlaybackRoute.RELAY).newBuilder().apply {
                    key.value.split('/').forEach { addPathSegment(it) }
                }.build()
                if (openedAddress != address) {
                    openedAddress = address
                    total = track.sizeBytes
                    version = track.etag?.takeIf { strongTag.matches(it) }
                }
                Request.Builder().url(url).header("Accept-Encoding", "identity")
                    .header("Range", "bytes=${dataSpec.position}-").apply {
                        version?.let { header("If-Match", it) }
                        if (profile.username.isNotEmpty()) header("Authorization",
                            Credentials.basic(profile.username, profile.password, Charsets.UTF_8))
                    }.build()
            }
        } catch (_: Exception) {
            throw StreamFailure()
        }
        val result = network { client.newCall(request).execute() }
        try {
            val offset = dataSpec.position
            val length = result.body?.contentLength()?.takeIf { it >= 0 }
            val actual = result.header("ETag")
            // WAV and other extractors can probe exactly one byte past the
            // last byte. HTTP reports 416, while DataSource expects empty input.
            if (result.code == 416 && offset > 0 && (total == null || total == offset) &&
                result.header("Content-Range") == "bytes */$offset") {
                result.close()
                remaining = 0
                uri = address
                transferStarted(dataSpec)
                return 0
            }
            if (result.code !in listOf(200, 206)) {
                throw StreamFailure(result.code in listOf(408, 429, 500, 502, 503, 504))
            }
            if (result.header("Content-Encoding")?.equals("identity", true) == false ||
                (version != null && actual != null && version != actual)) throw StreamFailure()
            if (version == null) version = actual?.takeIf { strongTag.matches(it) }

            // A 200 response to a nonzero Range would feed the start of the song
            // into the middle of the decoder. Reject it instead of silently rewinding.
            val size = if (result.code == 206) {
                val values = range.matchEntire(result.header("Content-Range").orEmpty())
                    ?.groupValues ?: throw StreamFailure()
                val size = values[3].toLongOrNull() ?: throw StreamFailure()
                if (values[1].toLongOrNull() != offset || size <= offset ||
                    values[2].toLongOrNull() != size - 1 ||
                    (length != null && length != size - offset)) throw StreamFailure()
                size
            } else {
                if (offset != 0L) throw StreamFailure()
                length ?: total
            }
            if (total != null && size != total) throw StreamFailure()
            total = size
            val available = size?.minus(offset)
            remaining = if (dataSpec.length == C.LENGTH_UNSET.toLong())
                available ?: C.LENGTH_UNSET.toLong()
            else minOf(dataSpec.length, available ?: Long.MAX_VALUE)
            input = result.body?.byteStream() ?: throw StreamFailure()
            response = result
            uri = address
        } catch (e: Exception) {
            result.close()
            throw e
        }
        transferStarted(dataSpec)
        return remaining
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (remaining == 0L) return C.RESULT_END_OF_INPUT
        val limit = if (remaining < 0) length else minOf(remaining, length.toLong()).toInt()
        val count = network {
            val read = checkNotNull(input).read(buffer, offset, limit)
            if (read < 0 && remaining > 0) throw EOFException()
            read
        }
        if (count > 0) {
            if (remaining > 0) remaining -= count
            bytesTransferred(count)
        }
        return count
    }

    // Avoid propagating request URLs or challenge details to logs and media sessions.
    private inline fun <T> network(block: () -> T): T = try {
        block()
    } catch (_: SSLPeerUnverifiedException) {
        throw StreamFailure()
    } catch (_: SSLHandshakeException) {
        throw StreamFailure()
    } catch (_: IOException) {
        throw StreamFailure(retry = true)
    }

    override fun close() {
        response?.close()
        response = null
        input = null
        if (uri != null) {
            uri = null
            transferEnded()
        }
    }

    companion object {
        private val range = Regex("bytes ([0-9]+)-([0-9]+)/([0-9]+)", RegexOption.IGNORE_CASE)
        private val strongTag = Regex("\"[!#-~]*\"")
        private val sharedClient by lazy { streamingClient(OkHttpClient()) }

        fun streamingClient(base: OkHttpClient): OkHttpClient = base.newBuilder()
            .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
            .connectTimeout(8, TimeUnit.SECONDS).readTimeout(10, TimeUnit.SECONDS)
            .callTimeout(0, TimeUnit.SECONDS).build()
    }
}
