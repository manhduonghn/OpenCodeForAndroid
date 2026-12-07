package com.opencode.android

import org.json.JSONObject

/** A shell the transcript is still running, named by the command that started it. */
data class RunningShell(
    val shellID: String,
    val command: String,
    val startedAt: Long,
)

/**
 * The running shells behind the floating activity pill and its output sheet.
 *
 * A shell tool can outlive its row: a background command keeps writing after the assistant moved
 * on, and the row may be grouped or scrolled away. The live overlay is newer than a REST page, so
 * it can both add a call the page has not read yet and settle one the page still calls running.
 */
object ChatShells {

    /** The running shells in [rows] and [live], newest first. */
    fun collect(
        rows: List<ChatRow>,
        live: Map<String, ToolCallData>,
        finished: Set<String>,
    ): List<RunningShell> {
        val found = LinkedHashMap<String, RunningShell>()

        fun shellIDOf(call: ToolCallData): String? {
            val shellID = call.shellID ?: return null
            if (shellID in finished) return null
            if (!call.running && call.shellStatus != "running") return null
            return shellID
        }

        fun put(call: ToolCallData) {
            val shellID = shellIDOf(call) ?: return
            found[shellID] = RunningShell(
                shellID = shellID,
                command = command(call),
                startedAt = call.startedAt,
            )
        }

        rows.forEach { if (it is ChatRow.Tool) put(it.call) }
        for (call in live.values) {
            val shellID = call.shellID ?: continue
            // A settled overlay removes a row REST has not caught up with.
            if (shellIDOf(call) == null) found.remove(shellID) else put(call)
        }
        return found.values.sortedByDescending { it.startedAt }
    }

    /** The command a shell tool started, preferring the full input over the one-line subtitle. */
    fun command(call: ToolCallData): String {
        val fromInput = runCatching {
            JSONObject(call.inputJson).optString("command", "")
        }.getOrDefault("")
        return fromInput.ifBlank { call.subtitle }.ifBlank { call.subject.orEmpty() }.trim()
    }
}
