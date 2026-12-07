package com.opencode.android

import org.json.JSONArray
import org.json.JSONObject

/**
 * Model and transcript parsing for the native chat client.
 *
 * The OpenCode 2.x server returns the same payloads the desktop and the Compose app consume.
 * Parsing stays deliberately tolerant: the app only needs the fields it paints, and a new server
 * field must never stop an existing transcript from opening.
 */

data class ChatSession(
    val id: String,
    val title: String,
    val directory: String,
    val agent: String,
    val modelId: String,
    val providerId: String,
    val variant: String?,
    val updated: Long,
    val busy: Long,
    val idle: Long,
    val outcome: String,
    val parentID: String?,
    val archived: Boolean = false,
    /** Set from `/api/session/active`, the authoritative answer for "a run is in flight". */
    val active: Boolean = false,
) {
    /**
     * The agent is working. [active] comes from `/api/session/active`, the authority; the
     * timestamps are only a fallback and need a real idle watermark, because a session that ran
     * once keeps its `busy` value after settling.
     */
    val running: Boolean get() = active || (idle > 0L && busy > idle)

    val modelLabel: String
        get() = when {
            modelId.isEmpty() -> ""
            providerId.isEmpty() -> modelId
            else -> "$providerId/$modelId"
        }

    val displayTitle: String get() = title.ifBlank { "Phiên chưa đặt tên" }
}

data class ChatPage(val rows: List<ChatRow>, val nextCursor: String?)

data class FilePatch(val file: String, val patch: String)

data class TodoItem(val content: String, val status: String, val priority: String) {
    val done: Boolean get() = status == "completed" || status == "done"
    val active: Boolean get() = status == "in_progress" || status == "active" || status == "running"
}

/** Token accounting attached to the assistant reply that produced it. */
data class TokenUsage(
    val input: Long,
    val output: Long,
    val reasoning: Long,
    val cacheRead: Long,
    val cacheWrite: Long,
) {
    val total: Long get() = input + output + reasoning + cacheRead + cacheWrite
}

data class ToolCallData(
    val id: String,
    val name: String,
    val status: String,
    val inputJson: String,
    val output: String,
    val error: String?,
    val errorType: String?,
    val subtitle: String,
    val subject: String?,
    val patches: List<FilePatch>,
    val todos: List<TodoItem>,
    val startedAt: Long,
    val completedAt: Long,
    val metadataJson: String?,
    val questions: List<ToolQuestion> = emptyList(),
    val questionAnswers: List<List<String>> = emptyList(),
    /** The child session a `task`/`subagent` call spawned, from `metadata.sessionID`. */
    val sessionID: String? = null,
    /** The server shell a running `shell` call is writing to, from `metadata.shellID`. */
    val shellID: String? = null,
    /** The shell's own status (`running`, `completed`, `killed`, …), separate from the tool status. */
    val shellStatus: String? = null,
    /** The calls a Code Mode `execute` script made, from `metadata.toolCalls`. */
    val innerCalls: List<ToolCallData> = emptyList(),
    /** How many times in a row a Code Mode script made this same call. */
    val repeatCount: Int = 1,
) {
    val running: Boolean get() = status == "running" || status == "streaming"
    val failed: Boolean get() = status == "error"

    /** The `question` tool stays in the transcript after it is answered. */
    val isQuestion: Boolean get() = questions.isNotEmpty()

    val displayName: String
        get() {
            val bare = if (name.startsWith("opencode_") && name.length > 9) name.drop(9) else name
            return when (bare.lowercase()) {
                "shell", "bash", "terminal", "exec", "run" -> "Chạy lệnh"
                "execute", "code", "code_mode", "run_code" -> "Chạy mã"
                "webfetch", "web_fetch", "fetch", "http", "curl" -> "Lấy dữ liệu web"
                "websearch", "web_search", "google_search", "search_web" -> "Tìm kiếm web"
                "todowrite", "todo", "todoread" -> "Việc cần làm"
                "read", "view", "cat", "read_file" -> "Đọc tệp"
                "edit", "patch", "apply_patch", "multiedit", "replace", "edit_file" -> "Sửa tệp"
                "write", "create", "create_file", "write_file" -> "Ghi tệp"
                "grep", "ripgrep", "codesearch", "search", "search_code" -> "Tìm trong mã"
                "glob", "find", "list", "ls", "dir", "list_files" -> "Tìm tệp"
                "task", "subagent", "agent" -> "Tác vụ con"
                "question" -> "Câu hỏi"
                "skill" -> "Kỹ năng"
                "diagnostics", "lsp_diagnostics", "lsp" -> "Chẩn đoán"
                "webopen", "open_url" -> "Mở liên kết"
                else -> {
                    val words = bare.replace('_', ' ').replace('-', ' ').trim()
                    if (words.isEmpty()) "Công cụ" else words.replaceFirstChar { ch -> ch.uppercase() }
                }
            }
        }
}

