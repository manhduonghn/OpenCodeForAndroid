package com.opencode.android

import org.json.JSONArray
import org.json.JSONObject

/**
 * One payload from the server's live `session.tool.*` event family.
 *
 * The native transcript normally rebuilds its rows from REST. While a tool streams, those rows lag
 * behind: input arrives token by token, the call starts, progress metadata names its shell, and a
 * long command writes output continuously. These events carry the same fields the REST state has,
 * so folding them into a [ToolCallData] keeps a running card moving without waiting for the next
 * transcript read.
 */
internal data class LiveToolEvent(
    val kind: Kind,
    val sessionID: String,
    val messageID: String,
    val toolID: String,
    val name: String? = null,
    val delta: String? = null,
    val text: String? = null,
    val input: Any? = null,
    val content: List<String> = emptyList(),
    val metadata: JSONObject? = null,
    val error: String? = null,
    val errorType: String? = null,
) {
    enum class Kind { INPUT_STARTED, INPUT_DELTA, INPUT_ENDED, CALLED, PROGRESS, SUCCESS, FAILED }

    /** The same key REST parsing uses, so live and durable rows reconcile one-to-one. */
    val key: String get() = "$messageID-tool-$toolID"

    val shellID: String? get() = metadata?.optString("shellID", "")?.takeIf { it.isNotBlank() }
    val shellStatus: String? get() = metadata?.optString("status", "")?.takeIf { it.isNotBlank() }
}

internal object ChatLiveTools {

    /** Raw events the native chat projects directly instead of scheduling a full replay. */
    fun parse(type: String, data: JSONObject?): LiveToolEvent? {
        if (data == null) return null
        val kind = when (type) {
            "session.tool.input.started" -> LiveToolEvent.Kind.INPUT_STARTED
            "session.tool.input.delta" -> LiveToolEvent.Kind.INPUT_DELTA
            "session.tool.input.ended" -> LiveToolEvent.Kind.INPUT_ENDED
            "session.tool.called" -> LiveToolEvent.Kind.CALLED
            "session.tool.progress" -> LiveToolEvent.Kind.PROGRESS
            "session.tool.success" -> LiveToolEvent.Kind.SUCCESS
            "session.tool.failed" -> LiveToolEvent.Kind.FAILED
            else -> return null
        }
        val sessionID = data.optString("sessionID", "").takeIf { it.isNotBlank() } ?: return null
        val messageID = data.optString("assistantMessageID", "").takeIf { it.isNotBlank() } ?: return null
        val toolID = data.optString("id", "").takeIf { it.isNotBlank() } ?: return null
        val error = data.optJSONObject("error")
        val rawError = data.opt("error")
        return LiveToolEvent(
            kind = kind,
            sessionID = sessionID,
            messageID = messageID,
            toolID = toolID,
            name = data.optString("name", "").takeIf { it.isNotBlank() },
            delta = data.optString("delta", ""),
            text = data.optString("text", ""),
            input = data.opt("input")?.takeIf { it != JSONObject.NULL },
            content = textContent(data.optJSONArray("content")),
            metadata = data.optJSONObject("metadata"),
            error = error?.optString("message", "")?.takeIf { it.isNotBlank() }
                ?: (rawError as? String)?.takeIf { it.isNotBlank() },
            errorType = error?.optString("type", "")?.takeIf { it.isNotBlank() },
        )
    }

