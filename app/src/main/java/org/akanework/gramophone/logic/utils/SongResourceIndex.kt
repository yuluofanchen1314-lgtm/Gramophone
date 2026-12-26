// SPDX-License-Identifier: GPL-3.0-or-later
package org.akanework.gramophone.logic.utils

import android.os.SystemClock
import android.util.LruCache
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Player-scoped directory listings. Never keep an open cursor, stream or bitmap. */
internal class SongResourceIndex(
    private val now: () -> Long = SystemClock::elapsedRealtime
) {
    data class Entry(val name: String, val size: Long = -1, val mediaId: Long = -1)

    private class Listing(
        val modified: Long, val expires: Long, val count: Int,
        val notes: Boolean, val covers: Boolean,
        val files: Map<String, List<Entry>>
    )

    private val lock = Mutex()
    private val listings = object : LruCache<String, Listing>(MAX_FILES) {
        // Empty directories and negative lookups also have a bounded lifetime and cost.
        override fun sizeOf(key: String, value: Listing) = maxOf(value.count, MAX_FILES / 16)
    }

    @Volatile var hits = 0
        private set

    // A key identifies both the exact directory and the source (including the SAF grant).
    // A false scan result means the provider has no complete listing to cache.
    suspend fun lookup(
        key: String, modified: Long, request: DescriptionNames.Lookup,
        scan: ((Entry) -> Unit) -> Boolean
    ): List<Entry> = lock.withLock {
        val context = currentCoroutineContext()
        context.ensureActive()
        val wanted = request.keys
        var notes = request.notes
        var covers = request.covers
        val cached = listings.get(key)
        if (cached != null) {
            if (cached.modified == modified && now() < cached.expires) {
                if ((!notes || cached.notes) && (!covers || cached.covers)) {
                    hits++
                    return@withLock wanted.flatMap { cached.files[it].orEmpty() }
                }
                // A fallback lookup may have needed only one file type. Extend its
                // coverage on demand instead of duplicating every earlier source.
                notes = notes || cached.notes
                covers = covers || cached.covers
            }
            listings.remove(key)
        }

        val files = HashMap<String, MutableList<Entry>>()
        var count = 0
        val complete = scan { entry ->
            context.ensureActive()
            val name = DescriptionNames.resourceKey(entry.name, notes, covers)
            if (name != null) {
                count++
                // Keep matching later files even when the folder exceeds the memory budget.
                if (count == MAX_FILES + 1) files.keys.retainAll(wanted.toSet())
                if (count <= MAX_FILES || name in wanted) {
                    files.getOrPut(name) { mutableListOf() }.add(entry)
                }
            }
        }
        context.ensureActive()
        if (complete && count <= MAX_FILES) {
            // Some scoped storage volumes do not expose a usable directory timestamp.
            val lifetime = if (modified > 0) 300_000L else 30_000L
            listings.put(key, Listing(modified, now() + lifetime, count, notes, covers, files))
        }
        wanted.flatMap { files[it].orEmpty() }
    }

    private companion object {
        const val MAX_FILES = 16_384
    }
}