/** One prompt the agent asked through the `question` tool. */
data class ToolQuestion(val question: String, val header: String)

data class PermissionRequest(
    val id: String,
    val sessionID: String,
    val action: String,
    val resources: List<String>,
    val save: List<String>,
) {
    val summary: String
        get() = when {
            action.isBlank() -> "Quyền truy cập"
            resources.isEmpty() -> action
            else -> "$action · ${resources.joinToString(", ")}"
        }
}

data class FormOption(val value: String, val label: String, val description: String?)

/**
 * A `when` guard on a form field: show it only when another answer matches. The server sends
 * `{ "key": "...", "op": "eq"|"neq", "value": ... }`; a missing answer never matches.
 */
data class FormCondition(val key: String, val op: String, val values: List<String>) {
    fun matches(answer: Any?): Boolean {
        if (answer == null || answer == JSONObject.NULL) return false
        val actual = when (answer) {
            is String -> listOf(answer)
            is Boolean -> listOf(answer.toString())
            is Number -> listOf(answer.toString())
            is JSONArray -> (0 until answer.length()).mapNotNull { index ->
                answer.optString(index, "").takeIf { it.isNotEmpty() }
            }
            else -> return false
        }
        val hit = values.any { it in actual }
        return if (op == "neq") !hit else hit
    }
}

data class FormField(
    val key: String,
    val type: String,
    val title: String?,
    val description: String?,
    val required: Boolean,
    val options: List<FormOption>,
    val custom: Boolean,
    val defaultText: String?,
    val defaultNumber: Double?,
    val defaultBoolean: Boolean?,
    val format: String?,
    val pattern: String?,
    val minimum: Double?,
    val maximum: Double?,
    val minItems: Int?,
    val maxItems: Int?,
    val minLength: Int?,
    val maxLength: Int?,
    /** `external` fields point at the page the user must complete before confirming. */
    val url: String?,
    /** Guards from the server's `when` array; empty means always visible. */
    val conditions: List<FormCondition> = emptyList(),
)

data class FormRequest(
    val id: String,
    val sessionID: String,
    val title: String,
    val fields: List<FormField>,
    val isQuestion: Boolean,
    val metadataJson: String?,
)

/** One painted item in the transcript. */
sealed class ChatRow {
    abstract val key: String

    data class User(
        override val key: String,
        val text: String,
        val attachments: List<String>,
        val agent: String,
        val model: String,
        val time: Long,
    ) : ChatRow()

    data class Assistant(
        override val key: String,
        val text: String,
        val time: Long,
        val inProgress: Boolean,
        val model: String = "",
        val agent: String = "",
        val tokens: TokenUsage? = null,
        val cost: Double? = null,
        val durationMs: Long = 0L,
    ) : ChatRow()

    data class Reasoning(
        override val key: String,
        val text: String,
        val inProgress: Boolean,
    ) : ChatRow()

    data class Tool(override val key: String, val call: ToolCallData) : ChatRow()

    data class Note(
        override val key: String,
        val text: String,
        val isError: Boolean = false,
        val title: String? = null,
    ) : ChatRow()

    /**
     * The assistant is working but has not painted a row of its own yet: the run is between the
     * user's prompt and the first streamed token, or a tool finished and the model is thinking
     * again. Keeping this separate from [Note] lets the transcript show who is working and what
     * it is doing instead of a bare progress bar.
     */
    data class Live(
        override val key: String,
        val agent: String,
        val model: String,
        val status: String,
    ) : ChatRow()

    data class Permission(override val key: String, val request: PermissionRequest) : ChatRow()

    data class Form(override val key: String, val request: FormRequest) : ChatRow()
}

/**
 * One admitted prompt still waiting in the server's inbox. `delivery` is `steer` (join the
 * current run) or `queue` (wait for the run to finish). Compaction rows are server work, not
 * something the user can edit or cancel here.
 */
data class PendingInput(
    val id: String,
    val text: String,
    val delivery: String,
    val isCompaction: Boolean,
)

object ChatParser {

    /** A single shell/tool result is capped, so a runaway command cannot build a giant TextView. */
    private const val TOOL_OUTPUT_LIMIT = 20_000

