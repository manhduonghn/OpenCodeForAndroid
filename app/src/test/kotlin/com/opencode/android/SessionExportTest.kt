package com.opencode.android

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionExportTest {

    private fun transfer(): JSONObject = JSONObject()
        .put(
            "info",
            JSONObject()
                .put("id", "ses_1")
                .put("title", "Fix the bug"),
        )
        .put(
            "messages",
            JSONArray()
                .put(JSONObject().put("type", "user").put("text", "hello"))
                .put(
                    JSONObject()
                        .put("type", "assistant")
                        .put(
                            "content",
                            JSONArray()
                                .put(JSONObject().put("type", "text").put("text", "hi there"))
                                .put(
                                    JSONObject()
                                        .put("type", "tool")
                                        .put("name", "bash")
                                        .put(
                                            "state",
                                            JSONObject()
                                                .put("status", "completed")
                                                .put("input", JSONObject().put("command", "ls"))
                                                .put(
                                                    "content",
                                                    JSONArray().put(
                                                        JSONObject()
                                                            .put("type", "text")
                                                            .put("text", "file.kt"),
                                                    ),
                                                ),
                                        ),
                                ),
                        ),
                )
                .put(
                    JSONObject()
                        .put("type", "shell")
                        .put("command", "pwd")
                        .put("output", JSONObject().put("output", "/tmp")),
                ),
        )

    @Test
    fun markdownKeepsTheTranscriptShape() {
        val markdown = sessionExportMarkdown(JSONObject().put("data", transfer()))
        assertTrue(markdown.startsWith("# Fix the bug"))
        assertTrue(markdown.contains("**Session ID:** ses_1"))
        assertTrue(markdown.contains("## User\n\nhello"))
        assertTrue(markdown.contains("## Assistant"))
        assertTrue(markdown.contains("hi there"))
        assertTrue(markdown.contains("**Tool: bash**"))
        assertTrue(markdown.contains("\"command\":\"ls\""))
        assertTrue(markdown.contains("file.kt"))
        assertTrue(markdown.contains("## Shell"))
        assertTrue(markdown.contains("$ pwd"))
        assertTrue(markdown.contains("/tmp"))
    }

    @Test
    fun jsonExportUnwrapsTheDataEnvelope() {
        val json = sessionExportJson(JSONObject().put("data", transfer()))
        val parsed = JSONObject(json)
        assertTrue(parsed.has("messages"))
        assertFalse(parsed.has("data"))
    }

    @Test
    fun fileNamesAreSafeForTheShareSheet() {
        assertEquals("a b c d.md", sessionExportFileName("a/b:c  d", "md"))
        assertEquals("Session.json", sessionExportFileName("   ", "json"))
        val long = sessionExportFileName("x".repeat(200), "md")
        assertTrue(long.length <= 83)
        assertTrue(long.endsWith(".md"))
    }
}
