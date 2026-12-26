// SPDX-License-Identifier: GPL-3.0-or-later
package org.akanework.gramophone

import org.akanework.gramophone.logic.utils.decodeLyrics
import org.junit.Assert.assertEquals
import org.junit.Test

class LyricsEncodingTest {
    private val text = "[00:01.20]第一行\r\n[00:04.56]第二行\n"

    @Test fun utf8HasPriorityAndPreservesText() {
        val unicode = text + "[00:08.90]café 🎧\n"
        assertEquals(unicode, decodeLyrics(unicode.toByteArray()))
        assertEquals(unicode, decodeLyrics(("\uFEFF" + unicode).toByteArray()))
        assertEquals("[00:00]中文", decodeLyrics("[00:00]中文".toByteArray()))
    }

    @Test fun acceptsLegacyChineseFiles() {
        for (encoding in listOf("GB2312", "GBK", "GB18030")) {
            assertEquals(encoding, text, decodeLyrics(text.toByteArray(charset(encoding))))
        }
        val extended = text + "[00:09.00]𠀀"
        assertEquals(extended, decodeLyrics(extended.toByteArray(charset("GB18030"))))
    }

    @Test fun handlesBothUtf16ByteOrdersWithAndWithoutBom() {
        for (order in listOf(Charsets.UTF_16LE, Charsets.UTF_16BE)) {
            assertEquals(text, decodeLyrics(("\uFEFF" + text).toByteArray(order)))
            assertEquals(text, decodeLyrics(text.toByteArray(order)))
        }
    }

    @Test fun emptyShortAndDamagedFilesDoNotCrash() {
        assertEquals("", decodeLyrics(byteArrayOf()))
        assertEquals("", decodeLyrics("\uFEFF".toByteArray()))
        assertEquals("a", decodeLyrics(byteArrayOf(97)))
        assertEquals("\uFFFD", decodeLyrics(byteArrayOf(0x81.toByte())))
        assertEquals("A\u0000B", decodeLyrics(byteArrayOf(65, 0, 66)))
    }
}