    fun parseSessions(root: JSONObject): List<ChatSession> {
        val data = root.optJSONArray("data") ?: return emptyList()
        val result = ArrayList<ChatSession>(data.length())
        for (index in 0 until data.length()) {
            data.optJSONObject(index)?.let { result += parseSession(it) }
        }
        return result.filter { it.parentID == null && !it.archived }.sortedByDescending { it.updated }
    }

    /**
     * Rows from `GET /api/session/{id}/inbox`. `move` rows are transient UI bookkeeping on the
     * server and `synthetic` rows are notices, so neither becomes a queued prompt.
     */
    fun parsePendingInputs(root: JSONObject): List<PendingInput> {
        val data = root.optJSONArray("data") ?: return emptyList()
        val result = ArrayList<PendingInput>()
        for (index in 0 until data.length()) {
            val item = data.optJSONObject(index) ?: continue
            val type = item.optString("type", "")
            if (type == "move" || type == "synthetic") continue
            val id = item.optString("id", "")
            if (id.isEmpty()) continue
            val payload = item.optJSONObject("payload")
            val metadata = payload?.optJSONObject("metadata")
            val text = metadata?.optString("displayText", "").orEmpty()
                .ifBlank { payload?.optString("text", "").orEmpty() }
            val delivery = item.optString("delivery", "steer").ifBlank { "steer" }
            if (text.isBlank() && type != "compaction") continue
            result += PendingInput(
                id = id,
                text = text,
                delivery = delivery,
                isCompaction = type == "compaction",
            )
        }
        return result
    }

    fun parseSession(item: JSONObject): ChatSession {
        val location = item.optJSONObject("location")
        val model = item.optJSONObject("model")
        val time = item.optJSONObject("time")
        return ChatSession(
            id = item.optString("id", ""),
            title = item.optString("title", ""),
            directory = location?.optString("directory", "").orEmpty(),
            agent = item.optString("agent", ""),
            modelId = model?.optString("id", "").orEmpty(),
            providerId = model?.optString("providerID", "").orEmpty(),
            variant = model?.optString("variant", "")?.takeIf { it.isNotEmpty() },
            updated = time?.optLong("updated", 0L) ?: 0L,
            busy = time?.optLong("busy", 0L) ?: 0L,
            idle = time?.optLong("idle", 0L) ?: 0L,
            outcome = item.optString("outcome", ""),
            parentID = item.optString("parentID", "")?.takeIf { it.isNotEmpty() && it != "null" },
            archived = (time?.optLong("archived", 0L) ?: 0L) > 0L,
        )
    }

    fun parseMessages(root: JSONObject): ChatPage {
        val data = root.optJSONArray("data") ?: JSONArray()
        val rows = ArrayList<ChatRow>(data.length() * 2)
        // Newest first from the server; paint oldest first.
        for (index in data.length() - 1 downTo 0) {
            val message = data.optJSONObject(index) ?: continue
            rows += parseMessage(message)
        }
        val cursor = root.optJSONObject("cursor")?.optString("next", "")?.takeIf { it.isNotEmpty() }
        return ChatPage(rows, cursor)
    }

    fun parsePermissions(root: JSONObject): List<PermissionRequest> {
        val data = root.optJSONArray("data") ?: return emptyList()
        val result = ArrayList<PermissionRequest>(data.length())
        for (index in 0 until data.length()) {
            val item = data.optJSONObject(index) ?: continue
            result += PermissionRequest(
                id = item.optString("id", ""),
                sessionID = item.optString("sessionID", ""),
                action = item.optString("action", ""),
                resources = stringList(item.optJSONArray("resources")),
                save = stringList(item.optJSONArray("save")),
            )
        }
        return result
    }

    fun parseForms(root: JSONObject): List<FormRequest> {
        val data = root.optJSONArray("data") ?: return emptyList()
        val result = ArrayList<FormRequest>(data.length())
        for (index in 0 until data.length()) {
            val item = data.optJSONObject(index) ?: continue
            val fields = ArrayList<FormField>()
            val fieldArray = item.optJSONArray("fields") ?: JSONArray()
            for (fieldIndex in 0 until fieldArray.length()) {
                fieldArray.optJSONObject(fieldIndex)?.let { fields += parseField(it) }
            }
            val metadata = item.optJSONObject("metadata")
            result += FormRequest(
                id = item.optString("id", ""),
                sessionID = item.optString("sessionID", ""),
                title = item.optString("title", "Câu hỏi"),
                fields = fields,
                isQuestion = metadata?.optString("kind", "") == "question",
                metadataJson = metadata?.toString(2),
            )
        }
        return result
    }

