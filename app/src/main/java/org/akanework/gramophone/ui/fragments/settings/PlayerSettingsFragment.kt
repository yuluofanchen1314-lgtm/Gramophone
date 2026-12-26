/*
 *     Copyright (C) 2024 Akane Foundation
 *
 *     Gramophone is free software: you can redistribute it and/or modify
 *     it under the terms of the GNU General Public License as published by
 *     the Free Software Foundation, either version 3 of the License, or
 *     (at your option) any later version.
 *
 *     Gramophone is distributed in the hope that it will be useful,
 *     but WITHOUT ANY WARRANTY; without even the implied warranty of
 *     MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *     GNU General Public License for more details.
 *
 *     You should have received a copy of the GNU General Public License
 *     along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */

package org.akanework.gramophone.ui.fragments.settings

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.edit
import androidx.preference.Preference
import androidx.preference.SeekBarPreference
import androidx.preference.SwitchPreferenceCompat
import com.google.android.material.color.DynamicColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import org.akanework.gramophone.R
import org.akanework.gramophone.logic.utils.DescriptionSettings
import org.akanework.gramophone.ui.fragments.BasePreferenceFragment
import org.akanework.gramophone.ui.fragments.BaseSettingsActivity

class PlayerSettingsActivity : BaseSettingsActivity(
    R.string.settings_player_ui,
    { PlayerSettingsFragment() })

class PlayerSettingsFragment : BasePreferenceFragment() {
    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        setPreferencesFromResource(R.xml.settings_player, rootKey)
        folders = findPreference(DescriptionSettings.TREES)!!
        folders.setOnPreferenceClickListener {
            manageFolders()
            true
        }
        findPreference<Preference>("content_based_color")!!
            .isVisible = DynamicColors.isDynamicColorAvailable()

        val cookieCoverPref = findPreference<SwitchPreferenceCompat>("cookie_cover")
        val roundCornerPref = findPreference<SeekBarPreference>("album_round_corner")

        cookieCoverPref?.setOnPreferenceChangeListener { _, newValue ->
            roundCornerPref?.isEnabled = !(newValue as Boolean)
            true
        }

        roundCornerPref?.isEnabled = !(cookieCoverPref?.isChecked ?: false)

    }

    private lateinit var folders: Preference
    private val prefs get() = preferenceManager.sharedPreferences!!
    private val readFlag = Intent.FLAG_GRANT_READ_URI_PERMISSION
    private val pickFolder = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) addFolder(uri)
    }

    override fun onResume() {
        super.onResume()
        val grants = requireContext().contentResolver.persistedUriPermissions
            .filter { it.isReadPermission }.map { it.uri.toString() }.toSet()
        val current = storedFolders()
        val valid = current.intersect(grants)
        if (current != valid) updateFolders(valid) else showFolderCount(valid.size)
    }

    private fun storedFolders() = prefs.getStringSet(DescriptionSettings.TREES, emptySet()).orEmpty()

    private fun showFolderCount(count: Int) {
        folders.summary = if (count == 0) getString(R.string.description_folder_help)
        else getString(R.string.description_folder_count, count)
    }

    private fun updateFolders(uris: Set<String>) {
        prefs.edit { putStringSet(DescriptionSettings.TREES, uris) }
        showFolderCount(uris.size)
    }

    private fun addFolder(uri: Uri) {
        if (uri.authority != DescriptionSettings.PROVIDER) {
            Toast.makeText(requireContext(), R.string.description_local_only, Toast.LENGTH_LONG).show()
            return
        }
        try {
            requireContext().contentResolver.takePersistableUriPermission(uri, readFlag)
            updateFolders(storedFolders() + uri.toString())
        } catch (_: SecurityException) {
            Toast.makeText(requireContext(), R.string.description_grant_failed, Toast.LENGTH_LONG).show()
        }
    }

    private fun manageFolders() {
        val roots = storedFolders().sorted()
        if (roots.isEmpty()) {
            pickFolder.launch(null)
            return
        }
        val labels = roots.map { DocumentsContract.getTreeDocumentId(Uri.parse(it)) }
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.description_folders)
            .setItems(labels.toTypedArray()) { _, index ->
                MaterialAlertDialogBuilder(requireContext())
                    .setTitle(R.string.description_remove)
                    .setMessage(labels[index])
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(R.string.remove) { _, _ ->
                        val uri = Uri.parse(roots[index])
                        try {
                            requireContext().contentResolver.releasePersistableUriPermission(uri, readFlag)
                        } catch (_: SecurityException) {
                            // The user may have already revoked this grant in system settings.
                        }
                        updateFolders(storedFolders() - roots[index])
                    }
                    .show()
            }
            .setPositiveButton(R.string.description_add_folder) { _, _ -> pickFolder.launch(null) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    override fun onPreferenceTreeClick(preference: Preference): Boolean {
        if (preference.key == "lyrics") {
            startActivity(LyricSettingsActivity::class.java)
        }
        return super.onPreferenceTreeClick(preference)
    }

}
