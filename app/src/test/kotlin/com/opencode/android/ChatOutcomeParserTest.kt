package com.opencode.android

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatOutcomeParserTest {

    @Test
    fun `a normal reply becomes a completed turn with a preview`() {
        val root = JSONObject(
            """
            {"data":[
              {"type":"idle","outcome":"succeeded"},
              {"type":"assistant","content":[
                {"type":"text","text":"Đã sửa xong tệp."},
                {"type":"text","text":"Chạy lại test để xác nhận."}
              ]}
            ]}
            """.trimIndent(),
        )
        val outcome = ChatOutcomeParser.parse(root)
        assertEquals(ChatTurnOutcome.Kind.COMPLETED, outcome?.kind)
        assertEquals("Đã sửa xong tệp. Chạy lại test để xác nhận.", outcome?.detail)
    }

    @Test
    fun `a rate limit error is reported as limited`() {
        val root = JSONObject(
            """
            {"data":[{"type":"assistant","error":{
              "type":"APIError",
              "message":"429 Too Many Requests: rate limit exceeded"
            }}]}
            """.trimIndent(),
        )
        val outcome = ChatOutcomeParser.parse(root)
        assertEquals(ChatTurnOutcome.Kind.RATE_LIMITED, outcome?.kind)
        assertEquals("APIError", outcome?.errorType)
        assertTrue(outcome?.detail.orEmpty().contains("429"))
    }

    @Test
    fun `a quota message from the idle note is still a rate limit`() {
        val root = JSONObject(
            """
            {"data":[{"type":"idle","outcome":"failed","error":{
              "type":"provider",
              "message":"You have exceeded your current quota"
            }}]}
            """.trimIndent(),
        )
        assertEquals(ChatTurnOutcome.Kind.RATE_LIMITED, ChatOutcomeParser.parse(root)?.kind)
    }

    @Test
    fun `a provider connection failure is classified separately`() {
        val root = JSONObject(
            """
            {"data":[{"type":"idle","outcome":"failed","error":{
              "type":"provider",
              "message":"fetch failed: connection refused"
            }}]}
            """.trimIndent(),
        )
        assertEquals(ChatTurnOutcome.Kind.CONNECTION, ChatOutcomeParser.parse(root)?.kind)
    }

    @Test
    fun `a retry error is used when the assistant message has no direct error`() {
        val root = JSONObject(
            """
            {"data":[{"type":"assistant","retry":{"attempt":2,"error":{
              "type":"rate_limit",
              "message":"usage limit reached"
            }}}]}
            """.trimIndent(),
        )
        assertEquals(ChatTurnOutcome.Kind.RATE_LIMITED, ChatOutcomeParser.parse(root)?.kind)
    }

    @Test
    fun `a stale retry error does not hide a successful idle outcome`() {
        val root = JSONObject(
            """
            {"data":[
              {"type":"idle","outcome":"succeeded"},
              {"type":"assistant","content":[{"type":"text","text":"Xong."}],
               "retry":{"attempt":2,"error":{"type":"rate_limit","message":"usage limit reached"}}}
            ]}
            """.trimIndent(),
        )
        val outcome = ChatOutcomeParser.parse(root)
        assertEquals(ChatTurnOutcome.Kind.COMPLETED, outcome?.kind)
        assertEquals("Xong.", outcome?.detail)
    }

    @Test
    fun `the native name and data message shape is understood`() {
        val root = JSONObject(
            """
            {"data":[{"type":"assistant","error":{
              "name":"APIError",
              "data":{"message":"quota exceeded for this month","statusCode":429}
            }}]}
            """.trimIndent(),
        )
        val outcome = ChatOutcomeParser.parse(root)
        assertEquals(ChatTurnOutcome.Kind.RATE_LIMITED, outcome?.kind)
        assertEquals("APIError", outcome?.errorType)
        assertTrue(outcome?.detail.orEmpty().contains("quota"))
    }

    @Test
    fun `a status code classifies an otherwise empty error`() {
        val root = JSONObject(
            """{"data":[{"type":"assistant","error":{"name":"APIError","data":{"statusCode":429}}}]}""",
        )
        assertEquals(ChatTurnOutcome.Kind.RATE_LIMITED, ChatOutcomeParser.parse(root)?.kind)
    }

    @Test
    fun `an interrupted turn stays silent`() {
        val root = JSONObject(
            """
            {"data":[{"type":"assistant","error":{
              "type":"aborted",
              "message":"The operation was aborted by the user"
            }}]}
            """.trimIndent(),
        )
        assertEquals(ChatTurnOutcome.Kind.ABORTED, ChatOutcomeParser.parse(root)?.kind)
    }

    @Test
    fun `an unknown failure is generic instead of successful`() {
        val root = JSONObject(
            """
            {"data":[{"type":"assistant","error":{
              "type":"unknown",
              "message":"Model produced invalid output"
            }}]}
            """.trimIndent(),
        )
        assertEquals(ChatTurnOutcome.Kind.FAILED, ChatOutcomeParser.parse(root)?.kind)
    }

    @Test
    fun `an abort type without a message stays silent`() {
        val root = JSONObject(
            """{"data":[{"type":"assistant","error":{"type":"MessageAbortedError"}}]}""",
        )
        assertEquals(ChatTurnOutcome.Kind.ABORTED, ChatOutcomeParser.parse(root)?.kind)
    }

    @Test
    fun `a connection abort is still a connection error`() {
        val root = JSONObject(
            """
            {"data":[{"type":"assistant","error":{
              "type":"ConnectionAbortedError",
              "message":"connection aborted by the peer"
            }}]}
            """.trimIndent(),
        )
        assertEquals(ChatTurnOutcome.Kind.CONNECTION, ChatOutcomeParser.parse(root)?.kind)
    }

    @Test
    fun `a failed idle outcome without an error object is still a failure`() {
        val root = JSONObject(
            """{"data":[{"type":"idle","outcome":"failed"}]}""",
        )
        val outcome = ChatOutcomeParser.parse(root)
        assertEquals(ChatTurnOutcome.Kind.FAILED, outcome?.kind)
        assertEquals("failed", outcome?.detail)
    }

    @Test
    fun `an empty payload has no outcome`() {
        assertNull(ChatOutcomeParser.parse(JSONObject("""{"data":[]}""")))
        assertNull(ChatOutcomeParser.parse(JSONObject("{}")))
    }

    @Test
    fun `an aborted idle outcome is silent`() {
        val root = JSONObject("""{"data":[{"type":"idle","outcome":"cancelled"}]}""")
        assertEquals(ChatTurnOutcome.Kind.ABORTED, ChatOutcomeParser.parse(root)?.kind)
    }
}