    private fun parseField(item: JSONObject): FormField {
        val options = ArrayList<FormOption>()
        item.optJSONArray("options")?.let { array ->
            for (index in 0 until array.length()) {
                val option = array.optJSONObject(index) ?: continue
                options += FormOption(
                    value = option.optString("value", ""),
                    label = option.optString("label", option.optString("value", "")),
                    description = option.optString("description", "").takeIf { it.isNotEmpty() },
                )
            }
        }
        val default = item.opt("default")
        return FormField(
            key = item.optString("key", ""),
            type = item.optString("type", "string"),
            title = item.optString("title", "").takeIf { it.isNotEmpty() },
            description = item.optString("description", "").takeIf { it.isNotEmpty() },
            required = item.optBoolean("required", false),
            options = options,
            custom = item.optBoolean("custom", false),
            defaultText = when (default) {
                is String -> default
                null, JSONObject.NULL -> null
                else -> if (default !is JSONArray && default !is JSONObject) default.toString() else null
            },
            defaultNumber = when (default) {
                is Number -> default.toDouble()
                else -> null
            },
            defaultBoolean = when (default) {
                is Boolean -> default
                else -> null
            },
            format = item.optString("format", "").takeIf { it.isNotEmpty() },
            pattern = item.optString("pattern", "").takeIf { it.isNotEmpty() },
            minimum = if (item.has("minimum")) item.optDouble("minimum") else null,
            maximum = if (item.has("maximum")) item.optDouble("maximum") else null,
            minItems = if (item.has("minItems")) item.optInt("minItems") else null,
            maxItems = if (item.has("maxItems")) item.optInt("maxItems") else null,
            minLength = if (item.has("minLength")) item.optInt("minLength") else null,
            maxLength = if (item.has("maxLength")) item.optInt("maxLength") else null,
            url = item.optString("url", "").takeIf { it.isNotEmpty() },
            conditions = parseConditions(item.optJSONArray("when")),
        )
    }

    private fun parseConditions(array: JSONArray?): List<FormCondition> {
        if (array == null) return emptyList()
        val result = ArrayList<FormCondition>()
        for (index in 0 until array.length()) {
            val item = array.optJSONObject(index) ?: continue
            val key = item.optString("key", "")
            if (key.isEmpty()) continue
            val value = item.opt("value")
            val values = when (value) {
                is JSONArray -> (0 until value.length()).mapNotNull { position ->
                    value.optString(position, "").takeIf { it.isNotEmpty() }
                }
                null, JSONObject.NULL -> emptyList()
                else -> listOf(value.toString())
            }
            result += FormCondition(
                key = key,
                op = item.optString("op", "eq"),
                values = values,
            )
        }
        return result
    }

    private fun parseMessage(message: JSONObject): List<ChatRow> {
        val id = message.optString("id", "")
        val type = message.optString("type", "")
        val time = message.optJSONObject("time")
        val created = time?.optLong("created", 0L) ?: 0L
        val completed = time?.optLong("completed", 0L) ?: 0L
        return when (type) {
            "user" -> listOf(parseUser(message, id, created))
            "assistant" -> parseAssistant(message, id, created, completed)
            "agent-switched" -> {
                val agent = message.optString("agent", "").ifEmpty { "?" }
                listOf(ChatRow.Note("$id-agent", "Agent: $agent", title = "Đã chuyển agent"))
            }
            "model-switched" -> {
                val model = message.optJSONObject("model")
                val label = modelLabel(model)
                listOf(ChatRow.Note("$id-model", label, title = "Đã chuyển model"))
            }
            "compaction" -> listOf(parseCompaction(message, id))
            "shell" -> listOf(parseShell(message, id))
            "skill" -> listOf(
                ChatRow.Tool(
                    key = id,
                    call = ToolCallData(
                        id = id,
                        name = "skill",
                        status = "completed",
                        inputJson = message.optString("name", ""),
                        output = "",
                        error = null,
                        errorType = null,
                        subtitle = message.optString("name", "Skill"),
                        subject = null,
                        patches = emptyList(),
                        todos = emptyList(),
                        startedAt = created,
                        completedAt = created,
                        metadataJson = null,
                    ),
                ),
            )
            "synthetic" -> {
                val text = message.optString("description", "")
                    .ifEmpty { message.optJSONObject("metadata")?.toString(2).orEmpty() }
                if (text.isBlank()) emptyList() else listOf(ChatRow.Note("$id-synthetic", text, title = "Ghi chú"))
            }
            "idle" -> {
                val error = message.optJSONObject("error")
                val outcome = message.optString("outcome", "")
                if (outcome == "failed" && error != null) {
                    listOf(ChatRow.Note("$id-failed", errorText(error), isError = true, title = "Lượt chạy thất bại"))
                } else {
                    emptyList()
                }
            }
            else -> {
                val text = message.optString("description", "")
                    .ifEmpty { message.optString("text", "") }
                if (text.isBlank()) emptyList() else listOf(ChatRow.Note("$id-$type", text))
            }
        }
    }