    /**
     * Folds [event] into the current call. Null means the row does not exist yet and the caller
     * should let a REST read create it; an event never invents a name it did not receive.
     */
    fun reduce(existing: ToolCallData?, event: LiveToolEvent, now: Long): ToolCallData? {
        val base = existing ?: newStreamingCall(event, now) ?: return null
        return when (event.kind) {
            LiveToolEvent.Kind.INPUT_STARTED ->
                if (base.status != "streaming") base else base.copy(
                    name = event.name ?: base.name,
                    status = "streaming",
                    startedAt = base.startedAt.takeIf { it > 0L } ?: now,
                )

            // Input is writable only while the call is still streaming its arguments. Once the
            // final call arrives, a late delta must not corrupt the parsed input. A transcript
            // read can also hand us a complete JSON object, which a delta must extend as text.
            LiveToolEvent.Kind.INPUT_DELTA ->
                if (base.status != "streaming" || isCompleteJson(base.inputJson)) base else base.copy(
                    inputJson = base.inputJson + (event.delta ?: ""),
                )

            LiveToolEvent.Kind.INPUT_ENDED ->
                if (base.status != "streaming") base else base.copy(
                    inputJson = event.text?.takeIf { it.isNotBlank() } ?: base.inputJson,
                )

            LiveToolEvent.Kind.CALLED ->
                if (base.status != "streaming") base else fromState(
                    base = base,
                    event = event,
                    status = "running",
                    input = event.input ?: reconstructInput(base),
                    output = base.output,
                    now = now,
                )

            // Progress may name the shell and update metadata, but a settled call stays settled and
            // never loses the output a shell capture already appended. It also leaves the input
            // exactly as the call event wrote it.
            LiveToolEvent.Kind.PROGRESS ->
                if (base.status != "running" && base.status != "streaming") {
                    base
                } else {
                    fromState(
                        base = base,
                        event = event,
                        status = "running",
                        input = reconstructInput(base),
                        output = base.output,
                        now = now,
                    ).copy(inputJson = base.inputJson)
                }

            LiveToolEvent.Kind.SUCCESS -> fromState(
                base = base,
                event = event,
                status = "completed",
                input = reconstructInput(base),
                output = event.content.joinToString("\n").ifEmpty { base.output },
                error = null,
                errorType = null,
                now = now,
            )

            LiveToolEvent.Kind.FAILED -> fromState(
                base = base,
                event = event,
                status = "error",
                input = reconstructInput(base),
                output = event.content.joinToString("\n").ifEmpty { base.output },
                error = event.error,
                errorType = event.errorType,
                now = now,
            )
        }
    }

    /**
     * Reconciles durable rows with live ones. A live call replaces the REST row with the same key;
     * an unseen call is placed after the rows of its own message. When the read has moved past
     * that message (a page boundary, or a read taken before its part was durable), it is placed
     * before the first row of a later message instead of at the bottom: a shell that ran before
     * the answer must not appear underneath it.
     */
    fun merge(rows: List<ChatRow>, live: Map<String, ToolCallData>): List<ChatRow> {
        if (live.isEmpty()) return rows
        val out = ArrayList<ChatRow>(rows.size + live.size)
        val used = HashSet<String>(live.size)
        for (row in rows) {
            if (row is ChatRow.Tool) {
                val call = live[row.key]
                if (call != null) {
                    out += ChatRow.Tool(row.key, call)
                    used += row.key
                } else {
                    out += row
                }
            } else {
                out += row
            }
        }
        for ((key, call) in live) {
            if (!used.add(key)) continue
            val messageID = key.substringBefore("-tool-")
            val index = out.indexOfLast { it.key.startsWith("$messageID-") }
            val insertAt = when {
                index >= 0 -> index + 1
                else -> out.indexOfFirst { row ->
                    val other = messageIDOf(row.key)
                    other != null && other > messageID
                }.takeIf { it >= 0 } ?: out.size
            }
            out.add(insertAt, ChatRow.Tool(key, call))
        }
        return out
    }

    /**
     * The message a row belongs to. Message IDs are `msg_` plus a sortable timestamp, so comparing
     * them orders messages even when one is missing from the current page.
     */
    private fun messageIDOf(key: String): String? =
        if (key.startsWith("msg_")) key.substringBefore('-') else null

    private fun newStreamingCall(event: LiveToolEvent, now: Long): ToolCallData? {
        // Only the start event names the tool. A mid-run event with no row is better answered by a
        // transcript read, which knows the name and the surrounding message.
        if (event.kind != LiveToolEvent.Kind.INPUT_STARTED) return null
        val name = event.name ?: return null
        return ToolCallData(
            id = event.toolID,
            name = name,
            status = "streaming",
            inputJson = "",
            output = "",
            error = null,
            errorType = null,
            subtitle = "",
            subject = null,
            patches = emptyList(),
            todos = emptyList(),
            startedAt = now,
            completedAt = 0L,
            metadataJson = null,
        )
    }

