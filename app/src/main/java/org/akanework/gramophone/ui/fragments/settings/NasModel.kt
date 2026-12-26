// SPDX-License-Identifier: GPL-3.0-or-later
package org.akanework.gramophone.ui.fragments.settings

import android.app.Application
import android.os.Build
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.akanework.gramophone.R
import org.akanework.gramophone.logic.library.DavBrowser
import org.akanework.gramophone.logic.library.DavEntry
import org.akanework.gramophone.logic.library.DavError
import org.akanework.gramophone.logic.library.DavProfile
import org.akanework.gramophone.logic.library.DavProfileStore
import org.akanework.gramophone.logic.library.WebDavClient
import java.io.InterruptedIOException
import java.util.UUID
import javax.net.ssl.SSLException

internal class DavDraft(val original: DavProfile?) {
    var name by mutableStateOf(original?.name.orEmpty())
    var lan by mutableStateOf(original?.lan.orEmpty())
    var relay by mutableStateOf(original?.relay.orEmpty())
    var user by mutableStateOf(original?.username.orEmpty())
    var password by mutableStateOf("")

    // Never reuse saved credentials for a different host, folder or account.
    private val retained: String
        get() = original?.takeIf {
            it.lan == lan.trim() && it.relay == relay.trim() && it.username == user.trim()
        }?.password.orEmpty()
    val validAccount get() = ':' !in user && user.isBlank() == (password.isEmpty() && retained.isEmpty())

    fun profile(): DavProfile {
        return DavProfile(original?.id ?: UUID.randomUUID(), name.trim(), lan.trim(), relay.trim(),
            user.trim(), password.ifEmpty { retained })
    }
}

internal class DavListing(
    val profile: DavProfile, val external: Boolean, val path: List<String>, val entries: List<DavEntry>
)

internal class NasModel(
    app: Application, private val store: DavProfileStore?, browser: Lazy<DavBrowser>
) : AndroidViewModel(app) {
    constructor(app: Application) : this(app,
        if (Build.VERSION.SDK_INT >= 23) DavProfileStore(app) else null, lazy { WebDavClient() })

    private val client by browser
    var profiles by mutableStateOf(emptyList<DavProfile>())
        private set
    var draft by mutableStateOf<DavDraft?>(null)
        private set
    var listing by mutableStateOf<DavListing?>(null)
        private set
    var busy by mutableStateOf(false)
        private set
    var error by mutableStateOf<Int?>(null)
    private var request: Job? = null
    var pendingLan: DavProfile? = null
    private val parents = ArrayDeque<DavListing>()
    val canSave get() = store != null

    init {
        if (Build.VERSION.SDK_INT >= 23) persist { checkNotNull(store).load() }
    }

    fun edit(profile: DavProfile?) {
        error = null
        draft = DavDraft(profile)
    }

    fun validate(): DavProfile? {
        val form = draft ?: return null
        error = when {
            form.name.isBlank() -> R.string.nas_missing_name
            form.lan.isBlank() && form.relay.isBlank() -> R.string.nas_bad_url
            !form.validAccount -> R.string.nas_bad_account
            else -> null
        }
        if (error != null) return null
        return try {
            form.profile()
        } catch (_: IllegalArgumentException) {
            error = R.string.nas_bad_url
            null
        }
    }

    fun save() {
        if (Build.VERSION.SDK_INT < 23) return
        val profile = validate() ?: return
        persist { checkNotNull(store).update(profile.id, profile) }
    }

    fun remove() {
        if (Build.VERSION.SDK_INT < 23) return
        val profile = draft?.original ?: return
        persist { checkNotNull(store).update(profile.id, null) }
    }

    private fun persist(action: suspend () -> List<DavProfile>) {
        if (busy) return
        busy = true
        error = null
        viewModelScope.launch {
            try {
                profiles = action()
                draft = null
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                error = R.string.nas_storage_error
            } finally {
                busy = false
            }
        }
    }

    fun browse(profile: DavProfile, external: Boolean, path: List<String> = emptyList()) {
        if (busy) return
        busy = true
        error = null
        request = viewModelScope.launch {
            try {
                val entries = withContext(Dispatchers.IO) { client.list(profile, external, path) }
                listing?.let { if (path.size > it.path.size) parents.addLast(it) }
                listing = DavListing(profile, external, path, entries)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = when (e) {
                    is SSLException -> R.string.nas_tls_error
                    is InterruptedIOException -> R.string.nas_timeout
                    is DavError -> when (e.code) {
                        401, 403 -> R.string.nas_auth_error
                        404 -> R.string.nas_not_found
                        in 300..399 -> R.string.nas_redirect
                        -1 -> R.string.nas_too_large
                        else -> R.string.nas_invalid_reply
                    }
                    else -> R.string.nas_connect_error
                }
            } finally {
                busy = false
                request = null
            }
        }
    }

    fun back(): Boolean {
        error = null
        val current = listing
        when {
            busy -> request?.cancel()
            current != null -> listing = parents.removeLastOrNull()
            draft != null -> draft = null
            else -> return false
        }
        return true
    }
}
