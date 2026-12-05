package com.opencode.android

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FormParserTest {

    private fun request(
        fields: JSONArray,
        metadata: JSONObject? = null,
        sessionID: String = "ses_1",
    ): FormRequest {
        val item = JSONObject()
            .put("id", "frm_1")
            .put("sessionID", sessionID)
            .put("title", "Chọn một cơ sở dữ liệu")
            .put("fields", fields)
        if (metadata != null) item.put("metadata", metadata)
        val root = JSONObject().put("data", JSONArray().put(item))
        return ChatParser.parseForms(root).single()
    }

    @Test
    fun aQuestionKeepsItsOptionsInOrder() {
        val form = request(
            JSONArray().put(
                JSONObject()
                    .put("key", "db")
                    .put("type", "string")
                    .put("title", "Cơ sở dữ liệu")
                    .put("required", true)
                    .put("custom", true)
                    .put("pattern", "^[a-z]+$")
                    .put(
                        "options",
                        JSONArray()
                            .put(
                                JSONObject()
                                    .put("value", "pg")
                                    .put("label", "PostgreSQL")
                                    .put("description", "Máy chủ quan hệ"),
                            )
                            .put(JSONObject().put("value", "sqlite").put("label", "SQLite")),
                    ),
            ),
            metadata = JSONObject().put("kind", "question"),
        )

        assertTrue(form.isQuestion)
        val field = form.fields.single()
        assertEquals("db", field.key)
        assertEquals("Cơ sở dữ liệu", field.title)
        assertTrue(field.required)
        assertTrue(field.custom)
        assertEquals("^[a-z]+$", field.pattern)
        assertEquals(listOf("pg", "sqlite"), field.options.map { it.value })
        assertEquals(listOf("PostgreSQL", "SQLite"), field.options.map { it.label })
        assertEquals("Máy chủ quan hệ", field.options.first().description)
    }

    @Test
    fun aPlainFormIsNotAQuestion() {
        val form = request(
            JSONArray().put(
                JSONObject()
                    .put("key", "confirm")
                    .put("type", "boolean")
                    .put("title", "Tiếp tục?"),
            ),
        )

        assertFalse(form.isQuestion)
        assertEquals("boolean", form.fields.single().type)
    }

    @Test
    fun conditionalFieldsCarryTheirWhenGuards() {
        val form = request(
            JSONArray()
                .put(
                    JSONObject()
                        .put("key", "mode")
                        .put("type", "string")
                        .put("title", "Chế độ")
                        .put(
                            "options",
                            JSONArray()
                                .put(JSONObject().put("value", "custom").put("label", "Tuỳ chỉnh"))
                                .put(JSONObject().put("value", "auto").put("label", "Tự động")),
                        ),
                )
                .put(
                    JSONObject()
                        .put("key", "command")
                        .put("type", "string")
                        .put("title", "Lệnh")
                        .put(
                            "when",
                            JSONArray().put(
                                JSONObject()
                                    .put("key", "mode")
                                    .put("op", "eq")
                                    .put("value", "custom"),
                            ),
                        ),
                )
                .put(
                    JSONObject()
                        .put("key", "note")
                        .put("type", "string")
                        .put("title", "Ghi chú")
                        .put(
                            "when",
                            JSONArray().put(
                                JSONObject()
                                    .put("key", "mode")
                                    .put("op", "neq")
                                    .put("value", "auto"),
                            ),
                        ),
                ),
        )

        val command = form.fields[1]
        val condition = command.conditions.single()
        assertEquals("mode", condition.key)
        assertEquals("eq", condition.op)
        assertTrue(condition.matches("custom"))
        assertFalse(condition.matches("auto"))
        assertFalse(condition.matches(null))

        val note = form.fields[2].conditions.single()
        assertFalse(note.matches("auto"))
        assertTrue(note.matches("custom"))
        assertFalse(note.matches(JSONArray().put("custom").put("auto")))
        assertTrue(note.matches(JSONArray().put("custom")))
    }

    @Test
    fun multiselectAndDefaultsAreParsed() {
        val form = request(
            JSONArray().put(
                JSONObject()
                    .put("key", "tags")
                    .put("type", "multiselect")
                    .put("title", "Nhãn")
                    .put("minItems", 1)
                    .put("maxItems", 3)
                    .put(
                        "options",
                        JSONArray()
                            .put(JSONObject().put("value", "a").put("label", "A"))
                            .put(JSONObject().put("value", "b").put("label", "B")),
                    ),
            ).put(
                JSONObject()
                    .put("key", "port")
                    .put("type", "integer")
                    .put("title", "Cổng")
                    .put("default", 8080),
            ),
            sessionID = "global",
        )

        assertEquals("global", form.sessionID)
        val tags = form.fields[0]
        assertEquals("multiselect", tags.type)
        assertEquals(1, tags.minItems ?: 0)
        assertEquals(3, tags.maxItems ?: 0)
        assertEquals(listOf("a", "b"), tags.options.map { it.value })
        val port = form.fields[1]
        assertEquals(8080.0, port.defaultNumber ?: 0.0, 0.0)
    }
}
