// SPDX-License-Identifier: GPL-3.0-or-later
package org.akanework.gramophone

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import okhttp3.Credentials
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.akanework.gramophone.logic.library.DavEntry
import org.akanework.gramophone.logic.library.NasScanner
import org.akanework.gramophone.logic.library.ScanProgress
import org.akanework.gramophone.logic.library.DavError
import org.akanework.gramophone.logic.library.DavProfile
import org.akanework.gramophone.logic.library.WebDavClient
import org.akanework.gramophone.ui.fragments.settings.DavDraft
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException

class WebDavClientTest {
    private val server = MockWebServer()
    private lateinit var client: WebDavClient
    private lateinit var profile: DavProfile

    @Before fun start() {
        val cert = HeldCertificate.Builder().addSubjectAlternativeName("127.0.0.1").build()
        val tls = HandshakeCertificates.Builder().heldCertificate(cert).build()
        server.useHttps(tls.sslSocketFactory(), false)
        server.start(java.net.InetAddress.getByName("127.0.0.1"), 0)
        val trust = HandshakeCertificates.Builder().addTrustedCertificate(cert.certificate).build()
        client = WebDavClient(OkHttpClient.Builder()
            .sslSocketFactory(trust.sslSocketFactory(), trust.trustManager).build())
        profile = DavProfile(UUID.randomUUID(), "Music", url("/music").toString(),
            url("/relay/music/").toString(), "listener", "test-only")
    }

    @After fun stop() = server.shutdown()

    private fun url(path: String) = server.url(path).newBuilder().host("127.0.0.1").build()

    private fun row(href: String, folder: Boolean = true) = """
        <d:response><d:href>$href</d:href>
        <d:propstat><d:prop><d:resourcetype>${if (folder) "<d:collection/>" else ""}</d:resourcetype>
        <d:getcontentlength>123</d:getcontentlength></d:prop>
        <d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>"""

    private fun reply(body: String) {
        server.enqueue(MockResponse().setResponseCode(207)
            .setBody("""<d:multistatus xmlns:d="DAV:">$body</d:multistatus>"""))
    }

    @Test fun scanUsesOnlyDepthOneRequestsOverSelectedRoute() = runBlocking {
        val root = "/relay/music/"
        val child = url(root).newBuilder().addPathSegment("华语 + 1").addPathSegment("").build()
        reply(row(root) + row(child.encodedPath) + row("cover.png", false))
        reply(row(child.encodedPath) + row("Artist%20-%20Title.Flac", false)
            .replace("</d:prop>", "<d:getetag>v9</d:getetag></d:prop>") + row("words.lrc", false))
        val updates = mutableListOf<ScanProgress>()
        val tracks = NasScanner(client).scan(profile, true) { updates.add(it) }.tracks
        assertEquals(ScanProgress(2, 1, 0), updates.last())
        assertEquals("华语 + 1/Artist - Title.Flac", tracks.single().key.value)
        assertEquals("v9", tracks.single().etag)
        assertEquals(2, server.requestCount)
        for (path in listOf(root, child.encodedPath)) {
            val req = server.takeRequest()
            assertEquals(path, req.path)
            assertEquals("PROPFIND", req.method)
            assertEquals("1", req.getHeader("Depth"))
            assertTrue(req.body.readUtf8().contains("getetag"))
        }
    }

    @Test fun authenticatedListAndNestedUnicodePaths() = runBlocking {
        val album = "中文 + #100%"
        val href = url("/music/").newBuilder().addPathSegment(album).addPathSegment("").build()
        reply(row("/music/") + row("b.mp3", false) + row(href.toString()) + row("a.lrc", false))
        val root = client.list(profile, false, emptyList())
        assertEquals(listOf(album, "a.lrc", "b.mp3"), root.map { it.name })
        assertTrue(root.first().directory)
        assertEquals(DavEntry("b.mp3", false, 123L), root.last())
        val request = server.takeRequest()
        assertEquals("PROPFIND", request.method)
        assertEquals("/music/", request.path)
        assertEquals("1", request.getHeader("Depth"))
        assertEquals(Credentials.basic("listener", "test-only"), request.getHeader("Authorization"))
        assertTrue(request.body.readUtf8().contains("resourcetype"))
        reply(row(href.encodedPath) + row("A%20%26%20B.txt", false))
        assertEquals("A & B.txt", client.list(profile, false, listOf(album)).single().name)
        assertEquals(href.encodedPath, server.takeRequest().path)
    }

