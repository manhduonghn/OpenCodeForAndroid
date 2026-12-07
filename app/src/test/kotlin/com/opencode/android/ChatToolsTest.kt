package com.opencode.android

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatToolsTest {

    private fun page(vararg messages: JSONObject): List<ChatRow> {
        val data = JSONArray().also { array -> messages.forEach { array.put(it) } }
        return ChatParser.parseMessages(JSONObject().put("data", data)).rows
    }

    private fun executeMessage(metadata: JSONObject): JSONObject = JSONObject()
        .put("id", "msg_1")
        .put("type", "assistant")
        .put(
            "content",
            JSONArray().put(
                JSONObject()
                    .put("type", "tool")
                    .put("id", "tool_1")
                    .put("name", "execute")
                    .put(
                        "state",
                        JSONObject()
                            .put("status", "completed")
                            .put("input", JSONObject().put("code", "await tools.read({ path: 'a.kt' })"))
                            .put("metadata", metadata),
                    ),
            ),
        )

    @Test
    fun prefixedToolNamesAreClassified() {
        assertEquals(ToolKind.READ, ChatTools.kindOf("opencode_read"))
        assertEquals(ToolKind.EDIT, ChatTools.kindOf("opencode_edit"))
        assertEquals(ToolKind.GLOB, ChatTools.kindOf("opencode_glob"))
        assertEquals(ToolKind.CODE, ChatTools.kindOf("execute"))
        assertEquals("Chạy mã", ChatTools.title(ToolKind.CODE, ""))
    }

    @Test
    fun aScriptNamesTheToolsAndCatalogSearchItUsed() {
        assertEquals(
            listOf("read", "slack.send"),
            ChatTools.calledTools("await tools.read({ path: 'a.kt' }); return await tools.slack.send({ text })"),
        )
        assertEquals("slack", ChatTools.catalogSearch("return search({ namespace: 'slack' })"))
        assertEquals("threads", ChatTools.catalogSearch("return search({ query: \"threads\" })"))
    }

    @Test
    fun executeIsShownAsTheCallsItMade() {
        val inner = JSONArray()
            .put(JSONObject().put("tool", "read").put("status", "completed").put("input", JSONObject().put("path", "a.kt")))
            .put(JSONObject().put("tool", "shell").put("status", "completed").put("input", JSONObject().put("command", "ls")))
            .put(JSONObject().put("tool", "shell").put("status", "completed").put("input", JSONObject().put("command", "ls")))
            .put(JSONObject().put("tool", "edit").put("status", "completed").put("input", JSONObject().put("path", "a.kt")))
        val files = JSONArray().put(
            JSONObject().put("file", "a.kt").put("patch", "@@ -1 +1 @@\n-a\n+b"),
        )
        val metadata = JSONObject().put("toolCalls", inner).put("files", files)

        val rows = ChatToolRows.flatten(page(executeMessage(metadata)))
            .filterIsInstance<ChatRow.Tool>()
        assertEquals(listOf("read", "shell", "edit"), rows.map { it.call.name })
        assertEquals("a.kt", rows[0].call.subtitle)
        assertEquals(2, rows[1].call.repeatCount)
        assertEquals(1, rows[2].call.patches.size)
        assertEquals(1, rows[2].call.patches.single().patch.lines().count { it == "+b" })
        assertEquals("Đọc tệp", ChatTools.title(ChatTools.kindOf(rows[0].call.name), ""))
    }

    @Test
    fun aChangedFileWithoutAnEditCallStillHasARow() {
        val metadata = JSONObject()
            .put(
                "toolCalls",
                JSONArray().put(
                    JSONObject().put("tool", "read").put("status", "completed").put("input", JSONObject().put("path", "a.kt")),
                ),
            )
            .put(
                "files",
                JSONArray().put(
                    JSONObject().put("file", "src/b.kt").put("patch", "@@ -1 +1 @@\n-a\n+b"),
                ),
            )

        val rows = ChatToolRows.flatten(page(executeMessage(metadata)))
            .filterIsInstance<ChatRow.Tool>()
        assertEquals(listOf("read", "edit"), rows.map { it.call.name })
        assertEquals("src/b.kt", rows[1].call.subtitle)
        assertEquals(1, rows[1].call.patches.size)
    }

    @Test
    fun questionsAndSubagentsKeepTheirOwnCard() {
        val read = ToolCallData(
            id = "r", name = "read", status = "completed", inputJson = "",
            output = "", error = null, errorType = null, subtitle = "", subject = null,
            patches = emptyList(), todos = emptyList(), startedAt = 0L, completedAt = 0L,
            metadataJson = null,
        )
        assertTrue(ChatToolRows.groupable(read))
        assertFalse(ChatToolRows.groupable(read.copy(name = "question", questions = listOf(ToolQuestion("?", "")))))
        assertFalse(ChatToolRows.groupable(read.copy(name = "task", sessionID = "ses_child")))
    }

    @Test
    fun awaitingQuestionHidesOnlyTheRunningQuestionRow() {
        val read = ToolCallData(
            id = "r", name = "read", status = "completed", inputJson = "",
            output = "", error = null, errorType = null, subtitle = "", subject = null,
            patches = emptyList(), todos = emptyList(), startedAt = 0L, completedAt = 0L,
            metadataJson = null,
        )
        val waiting = read.copy(
            id = "q",
            name = "question",
            status = "running",
            questions = listOf(ToolQuestion("Pick one", "")),
        )
        val settled = waiting.copy(id = "q2", status = "completed")
        val rows = listOf(
            ChatRow.Tool("1", read),
            ChatRow.Tool("2", waiting),
            ChatRow.Tool("3", settled),
        )

        assertEquals(listOf("1", "3"), ChatToolRows.hideAwaitingQuestion(rows, true).map { it.key })
        assertEquals(rows, ChatToolRows.hideAwaitingQuestion(rows, false))
    }

    @Test
    fun groupSummaryNamesEachKind() {
        val read = ToolCallData(
            id = "r", name = "read", status = "completed", inputJson = "",
            output = "", error = null, errorType = null, subtitle = "", subject = null,
            patches = emptyList(), todos = emptyList(), startedAt = 0L, completedAt = 0L,
            metadataJson = null,
        )
        val rows = listOf(
            ChatRow.Tool("1", read),
            ChatRow.Tool("2", read.copy(id = "2", name = "edit")),
            ChatRow.Tool("3", read.copy(id = "3", name = "glob")),
        )
        assertEquals("Đọc 1 · Sửa 1 · Tìm tệp 1", ChatToolRows.summary(rows))
    }
}
