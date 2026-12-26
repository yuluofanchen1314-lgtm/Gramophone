// SPDX-License-Identifier: GPL-3.0-or-later
package org.akanework.gramophone.logic.library

import androidx.media3.common.MediaItem
import org.akanework.gramophone.logic.toMediaStoreId
import uk.akane.libphonograph.items.modifiedDate
import java.util.UUID

/** One identity per library root, shared by its LAN and remote routes. */
internal sealed class MusicSource(val id: String) {
    data object Device : MusicSource("MediaStore")
    data class Nas(val libraryId: UUID) : MusicSource("Nas:$libraryId")

    fun key(value: String) = TrackKey(this, value)
}

internal data class TrackKey(val source: MusicSource, val value: String) {
    init {
        when (source) {
            MusicSource.Device -> {
                val id = value.toLongOrNull()
                require(id != null && id >= 0 && id.toString() == value)
            }
            is MusicSource.Nas -> {
                // Only decoded, root-relative names. Never a connection URL or local file.
                require(':' !in value.substringBefore('/') && '\\' !in value && '\u0000' !in value)
                require(value.split('/').none { it.isEmpty() || it == "." || it == ".." })
            }
        }
    }

    // Existing local IDs must survive updates, including saved queues and shortcuts.
    val mediaId get() = "${source.id}:$value"

    companion object {
        fun fromMediaId(id: String): TrackKey? = try {
            when {
                id.startsWith("MediaStore:") -> MusicSource.Device.key(id.substringAfter(':'))
                id.startsWith("Nas:") -> {
                    val parts = id.split(':', limit = 3)
                    if (parts.size != 3) null else
                        MusicSource.Nas(UUID.fromString(parts[1])).key(parts[2])
                }
                else -> null
            }?.takeIf { it.mediaId == id }
        } catch (_: IllegalArgumentException) {
            null
        }
    }
}

internal data class CatalogTrack(
    val key: TrackKey,
    val title: String?,
    val artist: String? = null,
    val album: String? = null,
    val durationMs: Long? = null,
    val mimeType: String? = null,
    val modifiedSeconds: Long? = null,
    val sizeBytes: Long? = null,
    val etag: String? = null
) {
    companion object {
        fun fromDevice(item: MediaItem): CatalogTrack {
            val id = requireNotNull(item.mediaId.toMediaStoreId())
            val metadata = item.mediaMetadata
            return CatalogTrack(MusicSource.Device.key(id.toString()), metadata.title?.toString(),
                metadata.artist?.toString(), metadata.albumTitle?.toString(), metadata.durationMs,
                item.localConfiguration?.mimeType, metadata.modifiedDate)
        }
    }
}

/** Only an authoritative, complete scan may remove entries, including an empty library. */
internal sealed interface LibraryScan {
    data class Complete(val tracks: List<CatalogTrack>) : LibraryScan
    data object Unavailable : LibraryScan
}