    /**
     * Rebuilds the durable fields from the live state. Reconstructing the input keeps subtitles,
     * patches, todos and question answers derived by the same parser REST uses.
     */
    private fun fromState(
        base: ToolCallData,
        event: LiveToolEvent,
        status: String,
        input: Any?,
        output: String,
        error: String? = base.error,
        errorType: String? = base.errorType,
        now: Long,
    ): ToolCallData {
        // A success event carries the command's whole output, which can be far larger than the card.
        val boundedOutput = ChatParser.tailToolOutput(output)
        val state = JSONObject().put("status", status)
        if (input != null) state.put("input", input)
        event.metadata?.let { state.put("metadata", it) }
        if (boundedOutput.isNotEmpty()) {
            state.put(
                "content",
                JSONArray().put(JSONObject().put("type", "text").put("text", boundedOutput)),
            )
        }
        if (error != null) {
            val detail = JSONObject().put("message", error)
            if (errorType != null) detail.put("type", errorType)
            state.put("error", detail)
        }
        val parsed = ChatParser.parseLiveTool(event.toolID, base.name.ifBlank { event.name ?: "tool" }, state)
        val settled = status == "completed" || status == "error"
        return parsed.copy(
            name = parsed.name.ifBlank { base.name },
            status = status,
            inputJson = parsed.inputJson.ifBlank { base.inputJson },
            output = boundedOutput,
            error = error,
            errorType = errorType,
            subtitle = parsed.subtitle.ifBlank { base.subtitle },
            subject = parsed.subject ?: base.subject,
            patches = parsed.patches.ifEmpty { base.patches },
            todos = parsed.todos.ifEmpty { base.todos },
            startedAt = base.startedAt.takeIf { it > 0L } ?: parsed.startedAt.takeIf { it > 0L } ?: now,
            completedAt = if (settled) parsed.completedAt.takeIf { it > 0L } ?: now else 0L,
            metadataJson = parsed.metadataJson ?: base.metadataJson,
            questions = parsed.questions.ifEmpty { base.questions },
            questionAnswers = parsed.questionAnswers.ifEmpty { base.questionAnswers },
            sessionID = parsed.sessionID ?: base.sessionID,
            shellID = parsed.shellID ?: base.shellID,
            // A settled call without metadata must stop following its shell; a background shell
            // settles the tool but keeps reporting `running` in metadata and is followed further.
            shellStatus = parsed.shellStatus ?: if (settled) null else base.shellStatus,
            innerCalls = parsed.innerCalls.ifEmpty { base.innerCalls },
        )
    }

    /**
     * Whether [text] already parses as a complete object or array. Raw argument text that is
     * still streaming almost never does, so this keeps deltas from being glued onto a pretty
     * object a transcript read produced.
     */
    private fun isCompleteJson(text: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.length < 2) return false
        return try {
            when (trimmed.first()) {
                '{' -> JSONObject(trimmed)
                '[' -> JSONArray(trimmed)
                else -> return false
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    /** `inputJson` is the pretty JSON or the raw streaming argument text; both round-trip here. */
    private fun reconstructInput(call: ToolCallData): Any? {
        val text = call.inputJson.trim()
        if (text.isEmpty()) return null
        return try {
            when {
                text.startsWith("{") -> JSONObject(text)
                text.startsWith("[") -> JSONArray(text)
                else -> text
            }
        } catch (_: Exception) {
            text
        }
    }

    private fun textContent(array: JSONArray?): List<String> {
        if (array == null) return emptyList()
        val result = ArrayList<String>(array.length())
        for (index in 0 until array.length()) {
            val item = array.optJSONObject(index) ?: continue
            if (item.optString("type", "") != "text") continue
            val text = item.optString("text", "")
            if (text.isNotEmpty()) result += text
        }
        return result
    }
}
