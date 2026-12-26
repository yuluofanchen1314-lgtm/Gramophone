// SPDX-License-Identifier: GPL-3.0-or-later
package org.akanework.gramophone.logic.library

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import androidx.annotation.RequiresApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Files live outside Android backup. Losing the device key must not silently overwrite profiles. */
@RequiresApi(23)
internal class DavProfileStore(context: Context, private val alias: String = "dav-profiles-v1") {
    private val app = context.applicationContext
    private val file by lazy { AtomicFile(File(app.noBackupFilesDir, alias)) }

    private fun key(create: Boolean): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        check(create)
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(KeyGenParameterSpec.Builder(alias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        return generator.generateKey()
    }

    private fun read(): List<DavProfile> {
        if (!file.baseFile.exists() && !File(file.baseFile.path + ".bak").exists()) return emptyList()
        val bytes = file.readFully()
        require(bytes.size >= 28)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(false), GCMParameterSpec(128, bytes, 0, 12))
        val data = JSONArray(String(cipher.doFinal(bytes, 12, bytes.size - 12), Charsets.UTF_8))
        return List(data.length()) { i ->
            val row = data.getJSONObject(i)
            DavProfile(UUID.fromString(row.getString("id")), row.getString("name"),
                row.getString("lan"), row.getString("relay"), row.getString("user"), row.getString("password"))
        }
    }

    suspend fun load() = withContext(Dispatchers.IO) { lock.withLock { read() } }

    suspend fun update(id: UUID, replacement: DavProfile?) = withContext(Dispatchers.IO) {
        lock.withLock {
            require(replacement == null || replacement.id == id)
            val profiles = read().filterNot { it.id == id } + listOfNotNull(replacement)
            val data = JSONArray()
            for (p in profiles) data.put(JSONObject().put("id", p.id.toString()).put("name", p.name)
                .put("lan", p.lan).put("relay", p.relay).put("user", p.username).put("password", p.password))
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key(true))
            check(cipher.iv.size == 12)
            val payload = cipher.iv + cipher.doFinal(data.toString().toByteArray(Charsets.UTF_8))
            val output = file.startWrite()
            try {
                output.write(payload)
                file.finishWrite(output)
            } catch (e: Exception) {
                file.failWrite(output)
                throw e
            }
            profiles
        }
    }

    private companion object {
        val lock = Mutex()
    }
}
