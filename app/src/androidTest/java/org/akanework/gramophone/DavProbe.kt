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
import org.akanework.gramophone.logic.library.MusicCatalog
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
    private val catalog = MusicCatalog(app, "$alias.db")
    @Volatile private var offline = false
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
                if (nested && offline) throw java.io.IOException("Simulated outage")
                val child = if (nested) "许嵩-半城烟沙.flac" else "Album/"
                val kind = if (nested) "" else "<d:collection/>"
                fun extra(name: String) = """<d:response><d:href>$path$name</d:href>
                    <d:propstat><d:prop><d:resourcetype/><d:getcontentlength>${NasStreamProbe.SIZE}</d:getcontentlength></d:prop>
                    <d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>"""
                val xml = """<d:multistatus xmlns:d="DAV:">
                    <d:response><d:href>$path</d:href><d:propstat><d:prop>
                    <d:resourcetype><d:collection/></d:resourcetype></d:prop>
                    <d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>
                    <d:response><d:href>$path$child</d:href><d:propstat><d:prop>
                    <d:resourcetype>$kind</d:resourcetype></d:prop>
                    <d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>
                    ${if (nested) extra("许嵩-雅俗共赏.wav") + extra("封面.jpg") + extra("半城烟沙.lrc") else ""}
                    </d:multistatus>"""
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(207)
                    .message("Multi-Status").body(xml.toResponseBody()).build()
            }.build())
        }, catalog)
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
        await("WebDAV folder") { !model.busy && model.listing?.entries?.size == 4 }
        ui {
            check(model.back() && model.listing?.path?.isEmpty() == true)
            check(model.back() && model.listing == null)
            model.scan(model.profiles.single(), true)
        }
        await("recursive NAS index") { !model.busy && model.query?.matches?.total == 2 }
        ui { model.search(stored.source, "许嵩") }
        await("NAS artist search") { model.query?.matches?.total == 2 }
        Thread.sleep(500)
        capture("index")
        lateinit var song: org.akanework.gramophone.logic.library.CatalogTrack
        ui { song = model.query!!.matches!!.tracks.single { it.key.value.endsWith(".wav") } }
        NasStreamProbe.verify(screen, song, catalog, DavProfileStore(app, alias), secret, ui, await, capture)
        ui { model.search(null, "半城") }
        await("NAS title search") { model.query?.matches?.tracks?.singleOrNull()?.title == "半城烟沙" }
        offline = true
        ui {
            check(model.back())
            model.scan(model.profiles.single(), true)
        }
        await("incomplete scan rejected") { !model.busy && model.error != null }
        runBlocking {
            MusicCatalog(app, "$alias.db").use {
                check(it.nasStats(stored.source)?.songs == 2)
                check(it.searchNas(setOf(stored.source), "album flac", true).total == 1)
            }
        }
        ui {
            model.edit(model.profiles.single())
            model.remove()
        }
        await("NAS removal") { !model.busy && model.profiles.isEmpty() }
        check(runBlocking { DavProfileStore(app, alias).load().isEmpty() })
        check(runBlocking { catalog.nasStats(stored.source) == null })
    }

    fun dispose() {
        catalog.close()
        android.database.sqlite.SQLiteDatabase.deleteDatabase(File(app.noBackupFilesDir, "$alias.db"))
        android.util.AtomicFile(file).delete()
        KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(alias)
    }
}