    private fun parseUser(message: JSONObject, id: String, created: Long): ChatRow.User {
        val attachments = LinkedHashSet<String>()
        message.optJSONArray("files")?.let { array ->
            for (index in 0 until array.length()) {
                val file = array.optJSONObject(index) ?: continue
                val name = file.optString("name", "")
                    .ifEmpty { file.optString("path", "") }
                    .ifEmpty { file.optString("uri", "") }
                if (name.isNotEmpty()) attachments += name.substringAfterLast('/')
            }
        }
        val metadata = message.optJSONObject("metadata")
        metadata?.optJSONArray("attachments")?.let { array ->
            for (index in 0 until array.length()) {
                val file = array.optJSONObject(index) ?: continue
                val name = file.optString("name", "")
                    .ifEmpty { file.optString("path", "") }
                    .ifEmpty { file.optString("uri", "") }
                if (name.isNotEmpty()) attachments += name.substringAfterLast('/')
            }
        }
        // The prompt's `text` also carries `Attached file: `…`` reference lines for the model.
        // Clients show `displayText` instead so the transcript keeps the words the user typed.
        val rawText = message.optString("text", "")
        val shownText = (metadata?.opt("displayText") as? String)
            ?.takeIf { it.isNotBlank() }
            ?: stripReferenceLines(rawText, attachments)
        val model = metadata?.optJSONObject("model")
        return ChatRow.User(
            key = id,
            text = shownText,
            attachments = attachments.toList(),
            agent = metadata?.optString("agent", "").orEmpty(),
            model = modelLabel(model),
            time = created,
        )
    }

    private fun stripReferenceLines(text: String, attachments: Set<String>): String {
        if (attachments.isEmpty() || text.isEmpty()) return text
        return text.lineSequence()
            .filterNot { line ->
                val trimmed = line.trim()
                // The client appends one model-only reference line per file, using the path it
                // sent. Match the shape instead of the exact name so a path-based reference is
                // stripped as well as a bare file name.
                trimmed.startsWith("Attached file: `") && trimmed.endsWith("`")
            }
            .joinToString("\n")
            .trim()
    }

    private fun parseAssistant(message: JSONObject, id: String, created: Long, completed: Long): List<ChatRow> {
        val rows = ArrayList<ChatRow>()
        val content = message.optJSONArray("content") ?: JSONArray()
        var textOrdinal = 0
        var reasoningOrdinal = 0
        val inProgress = completed == 0L
        for (index in 0 until content.length()) {
            val part = content.optJSONObject(index) ?: continue
            when (part.optString("type", "")) {
                "text" -> {
                    val text = part.optString("text", "")
                    if (text.isNotBlank()) {
                        rows += ChatRow.Assistant(
                            key = "$id-text-${textOrdinal++}",
                            text = text,
                            time = created,
                            inProgress = inProgress,
                        )
                    }
                }
                "reasoning" -> {
                    val text = part.optString("text", "")
                    if (text.isNotBlank()) {
                        rows += ChatRow.Reasoning(
                            key = "$id-reasoning-${reasoningOrdinal++}",
                            text = text,
                            inProgress = inProgress,
                        )
                    }
                }
                "tool" -> rows += ChatRow.Tool("$id-tool-${part.optString("id", "unknown")}", parseTool(part))
            }
        }
        // Some servers put a short final answer in `text` instead of a content part.
        if (rows.isEmpty()) {
            val text = message.optString("text", "")
            if (text.isNotBlank()) {
                rows += ChatRow.Assistant("$id-text-0", text, created, inProgress)
            }
        }
        // Usage belongs to the message, not to each text part. Paint it under the final answer so
        // a reply split into several Markdown parts does not repeat the same counters.
        val lastText = rows.indexOfLast { it is ChatRow.Assistant }
        if (lastText >= 0) {
            val base = rows[lastText] as ChatRow.Assistant
            rows[lastText] = base.copy(
                model = modelLabel(message.optJSONObject("model")),
                agent = message.optString("agent", ""),
                tokens = parseTokens(message.optJSONObject("tokens")),
                cost = if (message.has("cost")) message.optDouble("cost").takeIf { !it.isNaN() } else null,
                durationMs = if (created > 0L && completed > created) completed - created else 0L,
            )
        }
        val error = message.optJSONObject("error")
        val retry = message.optJSONObject("retry")
        if (error != null) {
            rows += ChatRow.Note("$id-error", errorText(error), isError = true, title = "Lỗi")
        } else if (retry != null) {
            val attempt = retry.optInt("attempt", 1).coerceAtLeast(1)
            val retryError = retry.optJSONObject("error")?.let(::errorText)
            rows += ChatRow.Note(
                "$id-retry",
                retryError ?: "Lượt chạy trước thất bại, máy chủ sẽ thử lại.",
                title = "Thử lại lần $attempt",
            )
        }
        return rows
    }

