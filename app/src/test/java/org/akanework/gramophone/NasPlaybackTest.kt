// SPDX-License-Identifier: GPL-3.0-or-later
package org.akanework.gramophone

import android.app.Application
import androidx.media3.common.C
import androidx.media3.datasource.DataSpec
import kotlinx.coroutines.runBlocking
import okhttp3.Credentials
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.akanework.gramophone.logic.library.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.net.InetAddress
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class NasPlaybackTest {
    private val server = MockWebServer()
    private val catalog = MusicCatalog(RuntimeEnvironment.getApplication())
    private lateinit var profile: DavProfile
    private lateinit var source: NasDataSource
    private lateinit var track: CatalogTrack

    @Before fun start() {
        val cert = HeldCertificate.Builder().addSubjectAlternativeName("127.0.0.1").build()
        val tls = HandshakeCertificates.Builder().heldCertificate(cert).build()
        server.useHttps(tls.sslSocketFactory(), false)
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        val trust = HandshakeCertificates.Builder().addTrustedCertificate(cert.certificate).build()
        val http = OkHttpClient.Builder().sslSocketFactory(trust.sslSocketFactory(), trust.trustManager).build()
        val root = server.url("/").newBuilder().host("127.0.0.1").build()
        profile = DavProfile(UUID.randomUUID(), "Shelf", "${root}lan/", "${root}relay/",
            "reader", "temporary")
        track = CatalogTrack(profile.source.key("音乐/A #1%?.wav"), "A", sizeBytes = 10, etag = "\"v1\"")
        runBlocking { catalog.applyScan(profile.source, LibraryScan.Complete(listOf(track))) }
        source = NasDataSource(catalog, { listOf(profile) }, NasDataSource.streamingClient(http))
    }

    @After fun stop() {
        source.close()
        catalog.close()
        server.shutdown()
    }

    private fun spec(position: Long = 0, route: PlaybackRoute = PlaybackRoute.LAN) =
        DataSpec.Builder().setUri(route.uriFor(track.key)).setPosition(position).build()

    private fun reply(range: String = "bytes 4-9/10") = MockResponse().setResponseCode(206)
        .setHeader("Content-Range", range).setBody("456789")

    @Test fun seekReadsExactRangeAndKeepsSecretsOutOfQueue() {
        val item = track.playable(PlaybackRoute.RELAY)
        val uri = item.localConfiguration!!.uri
        assertEquals(track.key.mediaId, item.mediaId)
        assertEquals(spec(4, PlaybackRoute.RELAY).uri, uri)
        assertFalse(uri.toString().contains(profile.password))
        assertFalse(uri.toString().contains("127.0.0.1"))
        server.enqueue(reply())
        assertEquals(6L, source.open(spec(4, PlaybackRoute.RELAY)))
        val bytes = ByteArray(6)
        var n = 0
        while (n < 6) {
            val count = source.read(bytes, n, 6 - n)
            assertTrue(count > 0)
            n += count
        }
        assertEquals("456789", String(bytes))
        assertEquals(C.RESULT_END_OF_INPUT, source.read(bytes, 0, 1))
        assertEquals(0, source.read(bytes, 0, 0))
        val request = server.takeRequest()
        assertEquals("GET", request.method)
        assertEquals("/relay/%E9%9F%B3%E4%B9%90/A%20%231%25%3F.wav", request.path)
        assertEquals("bytes=4-", request.getHeader("Range"))
        assertEquals("identity", request.getHeader("Accept-Encoding"))
        assertEquals(Credentials.basic(profile.username, profile.password), request.getHeader("Authorization"))
    }

    @Test fun truncatedBodyCanReopenAtConsumedByteWithoutDuplicatingPrefix() {
        server.enqueue(MockResponse().setBody("0123456789")
            .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY))
        assertEquals(10L, source.open(spec()))
        val data = ByteArray(10)
        var position = 0
        val failure = assertThrows(StreamFailure::class.java) {
            while (position < 10) {
                val n = source.read(data, position, 10 - position)
                check(n > 0)
                position += n
            }
        }
        assertTrue(failure.retry && position in 1..9)
        source.close()
        assertNull(source.uri)
        server.enqueue(MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes $position-9/10")
            .setBody("0123456789".drop(position)))
        source.open(spec(position.toLong()))
        assertEquals("\"v1\"", server.takeRequest().getHeader("If-Match"))
        assertEquals("bytes=$position-", server.takeRequest().getHeader("Range"))
        while (position < 10) {
            val n = source.read(data, position, 10 - position)
            check(n > 0)
            position += n
        }
        assertEquals("0123456789", String(data))
    }

    @Test fun ignoredRangeInvalidLengthAndChangedFileAreTerminal() {
        for (reply in listOf(MockResponse().setBody("0123456789"), reply("bytes 3-9/10"),
            reply("bytes 4-8/10"), reply().setBody("short"), reply("bytes 4-10/11").setBody("4567890"))) {
            server.enqueue(reply)
            assertFalse(assertThrows(StreamFailure::class.java) { source.open(spec(4)) }.retry)
            source.close()
        }
        server.enqueue(MockResponse().setBody("0123456789").setHeader("ETag", "\"v2\""))
        assertFalse(assertThrows(StreamFailure::class.java) { source.open(spec()) }.retry)
    }

    @Test fun exactEndProbeIsEmptyButBeyondEndFails() {
        repeat(2) { server.enqueue(MockResponse().setResponseCode(416)
            .setHeader("Content-Range", "bytes */10")) }
        assertEquals(0L, source.open(spec(10)))
        assertEquals(C.RESULT_END_OF_INPUT, source.read(ByteArray(1), 0, 1))
        source.close()
        assertFalse(assertThrows(StreamFailure::class.java) { source.open(spec(11)) }.retry)
    }

    @Test fun neverFollowRedirectOrRetryDeniedRequests() {
        for (status in listOf(302, 401, 403, 404, 412, 416)) {
            server.enqueue(MockResponse().setResponseCode(status).setHeader("Location", "/other"))
            val failure = assertThrows(StreamFailure::class.java) { source.open(spec()) }
            assertFalse(failure.retry)
            assertNull(failure.cause)
            source.close()
        }
        assertEquals(6, server.requestCount)
    }

    @Test fun temporaryOutageHasBoundedBackoff() {
        server.enqueue(MockResponse().setResponseCode(503))
        val failure = assertThrows(StreamFailure::class.java) { source.open(spec()) }
        assertTrue(failure.retry)
        val policy = NasRetryPolicy()
        assertEquals(listOf(500L, 1000L, 2000L, 4000L, C.TIME_UNSET),
            (1..5).map { policy.delayMs(failure, it) })
        assertEquals(C.TIME_UNSET, policy.delayMs(StreamFailure(), 1))
    }

    @Test fun removedOrUnindexedTrackCannotUseAccount() {
        runBlocking { catalog.forgetNas(profile.source) }
        assertFalse(assertThrows(StreamFailure::class.java) { source.open(spec()) }.retry)
        assertEquals(0, server.requestCount)
    }
}
