package com.opencode.android

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatShellsTest {

    private fun call(
        key: String = "tool_1",
        shellID: String? = "sh_1",
        status: String = "running",
        shellStatus: String? = "running",
        command: String = "npm run dev",
        startedAt: Long = 1L,
    ) = ChatRow.Tool(
        key,
        ToolCallData(
            id = key,
            name = "shell",
            status = status,
            inputJson = JSONObject().put("command", command).toString(),
            output = "",
            error = null,
            errorType = null,
            subtitle = command.lineSequence().first(),
            subject = command.lineSequence().first(),
            patches = emptyList(),
            todos = emptyList(),
            startedAt = startedAt,
            completedAt = 0L,
            metadataJson = null,
            shellID = shellID,
            shellStatus = shellStatus,
        ),
    )

    @Test
    fun aRunningShellKeepsTheCommandItStarted() {
        val shells = ChatShells.collect(listOf(call()), emptyMap(), emptySet())
        assertEquals(1, shells.size)
        assertEquals("sh_1", shells.single().shellID)
        assertEquals("npm run dev", shells.single().command)
    }

    @Test
    fun aSettledLiveOverlayHidesAStaleRestRow() {
        val live = mapOf(
            "tool_1" to call(status = "completed", shellStatus = null).call,
        )
        assertTrue(ChatShells.collect(listOf(call()), live, emptySet()).isEmpty())
    }

    @Test
    fun aFinishedShellNeverComesBack() {
        assertTrue(ChatShells.collect(listOf(call()), emptyMap(), setOf("sh_1")).isEmpty())
    }

    @Test
    fun aBackgroundShellOutlivesItsSettledTool() {
        val shells = ChatShells.collect(
            listOf(call(status = "completed", shellStatus = "running")),
            emptyMap(),
            emptySet(),
        )
        assertEquals(1, shells.size)
    }

    @Test
    fun theNewestRunNamesTheShellAndComesFirst() {
        val shells = ChatShells.collect(
            listOf(
                call(key = "a", shellID = "sh_1", command = "first", startedAt = 10L),
                call(key = "b", shellID = "sh_1", command = "second", startedAt = 20L),
                call(key = "c", shellID = "sh_2", command = "other", startedAt = 15L),
            ),
            emptyMap(),
            emptySet(),
        )
        assertEquals(listOf("sh_1", "sh_2"), shells.map { it.shellID })
        assertEquals("second", shells.first().command)
    }

    @Test
    fun theFullCommandWinsAndRawInputFallsBackToTheSubtitle() {
        val full = call(command = "npm ci\nnpm run dev")
        assertEquals("npm ci\nnpm run dev", ChatShells.command(full.call))

        val raw = call().call.copy(inputJson = "{\"command\": \"git")
        assertEquals("npm run dev", ChatShells.command(raw))
    }
}
