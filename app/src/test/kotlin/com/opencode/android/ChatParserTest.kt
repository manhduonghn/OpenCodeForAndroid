package com.opencode.android

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatParserTest {

    private fun page(vararg messages: JSONObject): ChatPage =
        ChatParser.parseMessages(JSONObject().put("data", JSONArray().also { array ->
            messages.forEach { array.put(it) }
        }))

    @Test
    fun assistantUsageLandsOnTheLastTextPart() {
        val message = JSONObject()
            .put("id", "msg_1")
            .put("type", "assistant")
            .put("agent", "build")
            .put(
                "time",
                JSONObject().put("created", 1_000L).put("completed", 3_000L),
            )
            .put(
                "model",
                JSONObject().put("id", "claude").put("providerID", "anthropic"),
            )
            .put(
                "tokens",
                JSONObject()
                    .put("input", 100.0)
                    .put("output", 20.0)
                    .put("reasoning", 5.0)
                    .put(
                        "cache",
                        JSONObject().put("read", 10.0).put("write", 2.0),
                    ),
            )
            .put("cost", 0.0123)
            .put(
                "content",
                JSONArray()
                    .put(JSONObject().put("type", "text").put("text", "Xin chào"))
                    .put(JSONObject().put("type", "reasoning").put("text", "Nghĩ"))
                    .put(
                        JSONObject()
                            .put("type", "tool")
                            .put("id", "tool1")
                            .put("name", "read")
                            .put(
                                "state",
                                JSONObject()
                                    .put("status", "completed")
                                    .put("input", JSONObject().put("path", "/tmp/a.kt"))
                                    .put(
                                        "content",
                                        JSONArray().put(
                                            JSONObject()
                                                .put("type", "text")
                                                .put("text", "file body"),
                                        ),
                                    ),
                            ),
                    ),
            )

        val rows = page(message).rows
        assertEquals(3, rows.size)
        val assistant = rows.filterIsInstance<ChatRow.Assistant>().single()
        assertEquals("anthropic/claude", assistant.model)
        assertEquals("build", assistant.agent)
        assertEquals(2_000L, assistant.durationMs)
        assertEquals(137L, assistant.tokens?.total)
        assertEquals(0.0123, assistant.cost ?: 0.0, 0.0001)
        val tool = rows.filterIsInstance<ChatRow.Tool>().single()
        assertEquals("read", tool.call.name)
        assertEquals("file body", tool.call.output)
    }

    @Test
    fun toolErrorAsAStringIsKept() {
        val message = JSONObject()
            .put("id", "msg_2")
            .put("type", "assistant")
            .put(
                "content",
                JSONArray().put(
                    JSONObject()
                        .put("type", "tool")
                        .put("id", "tool2")
                        .put("name", "shell")
                        .put(
                            "state",
                            JSONObject()
                                .put("status", "error")
                                .put("error", "boom"),
                        ),
                ),
            )

        val tool = page(message).rows.filterIsInstance<ChatRow.Tool>().single()
        assertTrue(tool.call.failed)
        assertEquals("boom", tool.call.error)
    }

    @Test
    fun userMessageShowsDisplayTextAndAttachmentNames() {
        val message = JSONObject()
            .put("id", "msg_3")
            .put("type", "user")
            .put("text", "Xin chào\nAttached file: `a.kt`")
            .put(
                "metadata",
                JSONObject()
                    .put("displayText", "Xin chào")
                    .put(
                        "attachments",
                        JSONArray().put(
                            JSONObject()
                                .put("name", "a.kt")
                                .put("mime", "text/plain")
                                .put("path", "a.kt"),
                        ),
                    ),
            )
            .put("files", JSONArray().put(JSONObject().put("name", "a.kt")))

        val user = page(message).rows.filterIsInstance<ChatRow.User>().single()
        assertEquals("Xin chào", user.text)
        assertEquals(listOf("a.kt"), user.attachments)
    }

    @Test
    fun referenceLinesAreStrippedWhenNoDisplayTextExists() {
        val message = JSONObject()
            .put("id", "msg_4")
            .put("type", "user")
            .put("text", "Xin chào\nAttached file: `a.kt`")
            .put(
                "metadata",
                JSONObject().put(
                    "attachments",
                    JSONArray().put(
                        JSONObject()
                            .put("name", "a.kt")
                            .put("mime", "text/plain")
                            .put("path", "a.kt"),
                    ),
                ),
            )

        val user = page(message).rows.filterIsInstance<ChatRow.User>().single()
        assertEquals("Xin chào", user.text)
    }

    @Test
    fun compactionErrorObjectIsShown() {
        val message = JSONObject()
            .put("id", "msg_5")
            .put("type", "compaction")
            .put("status", "failed")
            .put("error", JSONObject().put("message", "hết ngữ cảnh"))

        val note = page(message).rows.filterIsInstance<ChatRow.Note>().single()
        assertTrue(note.isError)
        assertEquals("hết ngữ cảnh", note.text)
    }

    @Test
    fun questionToolKeepsPromptsAndAnswers() {
        val message = JSONObject()
            .put("id", "msg_7")
            .put("type", "assistant")
            .put(
                "content",
                JSONArray().put(
                    JSONObject()
                        .put("type", "tool")
                        .put("id", "tool3")
                        .put("name", "question")
                        .put(
                            "state",
                            JSONObject()
                                .put("status", "completed")
                                .put(
                                    "input",
                                    JSONObject().put(
                                        "questions",
                                        JSONArray()
                                            .put(
                                                JSONObject()
                                                    .put("header", "Database")
                                                    .put(
                                                        "question",
                                                        "Which database should I use?",
                                                    ),
                                            )
                                            .put(
                                                JSONObject()
                                                    .put("header", "Cache")
                                                    .put("question", "Enable the cache?"),
                                            ),
                                    ),
                                )
                                .put(
                                    "metadata",
                                    JSONObject().put(
                                        "answers",
                                        JSONArray()
                                            .put(JSONArray().put("PostgreSQL"))
                                            .put(JSONArray().put("yes")),
                                    ),
                                ),
                        ),
                ),
            )

        val tool = page(message).rows.filterIsInstance<ChatRow.Tool>().single()
        assertTrue(tool.call.isQuestion)
        assertEquals("Câu hỏi", tool.call.displayName)
        assertEquals(
            listOf("Which database should I use?", "Enable the cache?"),
            tool.call.questions.map { it.question },
        )
        assertEquals(listOf("Database", "Cache"), tool.call.questions.map { it.header })
        assertEquals(listOf(listOf("PostgreSQL"), listOf("yes")), tool.call.questionAnswers)
    }

    @Test
    fun subagentToolRemembersItsChildSession() {
        val message = JSONObject()
            .put("id", "msg_task")
            .put("type", "assistant")
            .put(
                "content",
                JSONArray().put(
                    JSONObject()
                        .put("type", "tool")
                        .put("id", "tool_task")
                        .put("name", "task")
                        .put(
                            "state",
                            JSONObject()
                                .put("status", "completed")
                                .put("input", JSONObject().put("description", "Review the parser"))
                                .put("metadata", JSONObject().put("sessionID", "ses_child")),
                        ),
                ),
            )

        val tool = page(message).rows.filterIsInstance<ChatRow.Tool>().single()
        assertEquals("ses_child", tool.call.sessionID)
    }

    @Test
    fun retryBecomesItsOwnNotice() {
        val message = JSONObject()
            .put("id", "msg_6")
            .put("type", "assistant")
            .put(
                "retry",
                JSONObject()
                    .put("attempt", 2)
                    .put("error", JSONObject().put("type", "timeout").put("message", "slow")),
            )

        val note = page(message).rows.filterIsInstance<ChatRow.Note>().single()
        assertEquals("Thử lại lần 2", note.title)
        assertTrue(note.text.contains("slow"))
    }
}
