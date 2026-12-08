package com.opencode.android

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatLiveToolsTest {

    private fun data(toolID: String = "tool_1"): JSONObject = JSONObject()
        .put("sessionID", "ses_1")
        .put("assistantMessageID", "msg_1")
        .put("id", toolID)

    private fun event(type: String, payload: JSONObject): LiveToolEvent =
        ChatLiveTools.parse(type, payload) ?: error("could not parse $type")

    private fun started(name: String = "shell"): LiveToolEvent =
        event("session.tool.input.started", data().put("name", name))

    @Test
    fun parseRejectsFramesWithoutToolIdentity() {
        assertNull(ChatLiveTools.parse("session.tool.called", JSONObject().put("sessionID", "ses_1")))
        assertNull(ChatLiveTools.parse("session.tool.called", data().put("assistantMessageID", "")))
        assertNull(ChatLiveTools.parse("session.tool.called", data().put("id", "")))
        assertNull(ChatLiveTools.parse("session.text.delta", data()))
    }

    @Test
    fun aToolStreamsFromInputToSuccess() {
        var call = ChatLiveTools.reduce(null, started(), 1_000L)
            ?: error("a started event names its tool")
        assertEquals("shell", call.name)
        assertEquals("streaming", call.status)
        assertEquals(1_000L, call.startedAt)
        assertTrue(call.running)

        val delta = event(
            "session.tool.input.delta",
            data().put("delta", "{\"command\":\"ls"),
        )
        call = ChatLiveTools.reduce(call, delta, 1_100L) ?: error("delta keeps the call")
        assertEquals("{\"command\":\"ls", call.inputJson)

        val called = event(
            "session.tool.called",
            data().put("input", JSONObject().put("command", "ls -la")),
        )
        call = ChatLiveTools.reduce(call, called, 1_200L) ?: error("called keeps the call")
        assertEquals("running", call.status)
        assertEquals("ls -la", call.subtitle)
        assertTrue(call.inputJson.contains("\"command\""))
        assertEquals(1_000L, call.startedAt)
        assertEquals(0L, call.completedAt)

        val progress = event(
            "session.tool.progress",
            data().put(
                "metadata",
                JSONObject().put("shellID", "sh_1").put("status", "running"),
            ),
        )
        call = ChatLiveTools.reduce(call, progress, 1_300L) ?: error("progress keeps the call")
        assertEquals("sh_1", call.shellID)
        assertEquals("running", call.shellStatus)
        assertEquals("running", call.status)

        val success = event(
            "session.tool.success",
            data()
                .put(
                    "content",
                    JSONArray().put(JSONObject().put("type", "text").put("text", "done")),
                )
                .put(
                    "metadata",
                    JSONObject().put("shellID", "sh_1").put("status", "completed"),
                ),
        )
        call = ChatLiveTools.reduce(call, success, 1_500L) ?: error("success keeps the call")
        assertEquals("completed", call.status)
        assertEquals("done", call.output)
        assertEquals(1_500L, call.completedAt)
        assertFalse(call.running)
    }

    @Test
    fun lateProgressDoesNotRestartASettledTool() {
        var call = ChatLiveTools.reduce(null, started("read"), 1_000L)
            ?: error("a started event names its tool")
        val called = event(
            "session.tool.called",
            data().put("input", JSONObject().put("path", "/tmp/a.kt")),
        )
        call = ChatLiveTools.reduce(call, called, 1_100L) ?: error("called keeps the call")
        val success = event(
            "session.tool.success",
            data().put(
                "content",
                JSONArray().put(JSONObject().put("type", "text").put("text", "body")),
            ),
        )
        call = ChatLiveTools.reduce(call, success, 1_200L) ?: error("success keeps the call")

        val late = event(
            "session.tool.progress",
            data().put("metadata", JSONObject().put("shellID", "sh_late").put("status", "running")),
        )
        val after = ChatLiveTools.reduce(call, late, 1_300L) ?: error("settled call stays")
        assertEquals("completed", after.status)
        assertEquals(1_200L, after.completedAt)
        assertNull(after.shellID)
    }

    @Test
    fun inputAfterTheCallIsIgnored() {
        var call = ChatLiveTools.reduce(null, started(), 1_000L) ?: error("start")
        call = ChatLiveTools.reduce(
            call,
            event("session.tool.called", data().put("input", JSONObject().put("command", "ls"))),
            1_100L,
        ) ?: error("called")
        val before = call.inputJson
        call = ChatLiveTools.reduce(
            call,
            event("session.tool.input.delta", data().put("delta", "garbage")),
            1_200L,
        ) ?: error("delta")
        assertEquals(before, call.inputJson)
        assertEquals("running", call.status)
    }

    @Test
    fun aDeltaDoesNotExtendAnAlreadyParsedInput() {
        val parsed = ToolCallData(
            id = "tool_1",
            name = "shell",
            status = "streaming",
            inputJson = "{\n  \"command\": \"ls\"\n}",
            output = "",
            error = null,
            errorType = null,
            subtitle = "",
            subject = null,
            patches = emptyList(),
            todos = emptyList(),
            startedAt = 1_000L,
            completedAt = 0L,
            metadataJson = null,
        )
        val after = ChatLiveTools.reduce(
            parsed,
            event("session.tool.input.delta", data().put("delta", "garbage")),
            1_100L,
        ) ?: error("delta keeps the call")
        assertEquals(parsed.inputJson, after.inputJson)
        assertEquals("streaming", after.status)
    }

    @Test
    fun failureKeepsThePartialOutputAndError() {
        var call = ChatLiveTools.reduce(null, started(), 1_000L) ?: error("start")
        call = ChatLiveTools.reduce(
            call,
            event("session.tool.called", data().put("input", JSONObject().put("command", "false"))),
            1_100L,
        ) ?: error("called")
        call = ChatLiveTools.reduce(
            call,
            event(
                "session.tool.failed",
                data()
                    .put(
                        "error",
                        JSONObject().put("type", "permission.rejected").put("message", "no"),
                    )
                    .put(
                        "content",
                        JSONArray().put(JSONObject().put("type", "text").put("text", "partial")),
                    ),
            ),
            1_200L,
        ) ?: error("failed")
        assertEquals("error", call.status)
        assertEquals("no", call.error)
        assertEquals("permission.rejected", call.errorType)
        assertEquals("partial", call.output)
        assertEquals(1_200L, call.completedAt)
        assertTrue(call.failed)
    }

    @Test
    fun mergeReplacesDurableRowsAndInsertsNewOnesInMessageOrder() {
        val durable = listOf(
            ChatRow.Assistant("msg_1-text-0", "hello", 0L, false),
            ChatRow.Assistant("msg_2-text-0", "later", 0L, false),
        )
        val live = linkedMapOf(
            "msg_1-tool-t1" to shellCall("t1", "streaming"),
            "msg_2-tool-t2" to shellCall("t2", "running"),
        )
        val merged = ChatLiveTools.merge(durable, live)
        assertEquals(4, merged.size)
        assertEquals("msg_1-text-0", merged[0].key)
        assertEquals("msg_1-tool-t1", merged[1].key)
        assertEquals("msg_2-text-0", merged[2].key)
        assertEquals("msg_2-tool-t2", merged[3].key)

        val withDurableTool = durable + ChatRow.Tool("msg_1-tool-t1", shellCall("t1", "completed"))
        val replaced = ChatLiveTools.merge(
            withDurableTool,
            mapOf("msg_1-tool-t1" to shellCall("t1", "running")),
        )
        val tool = replaced.filterIsInstance<ChatRow.Tool>().single()
        assertEquals("running", tool.call.status)
    }

    @Test
    fun mergeKeepsAMissingToolMessageAboveTheAnswerThatFollowedIt() {
        val durable = listOf(
            ChatRow.Assistant("msg_010-text-0", "trước khi chạy", 0L, false),
            ChatRow.Assistant("msg_030-text-0", "câu trả lời", 0L, false),
        )
        val merged = ChatLiveTools.merge(
            durable,
            linkedMapOf("msg_020-tool-t1" to shellCall("t1", "running")),
        )
        assertEquals(
            listOf("msg_010-text-0", "msg_020-tool-t1", "msg_030-text-0"),
            merged.map { it.key },
        )
    }

    @Test
    fun mergeAppendsAMissingToolWhenNoLaterMessageExistsYet() {
        val durable = listOf(ChatRow.Assistant("msg_010-text-0", "trước khi chạy", 0L, false))
        val merged = ChatLiveTools.merge(
            durable,
            linkedMapOf("msg_020-tool-t1" to shellCall("t1", "running")),
        )
        assertEquals(listOf("msg_010-text-0", "msg_020-tool-t1"), merged.map { it.key })
    }

    private fun shellCall(id: String, status: String): ToolCallData = ToolCallData(
        id = id,
        name = "shell",
        status = status,
        inputJson = "",
        output = "",
        error = null,
        errorType = null,
        subtitle = "",
        subject = null,
        patches = emptyList(),
        todos = emptyList(),
        startedAt = 0L,
        completedAt = 0L,
        metadataJson = null,
    )
}