    private fun parseTokens(tokens: JSONObject?): TokenUsage? {
        if (tokens == null) return null
        val cache = tokens.optJSONObject("cache")
        val usage = TokenUsage(
            input = tokens.optDouble("input", 0.0).toLong(),
            output = tokens.optDouble("output", 0.0).toLong(),
            reasoning = tokens.optDouble("reasoning", 0.0).toLong(),
            cacheRead = cache?.optDouble("read", 0.0)?.toLong() ?: 0L,
            cacheWrite = cache?.optDouble("write", 0.0)?.toLong() ?: 0L,
        )
        return usage.takeIf { it.total > 0L }
    }

    private fun parseTool(part: JSONObject): ToolCallData {
        val state = part.optJSONObject("state")
        val inputValue = state?.opt("input")
        val inputObject = inputValue as? JSONObject
        val inputJson = pretty(inputValue)
        val status = state?.optString("status", "completed").orEmpty().ifEmpty { "completed" }
        val output = StringBuilder()
        state?.optJSONArray("content")?.let { array ->
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                if (item.optString("type", "") != "text") continue
                val text = item.optString("text", "")
                if (text.isEmpty()) continue
                if (output.isNotEmpty()) output.append('\n')
                output.append(text)
            }
        }
        val outputText = bounded(output.toString(), TOOL_OUTPUT_LIMIT)
        val errorValue = state?.opt("error")
        val error = when (errorValue) {
            is JSONObject -> errorValue
            is String -> JSONObject().put("message", errorValue)
            else -> null
        }
        val metadata = state?.optJSONObject("metadata")
        val name = part.optString("name", "tool").ifEmpty { "tool" }
        val bareName = ChatTools.bareName(name).lowercase()

        // The `question` tool keeps its prompts and answers in the transcript after the run
        // settles. Parsing them here lets the adapter paint a Q&A card instead of raw JSON.
        val questions = ArrayList<ToolQuestion>()
        if (bareName == "question") {
            inputObject?.optJSONArray("questions")?.let { array ->
                for (index in 0 until array.length()) {
                    val item = array.optJSONObject(index) ?: continue
                    val question = item.optString("question", "").trim()
                    if (question.isEmpty()) continue
                    questions += ToolQuestion(question, item.optString("header", "").trim())
                }
            }
            if (questions.isEmpty()) {
                val question = inputObject?.optString("question", "").orEmpty().trim()
                if (question.isNotEmpty()) {
                    questions += ToolQuestion(question, inputObject?.optString("header", "").orEmpty())
                }
            }
        }
        val questionAnswers = ArrayList<List<String>>()
        metadata?.optJSONArray("answers")?.let { array ->
            for (index in 0 until array.length()) {
                when (val item = array.opt(index)) {
                    is JSONArray -> {
                        val values = ArrayList<String>()
                        for (value in 0 until item.length()) {
                            item.optString(value, "").takeIf { it.isNotBlank() }?.let(values::add)
                        }
                        questionAnswers += values
                    }
                    is String -> if (item.isNotBlank()) questionAnswers += listOf(item)
                }
            }
        }

        val patches = ArrayList<FilePatch>()
        metadata?.optJSONArray("files")?.let { array ->
            for (index in 0 until array.length()) {
                val file = array.optJSONObject(index) ?: continue
                val path = file.optString("file", "").ifEmpty { file.optString("path", "") }
                val patch = file.optString("patch", "")
                if (path.isNotEmpty() || patch.isNotEmpty()) patches += FilePatch(path, patch)
            }
        }
        val inlinePatch = inputObject?.optString("patch", "").orEmpty()
        if (patches.isEmpty() && inlinePatch.isNotEmpty()) {
            patches += FilePatch(inputObject?.optString("path", "").orEmpty(), inlinePatch)
        }