    @Test fun anonymousRelayAndEmptyDirectory() = runBlocking {
        val public = DavProfile(profile.id, "Test", "", profile.relay, "", "")
        reply(row("/relay/music/"))
        assertTrue(client.list(public, true, emptyList()).isEmpty())
        val request = server.takeRequest()
        assertNull(request.getHeader("Authorization"))
        assertEquals("/relay/music/", request.path)
    }

    @Test fun failuresAndRedirectsAreNotSuccessOrRetries() = runBlocking {
        for (code in listOf(401, 403, 404, 500, 307, 200)) {
            server.enqueue(MockResponse().setResponseCode(code).setHeader("Location", url("/elsewhere/")))
            val failure = runCatching { client.list(profile, false, emptyList()) }.exceptionOrNull()
            assertEquals(code, (failure as DavError).code)
        }
        assertEquals(6, server.requestCount)
    }

    @Test fun rejectForeignOrEscapingEntriesAndFailedProperties() = runBlocking {
        for (body in listOf(row("/music/", false), row("/other/"),
            row("/music/") + row("../sibling/"), row("/music/") + row("https://other.invalid/music/track"),
            row("/music/") + row("/music/one/two/"), row("/music/") + row("escaped%2Fslash"),
            row("/music/").replace("200 OK", "403 Forbidden"))) {
            reply(body)
            assertTrue(runCatching { client.list(profile, false, emptyList()) }.exceptionOrNull() is DavError)
        }
    }

    @Test fun rejectMalformedOrOversizedRepliesAndDeclarations() = runBlocking {
        for (body in listOf("<html/>", "<broken", "<!DOCTYPE dav><dav/>", "x".repeat(4 * 1024 * 1024 + 1))) {
            server.enqueue(MockResponse().setResponseCode(207).setBody(body))
            val error = runCatching { client.list(profile, false, emptyList()) }.exceptionOrNull()
            assertEquals(if (body.length > 1024) -1 else 0, (error as DavError).code)
        }
    }

    @Test fun productionClientDoesNotTrustTestCertificate() = runBlocking {
        reply(row("/music/"))
        val failure = runCatching { WebDavClient().list(profile, false, emptyList()) }.exceptionOrNull()
        assertTrue(failure is SSLException)
        assertEquals(0, server.requestCount)
    }

    @Test fun rejectUnsafeInputBeforeNetwork() = runBlocking {
        for (url in listOf("http://example.org/", "https://u:p@example.org/music/",
            "https://example.org/?token=a", "https://example.org/a#fragment", "https://example.org/a%2Fb")) {
            assertTrue(runCatching { DavProfile(profile.id, "Bad", url, "", "", "") }.isFailure)
        }
        for (segment in listOf("..", ".", "a/b", "", "\\a")) {
            assertTrue(runCatching { client.list(profile, false, listOf(segment)) }.isFailure)
        }
        assertEquals(0, server.requestCount)
    }

    @Test fun changingAddressCannotForwardRetainedPassword() {
        val draft = DavDraft(profile)
        draft.name = "Updated"
        assertEquals(profile.password, draft.profile().password)
        assertEquals(profile.source, draft.profile().source)
        draft.lan = "https://new.invalid/"
        assertTrue(runCatching { draft.profile() }.isFailure)
        draft.password = "replacement"
        assertEquals("replacement", draft.profile().password)
    }

    @Test fun cancellingBrowseStopsWaitingForServer() = runBlocking {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val browse = async(Dispatchers.IO) { client.list(profile, false, emptyList()) }
        assertNotNull(server.takeRequest(5, TimeUnit.SECONDS))
        browse.cancelAndJoin()
        assertTrue(browse.isCancelled)
    }
}
