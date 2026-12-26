// SPDX-License-Identifier: GPL-3.0-or-later
package org.akanework.gramophone

import org.akanework.gramophone.logic.utils.DescriptionNames
import org.akanework.gramophone.logic.utils.DescriptionText
import org.akanework.gramophone.logic.utils.treeContainsFolder
import org.junit.Assert.*
import org.junit.Test
import java.nio.charset.Charset

class SongDescriptionTest {
    private val names = DescriptionNames("01-歌手-曲名", "曲名", "歌手")

    @Test fun namesAreRankedBySpecificity() {
        val files = listOf("01-歌手-曲名简介.txt", "01-歌手-曲名.txt",
            "歌手 _ 曲名简介.TXT", "曲名简介.txt", "曲名.txt")
        assertEquals(files, files.reversed().sortedBy { names.rank(it)!! })
        assertNotNull(names.rank("曲名（简介）.txt"))
        assertNotNull(DescriptionNames("歌手 - 曲名", null, null).rank("曲名简介.txt"))
        assertNull(DescriptionNames("歌手-曲名", "其他歌名", null).rank("曲名简介.txt"))
        assertEquals(0, DescriptionNames("Demo", null, null).rank("DEMO 简介.TXT"))
        listOf("曲名现场.txt", "其他歌手-曲名简介.txt", "曲名.lrc", "歌词.txt", "简介.txt")
            .forEach { assertNull(names.rank(it)) }
    }

    @Test fun coverNamesFavorSongSpecificMatches() {
        val files = listOf("01-歌手-曲名.WeBp", "歌手 _ 曲名.PNG", "曲名.JPG", "曲名.jpeg", "曲名.png")
        assertEquals(files, files.reversed().sortedBy { names.coverRank(it)!! })
        assertNotNull(DescriptionNames("歌手 - 曲名", null, null).coverRank("曲名.jpg"))
        listOf("曲名现场.jpg", "曲名简介.png", "曲名.gif", "曲名.jpg.exe", "cover.jpg", "曲名.txt")
            .forEach { assertNull(names.coverRank(it)) }
    }

    @Test fun mixedEncodingBannersAreOptional() {
        val head = "好音质，用酷我！"
        val tail = "专业打包下载，就在酷我音乐！"
        val middle = "\r\n\r\n曲名简介\r\n\r\n第一段。\r\n \r\n\r\n第二段。\r\n"
        val bytes = head.toByteArray(Charsets.UTF_16LE) +
                middle.toByteArray(Charset.forName("GBK")) + tail.toByteArray(Charsets.UTF_16LE)
        assertEquals("第一段。\n\n第二段。", DescriptionText.parse(bytes, names, true))
        assertEquals(head + middle + tail, DescriptionText.parse(bytes, names, false))
    }

    @Test fun preserveOrdinaryTextAndMidParagraphMentions() {
        val body = "创作背景\n好音质，用酷我！\n结尾"
        for (encoding in listOf(Charsets.UTF_8, Charsets.UTF_16, Charset.forName("GBK"))) {
            assertEquals(body, DescriptionText.parse(body.toByteArray(encoding), names, true))
        }
        assertEquals("前\n\n后", DescriptionText.parse(
            ("前" + "\n".repeat(20000) + "后").toByteArray(), names, true))
    }

    @Test fun rejectUnusableFiles() {
        for (s in listOf("", "   ", "曲名简介", "abc\u0000def")) {
            assertNull(DescriptionText.parse(s.toByteArray(), names, true))
        }
        assertNull(DescriptionText.parse(ByteArray(DescriptionText.MAX_BYTES + 1) { 65 }, names, true))
    }

    @Test fun grantsAreScopedToTheVolumeAndFolder() {
        val tree = "primary:Music"
        assertTrue(treeContainsFolder(tree, "primary:Music"))
        assertTrue(treeContainsFolder(tree, "primary:Music/Album"))
        assertTrue(treeContainsFolder("ABCD-1234:", "abcd-1234:Music"))
        assertFalse(treeContainsFolder(tree, "primary:Music2"))
        assertFalse(treeContainsFolder(tree, "ABCD-1234:Music"))
        assertFalse(treeContainsFolder(tree, "primary:Music/../Other"))
    }
}