        val todos = ArrayList<TodoItem>()
        inputObject?.optJSONArray("todos")?.let { array ->
            for (index in 0 until array.length()) {
                val todo = array.optJSONObject(index) ?: continue
                val content = todo.optString("content", "").ifEmpty { todo.optString("text", "") }
                if (content.isEmpty()) continue
                todos += TodoItem(
                    content = content,
                    status = todo.optString("status", "pending"),
                    priority = todo.optString("priority", ""),
                )
            }
        }

        val path = inputString(inputObject, "path", "filePath", "file_path")
        val command = inputString(inputObject, "command")
        val url = inputString(inputObject, "url")
        val pattern = inputString(inputObject, "pattern")
        val description = inputString(inputObject, "description", "name", "query")
        val subject = path?.substringAfterLast('/')?.takeIf { it.isNotEmpty() }
            ?: description
            ?: command?.lineSequence()?.firstOrNull()?.take(120)
            ?: url
            ?: pattern
        val kind = ChatTools.kindOf(name)
        val subtitle = when {
            kind == ToolKind.SHELL -> command?.lineSequence()?.firstOrNull()?.take(160).orEmpty()
            !path.isNullOrBlank() -> path
            !url.isNullOrBlank() -> url
            !pattern.isNullOrBlank() -> pattern
            !description.isNullOrBlank() -> description
            else -> ""
        }
        val time = part.optJSONObject("time")
        val startedAt = (time?.optLong("ran", 0L) ?: 0L).takeIf { it > 0L }
            ?: (time?.optLong("created", 0L) ?: 0L)
        val completedAt = time?.optLong("completed", 0L) ?: 0L
        return ToolCallData(
            id = part.optString("id", ""),
            name = name,
            status = status,
            inputJson = inputJson,
            output = outputText,
            error = error?.optString("message", "")?.takeIf { it.isNotEmpty() },
            errorType = error?.optString("type", "")?.takeIf { it.isNotEmpty() },
            subtitle = subtitle,
            subject = subject,
            patches = patches,
            todos = todos,
            startedAt = startedAt,
            completedAt = completedAt,
            metadataJson = metadata?.takeIf { it.length() > 0 }?.toString(2),
            questions = questions,
            questionAnswers = questionAnswers,
            sessionID = metadata?.optString("sessionID", "")?.takeIf { it.isNotBlank() },
            shellID = metadata?.optString("shellID", "")?.takeIf { it.isNotBlank() },
            shellStatus = metadata?.optString("status", "")?.takeIf { it.isNotBlank() },
            innerCalls = parseInnerCalls(
                metadata = metadata,
                outerID = part.optString("id", ""),
                startedAt = startedAt,
                completedAt = completedAt,
            ),
        )
    }

    /**
     * A Code Mode `execute` script records the tools it called in `metadata.toolCalls`. Each entry
     * is parsed with the same rules as a transcript tool, so a flattened row keeps its subtitle,
     * path and arguments; repeats in a row are counted instead of painted twice.
     */
    private fun parseInnerCalls(
        metadata: JSONObject?,
        outerID: String,
        startedAt: Long,
        completedAt: Long,
    ): List<ToolCallData> {
        val array = metadata?.optJSONArray("toolCalls") ?: return emptyList()
        val calls = ArrayList<ToolCallData>(array.length())
        for (index in 0 until array.length()) {
            val item = array.optJSONObject(index) ?: continue
            val name = item.optString("tool", "").ifBlank { item.optString("name", "") }
            if (name.isBlank()) continue
            val status = item.optString("status", "completed").ifBlank { "completed" }
            val part = JSONObject()
                .put("id", "$outerID:call:$index")
                .put("name", name)
            val state = JSONObject().put("status", status)
            val input = item.opt("input")
            if (input != null && input != JSONObject.NULL) state.put("input", input)
            part.put("state", state)
            val call = parseTool(part).copy(startedAt = startedAt, completedAt = completedAt)
            val last = calls.lastOrNull()
            if (last != null && last.name == call.name && last.inputJson == call.inputJson) {
                calls[calls.lastIndex] = last.copy(
                    repeatCount = last.repeatCount + 1,
                    status = if (last.running) last.status else call.status,
                    completedAt = call.completedAt,
                )
            } else {
                calls += call
            }
        }
        return calls
    }

    /**
     * A tool call assembled from the state carried by a live `session.tool.*` event. The event and
     * the REST transcript describe the same tool, so both paths share [parseTool] and therefore the
     * same subtitle, patches, todos and metadata rules.
     */
    fun parseLiveTool(toolID: String, name: String, state: JSONObject): ToolCallData {
        val part = JSONObject()
            .put("id", toolID)
            .put("name", name)
            .put("state", state)
        return parseTool(part)
    }

    /**
     * Keeps the newest part of a live shell capture. A running command can write far more than a
     * card should hold; the end is what the user is watching.
     */
    fun tailToolOutput(text: String): String {
        if (text.length <= TOOL_OUTPUT_LIMIT) return text
        return "…\n" + text.takeLast(TOOL_OUTPUT_LIMIT - 2)
    }

    private fun parseShell(message: JSONObject, id: String): ChatRow.Tool {
        val command = message.optString("command", "")
        val status = message.optString("status", "")
        val exit = if (message.has("exit")) message.optInt("exit", 0) else null
        val output = bounded(
            message.optJSONObject("output")?.optString("output", "").orEmpty(),
            TOOL_OUTPUT_LIMIT,
        )
        val error = when {
            status == "killed" -> "Shell đã bị dừng"
            exit != null && exit != 0 -> "Shell kết thúc với mã $exit"
            else -> null
        }
        val toolStatus = when {
            status == "running" -> "running"
            error != null -> "error"
            else -> "completed"
        }
        return ChatRow.Tool(
            key = id,
            call = ToolCallData(
                id = id,
                name = "shell",
                status = toolStatus,
                inputJson = JSONObject().put("command", command).toString(2),
                output = output,
                error = error,
                errorType = null,
                subtitle = command.lineSequence().firstOrNull().orEmpty(),
                subject = command.lineSequence().firstOrNull(),
                patches = emptyList(),
                todos = emptyList(),
                startedAt = 0L,
                completedAt = 0L,
                metadataJson = exit?.let { JSONObject().put("exit", it).toString(2) },
            ),
        )
    }

    private fun parseCompaction(message: JSONObject, id: String): ChatRow.Note {
        val status = message.optString("status", "")
        val summary = message.optString("summary", "")
        val error = when (val value = message.opt("error")) {
            is JSONObject -> value.optString("message", "")
            is String -> value
            else -> message.optString("errorMessage", "")
        }
        val text = when {
            error.isNotEmpty() -> error
            summary.isNotEmpty() -> summary
            status == "running" -> "Đang nén ngữ cảnh…"
            status == "cancelled" -> "Đã huỷ nén ngữ cảnh"
            else -> "Đã nén ngữ cảnh"
        }
        return ChatRow.Note(
            key = id,
            text = text,
            isError = status == "failed",
            title = "Ngữ cảnh",
        )
    }

    private fun modelLabel(model: JSONObject?): String {
        if (model == null) return ""
        val id = model.optString("id", model.optString("modelID", ""))
        val provider = model.optString("providerID", "")
        if (id.isEmpty()) return ""
        return if (provider.isEmpty()) id else "$provider/$id"
    }

    private fun errorText(error: JSONObject): String {
        val type = error.optString("type", "error")
        val raw = error.optString("message", "")
        val human = raw.substringBefore("{").trim().trimEnd(':')
        return if (human.isEmpty()) "Lỗi: $type" else "$type: $human"
    }

    private fun inputString(input: JSONObject?, vararg keys: String): String? {
        if (input == null) return null
        for (key in keys) {
            val value = input.opt(key) ?: continue
            if (value == JSONObject.NULL) continue
            val text = when (value) {
                is String -> value
                is Number, is Boolean -> value.toString()
                else -> continue
            }
            if (text.isNotBlank()) return text
        }
        return null
    }

    private fun pretty(value: Any?): String = when (value) {
        null, JSONObject.NULL -> ""
        is JSONObject -> if (value.length() == 0) "" else value.toString(2)
        is JSONArray -> if (value.length() == 0) "" else value.toString(2)
        is String -> value
        else -> value.toString()
    }

    private fun bounded(text: String, limit: Int): String {
        if (text.length <= limit) return text
        return text.take(limit) + "\n… (đã lược bớt " + (text.length - limit) + " ký tự)"
    }

    private fun stringList(array: JSONArray?): List<String> {
        if (array == null) return emptyList()
        val result = ArrayList<String>(array.length())
        for (index in 0 until array.length()) {
            array.optString(index, "").takeIf { it.isNotEmpty() }?.let { result += it }
        }
        return result
    }
}
