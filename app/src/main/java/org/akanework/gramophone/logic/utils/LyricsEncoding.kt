// SPDX-License-Identifier: GPL-3.0-or-later
package org.akanework.gramophone.logic.utils

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset

internal fun decodeLyrics(bytes: ByteArray): String = decodeExternalText(bytes)

/** Preserve text and line endings for both lyrics and plain-text song notes. */
internal fun decodeExternalText(bytes: ByteArray): String {
    if (bytes.size >= 2) {
        val prefix = (bytes[0].toInt() and 0xff) * 256 + (bytes[1].toInt() and 0xff)
        when (prefix) {
            0xfeff, 0xfffe -> return String(bytes, Charsets.UTF_16)
            0xefbb -> if (bytes.size >= 3 && bytes[2] == 0xbf.toByte()) {
                return String(bytes, 3, bytes.size - 3, Charsets.UTF_8)
            }
        }
    }

    // BOM-less LRC timestamps, SRT indices and XML headers begin with ASCII characters.
    // Check both byte lanes before UTF-8, which would also accept all those NUL bytes.
    if (bytes.size >= 8 && bytes.size % 2 == 0) {
        fun asciiPrefix(lane: Int) = (0..6 step 2).all { i ->
            val c = bytes[i + lane].toInt()
            bytes[i + 1 - lane] == 0.toByte() && (c in 32..126 || c == 9 || c == 10 || c == 13)
        }
        if (asciiPrefix(0)) return String(bytes, Charsets.UTF_16LE)
        if (asciiPrefix(1)) return String(bytes, Charsets.UTF_16BE)
    }

    // A permissive UTF-8 decoder would silently replace invalid sequences with U+FFFD.
    return bytes.decodeStrictly(Charsets.UTF_8)
        ?: legacyChineseCharset?.let { bytes.decodeStrictly(it) }
        ?: String(bytes, Charsets.UTF_8)
}

// GB18030 also covers GBK and GB2312. Some Android builds expose only GBK.
private val legacyChineseCharset by lazy {
    listOf("GB18030", "GBK", "GB2312").firstOrNull { Charset.isSupported(it) }
        ?.let { Charset.forName(it) }
}

private fun ByteArray.decodeStrictly(charset: Charset): String? = try {
    charset.newDecoder().decode(ByteBuffer.wrap(this)).toString()
} catch (_: CharacterCodingException) {
    null
}
