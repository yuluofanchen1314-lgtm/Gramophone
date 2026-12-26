// SPDX-License-Identifier: GPL-3.0-or-later
package org.akanework.gramophone.ui.fragments.settings

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.text.format.Formatter
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.flow.first
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.InsertDriveFile
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import org.akanework.gramophone.R
import org.akanework.gramophone.logic.library.DavProfile
import org.akanework.gramophone.ui.BaseComposeActivity
import org.akanework.gramophone.ui.GramophoneTheme

class NasSettingsActivity : BaseComposeActivity() {
    internal val model by viewModels<NasModel>()
    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val profile = model.pendingLan
        model.pendingLan = null
        if (!granted) model.error = R.string.nas_permission
        else if (profile != null) {
            if (model.pendingScan) model.scan(profile, false) else model.browse(profile, false)
        }
        model.pendingScan = false
    }

    private fun connect(profile: DavProfile, external: Boolean, scan: Boolean = false) {
        if (!external && Build.VERSION.SDK_INT >= 37 &&
            checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) != PackageManager.PERMISSION_GRANTED) {
            model.pendingLan = profile
            model.pendingScan = scan
            permission.launch(Manifest.permission.ACCESS_LOCAL_NETWORK)
        } else if (scan) model.scan(profile, external) else model.browse(profile, external)
    }

    private fun back() {
        if (intent.hasExtra(EXTRA_QUERY) || !model.back()) finish()
    }

    @OptIn(ExperimentalMaterial3Api::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            GramophoneTheme {
                BackHandler { back() }
                LaunchedEffect(Unit) {
                    if (model.query == null) intent.getStringExtra(EXTRA_QUERY)?.let {
                        snapshotFlow { model.busy }.first { loading -> !loading }
                        if (model.error == null) model.search(null, it)
                    }
                }
                val query = model.query
                val listing = model.listing
                val draft = model.draft
                Scaffold(topBar = {
                    TopAppBar(title = {
                        Text(listing?.profile?.name ?: stringResource(when {
                            query != null -> R.string.nas_index
                            draft == null -> R.string.nas_title
                            draft.original == null -> R.string.nas_add
                            else -> R.string.nas_edit
                        }), maxLines = 1)
                    }, navigationIcon = {
                        IconButton(onClick = ::back) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back))
                        }
                    }, actions = {
                        if (query == null && draft == null && listing == null && model.stats.isNotEmpty()) {
                            IconButton(enabled = !model.busy, onClick = { model.search(null, "") }) {
                                Icon(Icons.Default.Search, stringResource(R.string.nas_all_search))
                            }
                        }
                        if (listing != null) IconButton(enabled = !model.busy, onClick = {
                            model.browse(listing.profile, listing.external, listing.path)
                        }) { Icon(Icons.Default.Refresh, stringResource(R.string.nas_reload)) }
                    })
                }) { insets ->
                    Column(Modifier.fillMaxSize().padding(insets).imePadding()) {
                        if (model.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                        model.progress?.let {
                            Row(Modifier.fillMaxWidth().padding(horizontal = 18.dp),
                                verticalAlignment = Alignment.CenterVertically) {
                                Text(stringResource(R.string.nas_progress, it.folders, it.songs, it.pending),
                                    Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                                TextButton(onClick = { model.back() }) { Text(stringResource(android.R.string.cancel)) }
                            }
                        }
                        model.error?.let {
                            Text(stringResource(it), Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
                                color = MaterialTheme.colorScheme.error)
                        }
                        when {
                            query != null -> IndexedSongs(query)
                            listing != null -> Browser(listing)
                            draft != null -> Editor(draft)
                            else -> Connections()
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun Connections() {
        LazyColumn(contentPadding = PaddingValues(18.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            item {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.Dns, null, tint = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.width(12.dp))
                    Text(stringResource(R.string.nas_help), style = MaterialTheme.typography.bodyMedium)
                }
            }
            items(model.profiles, key = { it.id.toString() }) { profile ->
                FilledTonalCard(profile)
            }
            item {
                Button(onClick = { model.edit(null) }, enabled = !model.busy, modifier = Modifier.fillMaxWidth()) {
                    Icon(Icons.Default.Add, null)
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.nas_add))
                }
            }
        }
    }

    @Composable
    private fun FilledTonalCard(profile: DavProfile) {
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(profile.name, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                    IconButton(onClick = { model.edit(profile) }, enabled = !model.busy) {
                        Icon(Icons.Default.Edit, stringResource(R.string.nas_edit))
                    }
                }
                val info = model.stats[profile.source]
                Text(if (info == null) stringResource(R.string.nas_unscanned)
                    else stringResource(R.string.nas_last_scan, info.songs,
                        DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(info.scannedAt))),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                for (external in listOf(false, true)) {
                    val address = if (external) profile.relay else profile.lan
                    if (address.isBlank()) continue
                    ListItem(headlineContent = { Text(stringResource(if (external) R.string.nas_relay else R.string.nas_lan)) },
                        supportingContent = { Text(address) },
                        leadingContent = { Icon(if (external) Icons.Default.Cloud else Icons.Default.Wifi, null) },
                        trailingContent = { Icon(Icons.Default.ChevronRight, null) },
                        colors = ListItemDefaults.colors(containerColor = androidx.compose.ui.graphics.Color.Transparent),
                        modifier = Modifier.clickable(enabled = !model.busy) { connect(profile, external) })
                }
                var choosing by remember { mutableStateOf(false) }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedButton(onClick = { model.search(profile.source, "") },
                        enabled = !model.busy && info != null, modifier = Modifier.weight(1f)) {
                        Text(stringResource(R.string.nas_index))
                    }
                    Button(onClick = { choosing = true }, enabled = !model.busy, modifier = Modifier.weight(1f)) {
                        Text(stringResource(R.string.nas_scan))
                    }
                }
                if (choosing) AlertDialog(onDismissRequest = { choosing = false },
                    title = { Text(stringResource(R.string.nas_scan)) },
                    text = {
                        Column {
                            Text(stringResource(R.string.nas_scan_help))
                            for (relay in listOf(false, true)) {
                                val url = if (relay) profile.relay else profile.lan
                                if (url.isBlank()) continue
                                TextButton(onClick = { choosing = false; connect(profile, relay, scan = true) }) {
                                    Text(stringResource(if (relay) R.string.nas_scan_relay else R.string.nas_scan_lan))
                                }
                            }
                        }
                    },
                    confirmButton = {
                        TextButton(onClick = { choosing = false }) { Text(stringResource(android.R.string.cancel)) }
                    })
            }
        }
    }

    @Composable
    private fun IndexedSongs(query: NasQuery) {
        val names = remember(model.profiles) { model.profiles.associate { it.source to it.name } }
        val results = query.matches
        val title = names[query.source] ?: stringResource(R.string.nas_all)
        OutlinedTextField(query.text, { model.search(query.source, it) },
            Modifier.fillMaxWidth().padding(horizontal = 16.dp), singleLine = true,
            label = { Text(stringResource(R.string.nas_search_hint)) },
            leadingIcon = { Icon(Icons.Default.Search, null) },
            trailingIcon = {
                if (query.text.isNotEmpty()) IconButton(onClick = { model.search(query.source, "") }) {
                    Icon(Icons.Default.Clear, stringResource(R.string.nas_clear))
                }
            })
        if (results == null) {
            if (model.error == null) LinearProgressIndicator(Modifier.fillMaxWidth().padding(16.dp))
            return
        }
        Text(stringResource(R.string.nas_hits, title, results.total), Modifier.padding(16.dp),
            style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
        if (results.total == 0) Text(stringResource(R.string.nas_none), Modifier.padding(horizontal = 16.dp))
        key(query.text) {
            LazyColumn {
                items(results.tracks, key = { it.key.mediaId }) { row ->
                    ListItem(
                        headlineContent = { Text(row.title.orEmpty()) },
                        overlineContent = {
                            Text(listOfNotNull(names[row.key.source], row.artist, row.album).joinToString("  ·  "))
                        },
                        supportingContent = { Text(row.key.value, style = MaterialTheme.typography.bodySmall) },
                        trailingContent = {
                            Column(horizontalAlignment = Alignment.End) {
                                Text(row.key.value.substringAfterLast('.').uppercase(),
                                    color = MaterialTheme.colorScheme.primary)
                                row.sizeBytes?.let { Text(Formatter.formatFileSize(LocalContext.current, it)) }
                            }
                        })
                }
            }
        }
    }

    companion object {
        const val EXTRA_QUERY = "nas.search"
    }

    @Composable
    private fun Editor(form: DavDraft) {
        var deleting by remember { mutableStateOf(false) }
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(stringResource(R.string.nas_instructions), style = MaterialTheme.typography.bodyMedium)
            Field(form.name, R.string.nas_name) { form.name = it }
            Field(form.lan, R.string.nas_lan_url, KeyboardType.Uri) { form.lan = it }
            Field(form.relay, R.string.nas_relay_url, KeyboardType.Uri) { form.relay = it }
            Field(form.user, R.string.nas_user) { form.user = it }
            Field(form.password, R.string.nas_password, KeyboardType.Password) { form.password = it }
            Text(stringResource(if (form.original?.password.isNullOrEmpty()) R.string.nas_auth_help
                else R.string.nas_keep_password), style = MaterialTheme.typography.bodySmall)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (external in listOf(false, true)) {
                    val address = if (external) form.relay else form.lan
                    OutlinedButton(onClick = { model.validate()?.let { connect(it, external) } },
                        enabled = !model.busy && address.isNotBlank(), modifier = Modifier.weight(1f)) {
                        Text(stringResource(if (external) R.string.nas_test_relay else R.string.nas_test_lan))
                    }
                }
            }
            if (model.canSave) {
                Button(onClick = model::save, enabled = !model.busy, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.nas_save))
                }
            } else Text(stringResource(R.string.nas_session_only))
            if (form.original != null) TextButton(onClick = { deleting = true }, enabled = !model.busy) {
                Text(stringResource(R.string.nas_remove), color = MaterialTheme.colorScheme.error)
            }
        }
        if (deleting) AlertDialog(onDismissRequest = { deleting = false },
            title = { Text(stringResource(R.string.nas_remove)) },
            text = { Text(stringResource(R.string.nas_remove_help)) },
            confirmButton = {
                TextButton(onClick = { deleting = false; model.remove() }) { Text(stringResource(R.string.nas_remove)) }
            }, dismissButton = {
                TextButton(onClick = { deleting = false }) { Text(stringResource(android.R.string.cancel)) }
            })
    }

    @Composable
    private fun Field(value: String, label: Int, type: KeyboardType = KeyboardType.Text, change: (String) -> Unit) {
        OutlinedTextField(value, change, Modifier.fillMaxWidth(), singleLine = true, enabled = !model.busy,
            label = { Text(stringResource(label)) },
            keyboardOptions = KeyboardOptions(keyboardType = type),
            visualTransformation = if (type == KeyboardType.Password) PasswordVisualTransformation()
                else VisualTransformation.None)
    }

    @Composable
    private fun Browser(list: DavListing) {
        val route = stringResource(if (list.external) R.string.nas_relay else R.string.nas_lan)
        Text("$route  ·  /" + list.path.joinToString("/"), Modifier.padding(16.dp),
            color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.titleSmall)
        if (list.entries.isEmpty()) Text(stringResource(R.string.nas_empty), Modifier.padding(16.dp))
        key(list.path) {
            LazyColumn {
                items(list.entries, key = { it.name }) { entry ->
                    ListItem(headlineContent = { Text(entry.name) },
                        leadingContent = { Icon(if (entry.directory) Icons.Default.Folder else Icons.AutoMirrored.Filled.InsertDriveFile,
                            null, tint = if (entry.directory) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.onSurfaceVariant) },
                        trailingContent = {
                            if (entry.directory) Icon(Icons.Default.ChevronRight, null)
                            else entry.bytes?.let { Text(Formatter.formatFileSize(LocalContext.current, it)) }
                        },
                        modifier = if (!entry.directory) Modifier else Modifier.clickable(enabled = !model.busy) {
                            model.browse(list.profile, list.external, list.path + entry.name)
                        })
                }
            }
        }
    }
}
