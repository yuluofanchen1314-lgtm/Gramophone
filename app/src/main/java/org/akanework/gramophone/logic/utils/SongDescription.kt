// SPDX-License-Identifier: GPL-3.0-or-later
package org.akanework.gramophone.logic.utils

import java.text.Normalizer
import java.util.Locale

/** Match names only. Never turn album metadata into a path. */
internal class DescriptionNames(stem: String, title: String?, artist: String?) {
    private val bases = buildList {
        add(stem)
        if (!title.isNullOrBlank()) {
            if (!artist.isNullOrBlank()) add("$artist-$title")
            add(title)
        }
        // Some untagged tracks expose the whole filename as their title.
        if (title.isNullOrBlank() || title == stem) {
            val parts = stem.split('-', '–', '—', limit = 3)
            if (parts.size == 2 && parts.first().trim().any { it.isLetter() } &&
                (artist.isNullOrBlank() || key(artist) == key(parts.first()))
            ) add(parts.last().trim())
        }
    }.map(::key).filter { it.isNotEmpty() }.distinct()

    private val candidates = bases.flatMap { listOf(it + "简介", it, it + "(简介)") }.distinct()

    class Lookup(val notes: Boolean, val covers: Boolean, val keys: List<String>)

    fun lookupKeys(notes: Boolean, covers: Boolean) = Lookup(notes, covers, buildList {
        if (notes) candidates.forEach { add("txt:$it") }
        if (covers) bases.forEach { add("image:$it") }
    })

    fun rank(fileName: String): Int? {
        if (!fileName.endsWith(".txt", ignoreCase = true)) return null
        return candidates.indexOf(key(fileName.dropLast(4))).takeIf { it >= 0 }
    }

    // Prefer the audio basename, then artist + title, then title. Never pick
    // an unrelated image just because it is the only one in the folder.
    fun coverRank(fileName: String): Int? {
        val extension = fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)
        val format = formats.indexOf(extension)
        if (format < 0) return null
        val base = key(fileName.substringBeforeLast('.'))
        val index = bases.indexOf(base)
        return if (index < 0) null else index * formats.size + format
    }

    fun isHeading(line: String): Boolean {
        val heading = key(line)
        return bases.any { heading == it + "简介" || heading == it + "(简介)" }
    }

    companion object {
        fun resourceKey(name: String, notes: Boolean, covers: Boolean): String? {
            val suffix = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
            val kind = when {
                notes && suffix == "txt" -> "txt"
                covers && suffix in formats -> "image"
                else -> return null
            }
            return "$kind:" + key(name.substringBeforeLast('.'))
        }

        private fun key(value: String): String =
            Normalizer.normalize(value, Normalizer.Form.NFKC)
                .lowercase(Locale.ROOT).replace(separators, "")

        private val formats = listOf("jpg", "jpeg", "png", "webp")
        private val separators = Regex("""[\s\p{Zs}_\-–—]+""")
    }
}

internal object DescriptionText {
    const val MAX_BYTES = 256 * 1024
    private const val prefix = "好音质，用酷我！"
    private const val suffix = "专业打包下载，就在酷我音乐！"
    private val header = prefix.toByteArray(Charsets.UTF_16LE)
    private val footer = suffix.toByteArray(Charsets.UTF_16LE)

    // Some Kuwo exports wrap a GBK body in two BOM-less UTF-16LE banners.
    // Strip only complete, known boundary lines before decoding the remaining bytes.
    private fun decode(bytes: ByteArray): String {
        fun matches(at: Int, marker: ByteArray) = at >= 0 && at + marker.size <= bytes.size &&
                marker.indices.all { bytes[at + it] == marker[it] }
        fun newline(i: Int) = bytes[i].toInt() == 10 || bytes[i].toInt() == 13
        var start = 0
        var end = bytes.size
        if (matches(0, header) && end > header.size && newline(header.size)) start = header.size
        while (end > start && newline(end - 1)) end--
        val tail = end - footer.size
        if (tail > start && matches(tail, footer) && newline(tail - 1)) end = tail
        else end = bytes.size
        if (start == 0 && end == bytes.size) return decodeExternalText(bytes)
        return buildString {
            if (start != 0) append(prefix)
            append(decodeExternalText(bytes.copyOfRange(start, end)))
            if (end != bytes.size) append(suffix)
        }
    }

    fun parse(bytes: ByteArray, names: DescriptionNames, clean: Boolean): String? {
        if (bytes.isEmpty() || bytes.size > MAX_BYTES) return null
        val text = decode(bytes).trim()
        if (text.isEmpty() || '\u0000' in text) return null
        if (!clean) return text
        var body = text
        if (body.lineSequence().first().trim() == prefix) {
            body = body.dropWhile { it != '\n' && it != '\r' }.trim()
        }
        if (body.lineSequence().last().trim() == suffix) {
            body = body.dropLastWhile { it != '\n' && it != '\r' }.trim()
        }
        if (body.isNotEmpty() && names.isHeading(body.lineSequence().first())) {
            body = body.dropWhile { it != '\n' && it != '\r' }.trim()
        }
        return body.replace("\r\n", "\n").replace('\r', '\n')
            .replace(Regex("""\n(?:[ \t]*+\n)++"""), "\n\n").ifBlank { null }
    }
}

/** ExternalStorageProvider document IDs are volume:relative/path. Check path boundaries. */
internal fun treeContainsFolder(tree: String, folder: String): Boolean {
    if (':' !in tree || ':' !in folder) return false
    if (!tree.substringBefore(':').equals(folder.substringBefore(':'), true)) return false
    val root = tree.substringAfter(':').trimEnd('/')
    val path = folder.substringAfter(':')
    if (path.split('/').any { it == ".." || it == "." }) return false
    return root.isEmpty() || path == root || path.startsWith("$root/")
}
