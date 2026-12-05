package com.opencode.android

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PendingInputTest {

    private fun inbox(vararg items: JSONObject): JSONObject =
        JSONObject().put("data", JSONArray().apply { items.forEach { put(it) } })

    @Test
    fun queuedAndSteeringPromptsAreKept() {
        val parsed = ChatParser.parsePendingInputs(
            inbox(
                JSONObject()
                    .put("id", "in_1")
                    .put("type", "prompt")
                    .put("delivery", "queue")
                    .put("payload", JSONObject().put("text", "later please")),
                JSONObject()
                    .put("id", "in_2")
                    .put("type", "prompt")
                    .put(
                        "payload",
                        JSONObject()
                            .put("text", "model text")
                            .put(
                                "metadata",
                                JSONObject().put("displayText", "shown text"),
                            ),
                    ),
            ),
        )
        assertEquals(2, parsed.size)
        assertEquals("in_1", parsed[0].id)
        assertEquals("queue", parsed[0].delivery)
        assertEquals("later please", parsed[0].text)
        // A missing delivery defaults to steering, and metadata display text wins over model text.
        assertEquals("steer", parsed[1].delivery)
        assertEquals("shown text", parsed[1].text)
    }

    @Test
    fun transientRowsAreSkipped() {
        val parsed = ChatParser.parsePendingInputs(
            inbox(
                JSONObject().put("id", "in_move").put("type", "move"),
                JSONObject().put("id", "in_note").put("type", "synthetic"),
                JSONObject().put("id", "in_empty").put("type", "prompt")
                    .put("payload", JSONObject().put("text", "  ")),
                JSONObject().put("type", "prompt").put("payload", JSONObject().put("text", "no id")),
            ),
        )
        assertTrue(parsed.isEmpty())
    }

    @Test
    fun compactionIsMarkedButNotShownAsAPrompt() {
        val parsed = ChatParser.parsePendingInputs(
            inbox(
                JSONObject()
                    .put("id", "in_compact")
                    .put("type", "compaction")
                    .put("delivery", "queue"),
            ),
        )
        assertEquals(1, parsed.size)
        assertTrue(parsed[0].isCompaction)
        assertFalse(parsed[0].text.isNotBlank())
    }
}
