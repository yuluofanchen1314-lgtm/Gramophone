// SPDX-License-Identifier: GPL-3.0-or-later
package org.akanework.gramophone.logic.library

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.w3c.dom.Element
import org.xml.sax.InputSource
import java.io.IOException
import java.io.StringReader
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.coroutines.resumeWithException

/** The two endpoints name the same root and share a read-only account. */
internal class DavProfile(
    val id: UUID, val name: String, val lan: String, val relay: String,
    val username: String, val password: String
) {
    val source = MusicSource.Nas(id)

    init {
        require(name.isNotBlank() && (lan.isNotBlank() || relay.isNotBlank()))
        require(username.isEmpty() == password.isEmpty() && ':' !in username)
        if (lan.isNotBlank()) endpoint(false)
        if (relay.isNotBlank()) endpoint(true)
    }

    fun endpoint(external: Boolean): HttpUrl {
        val raw = if (external) relay else lan
        require(raw.startsWith("https://", true) && '\\' !in raw &&
            '@' !in raw.substringAfter("://").substringBefore('/') && raw.none { it.isISOControl() })
        val url = requireNotNull(raw.toHttpUrlOrNull())
        require(url.isHttps && url.username.isEmpty() && url.password.isEmpty() &&
            url.query == null && url.fragment == null)
        require(url.pathSegments.none { '/' in it || '\\' in it || it.any(Char::isISOControl) })
        return if (url.encodedPath.endsWith('/')) url else url.newBuilder().addPathSegment("").build()
    }
}

internal data class DavEntry(val name: String, val directory: Boolean, val bytes: Long?, val etag: String? = null)
internal class DavError(val code: Int) : IOException()

internal fun interface DavBrowser {
    suspend fun list(profile: DavProfile, external: Boolean, path: List<String>): List<DavEntry>
}

internal class WebDavClient(http: OkHttpClient = OkHttpClient()) : DavBrowser {
    // A redirect must never forward a password to a different path or server.
    private val client = http.newBuilder().followRedirects(false).followSslRedirects(false)
        .connectTimeout(8, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS)
        .callTimeout(25, TimeUnit.SECONDS).build()

    override suspend fun list(profile: DavProfile, external: Boolean, path: List<String>) =
        withContext(Dispatchers.IO) {
            val url = profile.endpoint(external).newBuilder().apply {
                for (part in path) {
                    require(validName(part))
                    addPathSegment(part)
                }
                if (path.isNotEmpty()) addPathSegment("")
            }.build()
            val request = Request.Builder().url(url).header("Depth", "1")
                .method("PROPFIND", query.toRequestBody("application/xml; charset=utf-8".toMediaType()))
            if (profile.username.isNotEmpty()) {
                request.header("Authorization", Credentials.basic(profile.username, profile.password, Charsets.UTF_8))
            }
            parse(url, fetch(request.build()))
        }

    private suspend fun fetch(request: Request) = suspendCancellableCoroutine<String> { continuation ->
        val call = client.newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = continuation.resumeWithException(e)
            override fun onResponse(call: Call, response: Response) {
                val result = runCatching {
                    response.use {
                        if (it.code != 207) throw DavError(it.code)
                        val source = it.body?.source() ?: throw DavError(0)
                        if (source.request(MAX_BYTES + 1)) throw DavError(-1)
                        source.readUtf8()
                    }
                }
                continuation.resumeWith(result)
            }
        })
    }

    private fun Element.children(tag: String): List<Element> = buildList {
        var node = firstChild
        while (node != null) {
            if (node is Element && node.namespaceURI == "DAV:" && node.localName == tag) add(node)
            node = node.nextSibling
        }
    }

    private fun parse(url: HttpUrl, xml: String): List<DavEntry> {
        // Parse UTF-8 text only. No DTDs, entity declarations or external resources.
        if (xml.contains("<!DOCTYPE", true) || xml.contains("<!ENTITY", true) ||
            '\u0000' in xml || '\uFFFD' in xml) throw DavError(0)
        val root = try {
            val parser = DocumentBuilderFactory.newInstance().apply {
                isNamespaceAware = true
                isExpandEntityReferences = false
            }.newDocumentBuilder()
            parser.setEntityResolver { _, _ -> throw DavError(0) }
            parser.parse(InputSource(StringReader(xml.removePrefix("\uFEFF")))).documentElement
        } catch (_: Exception) {
            throw DavError(0)
        }
        if (root.localName != "multistatus" || root.namespaceURI != "DAV:") throw DavError(0)
        val parent = url.pathSegments.dropLast(1)
        val entries = linkedMapOf<String, DavEntry>()
        var self = false
        for (response in root.children("response")) {
            val href = response.children("href").singleOrNull()?.textContent?.trim() ?: throw DavError(0)
            if (href.isBlank() || '\\' in href) throw DavError(0)
            val target = url.resolve(href) ?: throw DavError(0)
            if (!target.isHttps || target.host != url.host || target.port != url.port ||
                target.username.isNotEmpty() || target.password.isNotEmpty() ||
                target.query != null || target.fragment != null) throw DavError(0)
            val segments = target.pathSegments.let { if (it.last().isEmpty()) it.dropLast(1) else it }
            if (segments.take(parent.size) != parent || segments.size > parent.size + 1) throw DavError(0)
            val properties = response.children("propstat").filter {
                val status = it.children("status").firstOrNull()?.textContent.orEmpty()
                ok.containsMatchIn(status)
            }.flatMap { it.children("prop") }
            val type = properties.firstNotNullOfOrNull { it.children("resourcetype").firstOrNull() }
                ?: throw DavError(0)
            val folder = type.children("collection").isNotEmpty()
            if (segments == parent) {
                if (!folder) throw DavError(0)
                self = true
                continue
            }
            val name = segments.last()
            if (!validName(name) || entries.containsKey(name)) throw DavError(0)
            val size = properties.firstNotNullOfOrNull {
                it.children("getcontentlength").firstOrNull()?.textContent?.trim()?.toLongOrNull()
            }?.takeIf { it >= 0 }
            val etag = properties.firstNotNullOfOrNull {
                it.children("getetag").firstOrNull()?.textContent?.trim()
            }
            entries[name] = DavEntry(name, folder, size, etag)
        }
        if (!self) throw DavError(0)
        return entries.values.sortedWith(compareByDescending<DavEntry> { it.directory }
            .thenBy(String.CASE_INSENSITIVE_ORDER) { it.name })
    }

    private fun validName(value: String) = value.isNotEmpty() && value != "." && value != ".." &&
        '/' !in value && '\\' !in value && value.none(Char::isISOControl)

    companion object {
        private const val MAX_BYTES = 4L * 1024 * 1024
        private val ok = Regex("""^\s*HTTP/\S+\s+2\d\d(?:\s|$)""")
        private const val query = """<?xml version="1.0" encoding="utf-8"?>
            <d:propfind xmlns:d="DAV:"><d:prop><d:resourcetype/><d:getcontentlength/><d:getetag/></d:prop></d:propfind>"""
    }
}
