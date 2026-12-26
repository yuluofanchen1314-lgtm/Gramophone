// SPDX-License-Identifier: GPL-3.0-or-later
package org.akanework.gramophone

import android.app.Application
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.akanework.gramophone.logic.library.DavProfileStore
import org.akanework.gramophone.logic.library.WebDavClient
import org.akanework.gramophone.ui.fragments.settings.NasModel
import org.akanework.gramophone.ui.fragments.settings.NasSettingsActivity
import java.io.File
import java.security.KeyStore
import java.util.UUID

/** No sockets or access to saved profiles. Network protocol tests use a separate JVM TLS server. */
internal class DavProbe(private val app: Application) : ViewModelProvider.Factory {
    private val alias = "dav-test-" + UUID.randomUUID()
    private val file = File(app.noBackupFilesDir, alias)
    private val secret = UUID.randomUUID().toString()
    private lateinit var injected: NasModel

    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        check(modelClass == NasModel::class.java)
        injected = NasModel(app, DavProfileStore(app, alias), lazy {
            WebDavClient(OkHttpClient.Builder().addInterceptor { chain ->
                val request = chain.request()
                val path = request.url.encodedPath
                check(request.method == "PROPFIND" && request.url.host == "relay.invalid")
                check(request.header("Authorization") != null)
                val nested = path == "/Music/Album/"
                check(nested || path == "/Music/")
                val child = if (nested) "Track.flac" else "Album/"
                val kind = if (nested) "" else "<d:collection/>"
                val xml = """<d:multistatus xmlns:d="DAV:">
                    <d:response><d:href>$path</d:href><d:propstat><d:prop>
                    <d:resourcetype><d:collection/></d:resourcetype></d:prop>
                    <d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>
                    <d:response><d:href>$path$child</d:href><d:propstat><d:prop>
                    <d:resourcetype>$kind</d:resourcetype></d:prop>
                    <d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>
                    </d:multistatus>"""
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(207)
                    .message("Multi-Status").body(xml.toResponseBody()).build()
            }.build())
        })
        return modelClass.cast(injected)!!
    }

    fun install(screen: NasSettingsActivity) {
        ViewModelProvider(screen.viewModelStore, this)[NasModel::class.java]
    }

    fun run(screen: NasSettingsActivity, ui: (() -> Unit) -> Unit,
            await: (String, () -> Boolean) -> Unit, capture: (String) -> Unit) {
        val model = injected
        await("NAS settings") { screen.hasWindowFocus() && !model.busy }
        ui {
            check(screen.model === model && model.profiles.isEmpty() && model.error == null)
            model.edit(null)
            val draft = checkNotNull(model.draft)
            check(model.validate() == null)
            draft.name = "Home NAS"
            draft.lan = "https://home.invalid/Music/"
            draft.relay = "https://relay.invalid/Music/"
            draft.user = "listener"
            draft.password = secret
            model.save()
        }
        await("encrypted NAS save") { !model.busy && model.profiles.size == 1 }
        val stored = runBlocking { DavProfileStore(app, alias).load().single() }
        check(stored.password == secret && !file.readText().contains(secret))
        Thread.sleep(550)
        capture("nas")
        ui {
            model.edit(stored)
            val form = checkNotNull(model.draft)
            check(form.password.isEmpty())
            form.name = "NAS"
            model.save()
        }
        await("NAS edit") { !model.busy && model.profiles.single().name == "NAS" }
        ui {
            val edited = model.profiles.single()
            check(edited.id == stored.id && edited.password == secret)
            model.browse(edited, true)
        }
        await("WebDAV root") { !model.busy && model.listing?.entries?.singleOrNull()?.name == "Album" }
        ui { model.browse(stored, true, listOf("Album")) }
        await("WebDAV folder") { !model.busy && model.listing?.entries?.singleOrNull()?.name == "Track.flac" }
        ui {
            check(model.back() && model.listing?.path?.isEmpty() == true)
            check(model.back() && model.listing == null)
            model.edit(model.profiles.single())
            model.remove()
        }
        await("NAS removal") { !model.busy && model.profiles.isEmpty() }
        check(runBlocking { DavProfileStore(app, alias).load().isEmpty() })
    }

    fun dispose() {
        android.util.AtomicFile(file).delete()
        KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(alias)
    }
}
