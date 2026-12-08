package com.opencode.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatMarkdownBlocksTest {

    @Test
    fun paragraphsAreSeparateRepaintUnits() {
        val blocks = ChatMarkdownBlocks.split("Một đoạn.\n\nĐoạn thứ hai.")
        assertEquals(2, blocks.size)
        assertEquals(ChatMarkdownBlocks.Kind.Text, blocks[0].kind)
        assertEquals("Một đoạn.", blocks[0].markdown)
        assertEquals("Đoạn thứ hai.", blocks[1].markdown)
    }

    @Test
    fun fencedCodeKeepsItsLanguageAndOwnsACard() {
        val blocks = ChatMarkdownBlocks.split("Mở đầu\n\n```kotlin\nval x = 1\n```\n\nKết thúc")
        assertEquals(3, blocks.size)
        assertEquals(ChatMarkdownBlocks.Kind.Text, blocks[0].kind)
        assertEquals(ChatMarkdownBlocks.Kind.Code, blocks[1].kind)
        assertEquals("kotlin", blocks[1].language)
        assertEquals("val x = 1", blocks[1].markdown)
        assertEquals("Kết thúc", blocks[2].markdown)
    }

    @Test
    fun aGrowingReplyKeepsItsCompletedPrefix() {
        val before = ChatMarkdownBlocks.split("Một đoạn.\n\nĐoạn đang viết")
        val after = ChatMarkdownBlocks.split("Một đoạn.\n\nĐoạn đang viết thêm")
        assertEquals(before[0], after[0])
        assertEquals(
            "Đoạn đang viết",
            before.last().markdown,
        )
        assertEquals(
            "Đoạn đang viết thêm",
            after.last().markdown,
        )
    }

    @Test
    fun aNewParagraphAppearsAfterTheBlankLine() {
        val before = ChatMarkdownBlocks.split("Một đoạn đang viết")
        val after = ChatMarkdownBlocks.split("Một đoạn đang viết.\n\nĐoạn mới")
        assertEquals(1, before.size)
        assertEquals(2, after.size)
        assertEquals("Một đoạn đang viết.", after[0].markdown)
        assertEquals("Đoạn mới", after[1].markdown)
    }

    @Test
    fun tightListsAndTablesStayTogether() {
        val list = ChatMarkdownBlocks.split("- một\n- hai\n- ba")
        assertEquals(1, list.size)

        val table = ChatMarkdownBlocks.split("| a | b |\n| - | - |\n| 1 | 2 |")
        assertEquals(1, table.size)
    }

    @Test
    fun aLooseListIsStillOneBlockSoNumberingDoesNotRestart() {
        val blocks = ChatMarkdownBlocks.split("1. một\n\n1. hai\n\n1. ba")
        assertEquals(1, blocks.size)
        assertTrue(blocks[0].markdown.contains("1. hai"))
        assertTrue(blocks[0].markdown.contains("1. ba"))
    }

    @Test
    fun aLooseListFollowedByProseStillSplits() {
        val blocks = ChatMarkdownBlocks.split("- một\n\n- hai\n\nĐoạn kết.")
        assertEquals(2, blocks.size)
        assertEquals("Đoạn kết.", blocks[1].markdown)
    }

    @Test
    fun aListContinuationAfterABlankLineStaysWithItsItem() {
        val blocks = ChatMarkdownBlocks.split("- một\n\n  tiếp tục\n\nĐoạn mới")
        assertEquals(2, blocks.size)
        assertTrue(blocks[0].markdown.contains("tiếp tục"))
    }

    @Test
    fun anUnclosedFenceIsStillCode() {
        val blocks = ChatMarkdownBlocks.split("Trước\n\n```sh\nnpm test")
        assertEquals(2, blocks.size)
        assertEquals(ChatMarkdownBlocks.Kind.Code, blocks[1].kind)
        assertEquals("sh", blocks[1].language)
        assertTrue(blocks[1].markdown.contains("npm test"))
    }

    @Test
    fun blankInputHasNoBlocks() {
        assertTrue(ChatMarkdownBlocks.split("\n\n").isEmpty())
    }

    @Test
    fun trailingBlankLinesDoNotCreateEmptyBlocks() {
        assertEquals(1, ChatMarkdownBlocks.split("Một đoạn\n\n\n").size)
    }
}
