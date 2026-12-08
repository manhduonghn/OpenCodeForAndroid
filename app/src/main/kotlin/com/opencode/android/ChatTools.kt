package com.opencode.android

import org.json.JSONObject
import java.util.Locale

/**
 * Tool classification and the transcript's tool-row shaping.
 *
 * The server runs tools in two shapes. A plain turn calls `read`, `edit`, `glob`, `shell` and so on;
 * a Code Mode turn calls one `execute` script, and the real calls live in `metadata.toolCalls`.
 * Painting only the outer call hides everything the assistant did, so [ChatToolRows.flatten] turns
 * that script back into the rows it called, exactly like the reference Android client does.
 */
enum class ToolKind {
    SHELL,
    CODE,
    READ,
    SEARCH,
    GLOB,
    EDIT,
    WRITE,
    WEB_SEARCH,
    WEB,
    TODO,
    TASK,
    QUESTION,
    SKILL,
    DIAGNOSTIC,
    OTHER,
}

object ChatTools {

    /** `opencode_read` and `read` are the same tool; the server prefixes some names. */
    fun bareName(name: String): String {
        val trimmed = name.trim()
        return if (trimmed.startsWith("opencode_") && trimmed.length > 9) trimmed.drop(9) else trimmed
    }

    fun kindOf(name: String): ToolKind {
        val bare = bareName(name).lowercase(Locale.ROOT)
        return when {
            bare == "question" -> ToolKind.QUESTION
            // Before write: `todowrite` contains "write".
            bare == "todo" || bare == "todoread" || bare == "todowrite" -> ToolKind.TODO
            bare == "task" || bare == "subagent" || bare == "agent" -> ToolKind.TASK
            bare == "skill" -> ToolKind.SKILL
            bare == "execute" || bare == "code" || bare.contains("code_mode") -> ToolKind.CODE
            bare.contains("diagnostic") || bare == "lsp" || bare == "lsp_diagnostics" -> ToolKind.DIAGNOSTIC
            isShell(bare) -> ToolKind.SHELL
            isRead(bare) -> ToolKind.READ
            isGlob(bare) -> ToolKind.GLOB
            isSearch(bare) -> ToolKind.SEARCH
            isEdit(bare) -> ToolKind.EDIT
            isWrite(bare) -> ToolKind.WRITE
            isWebSearch(bare) -> ToolKind.WEB_SEARCH
            isWeb(bare) -> ToolKind.WEB
            else -> ToolKind.OTHER
        }
    }

    fun title(kind: ToolKind, fallback: String): String = when (kind) {
        ToolKind.SHELL -> "Chạy lệnh"
        ToolKind.CODE -> "Chạy mã"
        ToolKind.READ -> "Đọc tệp"
        ToolKind.SEARCH -> "Tìm trong mã"
        ToolKind.GLOB -> "Tìm tệp"
        ToolKind.EDIT -> "Sửa tệp"
        ToolKind.WRITE -> "Ghi tệp"
        ToolKind.WEB_SEARCH -> "Tìm kiếm web"
        ToolKind.WEB -> "Lấy dữ liệu web"
        ToolKind.TODO -> "Việc cần làm"
        ToolKind.TASK -> "Tác vụ con"
        ToolKind.SKILL -> "Kỹ năng"
        ToolKind.QUESTION -> "Câu hỏi"
        ToolKind.DIAGNOSTIC -> "Chẩn đoán"
        ToolKind.OTHER -> fallback.ifBlank { "Công cụ" }
    }

    fun shortLabel(kind: ToolKind): String = when (kind) {
        ToolKind.SHELL -> "lệnh"
        ToolKind.CODE -> "mã"
        ToolKind.READ -> "đọc"
        ToolKind.SEARCH -> "tìm mã"
        ToolKind.GLOB -> "tìm tệp"
        ToolKind.EDIT -> "sửa"
        ToolKind.WRITE -> "ghi"
        ToolKind.WEB_SEARCH -> "tìm web"
        ToolKind.WEB -> "web"
        ToolKind.TODO -> "việc"
        ToolKind.TASK -> "tác vụ"
        ToolKind.QUESTION -> "hỏi"
        ToolKind.SKILL -> "kỹ năng"
        ToolKind.DIAGNOSTIC -> "chẩn đoán"
        ToolKind.OTHER -> "khác"
    }

    /** The tools a Code Mode script calls, in order (`read`, `edit`, …). */
    private val CALLED_TOOLS = Regex(
        """\btools(?:\.([A-Za-z_][\w]*)|\[\s*["']([^"']+)["']\s*\])(?:\.([A-Za-z_][\w]*)|\[\s*["']([^"']+)["']\s*\])?\s*\(""",
    )

    fun calledTools(code: String): List<String> {
        val seen = ArrayList<String>()
        for (match in CALLED_TOOLS.findAll(code)) {
            val namespace = match.groups[1]?.value ?: match.groups[2]?.value ?: continue
            val member = match.groups[3]?.value ?: match.groups[4]?.value
            val name = listOfNotNull(namespace, member).joinToString(".")
            if (name !in seen && seen.size < 8) seen += name
        }
        return seen
    }

    private val SEARCH_CALL = Regex("""\bsearch\s*\(\s*\{([^}]*)\}""")

    /** What a Code Mode `search({ namespace, query })` looked up, when the script made one. */
    fun catalogSearch(code: String): String? {
        val arguments = SEARCH_CALL.find(code)?.groupValues?.getOrNull(1) ?: return null
        fun value(key: String): String? = Regex("""\b$key\s*:\s*["'`]([^"'`]+)["'`]""")
            .find(arguments)
            ?.groupValues?.getOrNull(1)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
        return value("namespace") ?: value("query")
    }

    /** The script of a Code Mode `execute` call, when its input is complete enough to read. */
    fun codeOf(call: ToolCallData): String? {
        if (kindOf(call.name) != ToolKind.CODE) return null
        val text = call.inputJson.trim()
        if (text.isEmpty()) return null
        return runCatching { JSONObject(text).optString("code", "") }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
    }

    private fun isShell(name: String): Boolean =
        name.contains("bash") || name.contains("shell") || name.contains("terminal") ||
            name == "exec" || name == "run"

    private fun isRead(name: String): Boolean =
        name == "read" || name.contains("read_file") || name == "view" || name == "cat"

    private fun isGlob(name: String): Boolean =
        name.contains("glob") || name == "find" || name == "ls" || name == "dir" ||
            name == "list" || name.contains("list_files")

    private fun isSearch(name: String): Boolean =
        (name.contains("grep") || name.contains("ripgrep") || name.contains("codesearch") ||
            name == "search" || name.contains("search_code")) && !isWebSearch(name)

    private fun isEdit(name: String): Boolean =
        name.contains("edit") || name.contains("patch") || name == "replace" || name.contains("multiedit")

    private fun isWrite(name: String): Boolean =
        name == "write" || name.contains("write_file") || name == "create" || name.contains("create_file")

    private fun isWebSearch(name: String): Boolean =
        name.contains("websearch") || name.contains("web_search") ||
            name.contains("google_search") || name.contains("search_web")

    private fun isWeb(name: String): Boolean =
        name.contains("webfetch") || name.contains("web_fetch") || name == "fetch" ||
            name.contains("http") || name.contains("curl") || name.contains("url") || name.contains("link")
}

/**
 * How a tool's output is painted in a card.
 *
 * A shell capture can be far taller than the transcript should ever grow, so only a screenful is
 * shown until the reader asks for the rest. A command's capture shows its tail (the result the
 * reader is waiting for), while other tool output shows its head; either way the row's height stays
 * bounded, so output arriving every few hundred milliseconds cannot resize the chat.
 */
object ChatToolOutput {

    /** One screenful of monospace output, matching the reference client's folded output. */
    const val FOLD_LINES = 16

    data class Folded(
        /** What to paint: the whole output, or the visible slice with an ellipsis line. */
        val text: String,
        /** Lines in the full output, before folding. */
        val totalLines: Int,
        /** Whether [text] is only a slice. */
        val folded: Boolean,
    )

    fun fold(output: String, showAll: Boolean = false, preferTail: Boolean = false): Folded {
        val text = output.trimEnd('\r', '\n')
        if (text.isEmpty()) return Folded("", 0, false)
        val lines = text.split('\n')
        if (showAll || lines.size <= FOLD_LINES) return Folded(text, lines.size, false)
        // The ellipsis takes one of the screenful's lines, so a folded row is never taller than the
        // same output shown in full.
        val sliceLines = FOLD_LINES - 1
        val slice = if (preferTail) lines.takeLast(sliceLines) else lines.take(sliceLines)
        val visible = if (preferTail) {
            "…\n" + slice.joinToString("\n")
        } else {
            slice.joinToString("\n") + "\n…"
        }
        return Folded(visible, lines.size, true)
    }
}

object ChatToolRows {

    /** A script calling more tools than this is clearer as one `execute` row. */
    private const val FLATTEN_LIMIT = 10

    /** A question and a subagent keep their own rich card; everything else fits a tool row. */
    fun groupable(call: ToolCallData): Boolean {
        if (call.isQuestion) return false
        val kind = ChatTools.kindOf(call.name)
        return kind != ToolKind.QUESTION && kind != ToolKind.TASK
    }

    /**
     * A pending question form paints the prompt and its answer options in one card. The running
     * `question` tool row would sit directly above it and repeat the same prompt in a second card,
     * so it is dropped while the form waits. A running call with no form yet stays visible: the
     * transcript read can lag behind the tool event by a poll.
     */
    fun hideAwaitingQuestion(rows: List<ChatRow>, awaitingAnswer: Boolean): List<ChatRow> {
        if (!awaitingAnswer) return rows
        return rows.filterNot { row ->
            row is ChatRow.Tool && row.call.isQuestion && row.call.running
        }
    }

    /**
     * Rewrites Code Mode `execute` rows as the calls they made, with `metadata.files` attached to
     * the edit that changed each file. Rows that are not a flattenable script pass through.
     */
    fun flatten(rows: List<ChatRow>): List<ChatRow> {
        val out = ArrayList<ChatRow>(rows.size)
        for (row in rows) {
            if (row !is ChatRow.Tool) {
                out += row
                continue
            }
            out += flatten(row)
        }
        return out
    }

    private fun flatten(row: ChatRow.Tool): List<ChatRow> {
        val call = row.call
        if (ChatTools.kindOf(call.name) != ToolKind.CODE) return listOf(row)
        // A script still being written keeps its one Execute row: its inner calls are partial, and
        // swapping the row for them mid-run would make the transcript jump. A script with no
        // calls (or too many) is also clearer as the one row the server sent.
        if (call.running || call.innerCalls.isEmpty() || call.innerCalls.size > FLATTEN_LIMIT) {
            return listOf(row)
        }

        val calls = call.innerCalls
        val out = ArrayList<ChatRow>(calls.size + call.patches.size + 1)
        val placed = BooleanArray(call.patches.size)
        val lastIndex = calls.lastIndex
        // The outer error is sometimes only in the script's output, not in `state.error`.
        val outerError = call.error?.takeIf { it.isNotBlank() }
            ?: call.output.trim().takeIf { it.isNotBlank() && call.failed }
        var attachedError = false

        calls.forEachIndexed { index, inner ->
            var shown = inner
            if (index == lastIndex && call.failed && !inner.failed && outerError != null) {
                // A script that failed after its calls threw the outer error; keep it on the last
                // row, where the reader is already looking.
                shown = inner.copy(status = "error", error = outerError, errorType = call.errorType)
                attachedError = true
            }
            if (shown.failed) attachedError = true
            val kind = ChatTools.kindOf(shown.name)
            if (!shown.failed && (kind == ToolKind.EDIT || kind == ToolKind.WRITE)) {
                val path = firstInputString(shown.inputJson, "path", "filePath", "file_path", "file")
                    ?: shown.subject?.takeIf { it.isNotBlank() }
                if (path != null) {
                    val match = call.patches.indices.firstOrNull { !placed[it] && samePath(call.patches[it].file, path) }
                    if (match != null) {
                        placed[match] = true
                        val file = call.patches[match]
                        shown = shown.copy(
                            subtitle = file.file,
                            subject = file.file.substringAfterLast('/').ifBlank { file.file },
                            patches = listOf(file),
                            status = "completed",
                        )
                    }
                }
            }
            out += ChatRow.Tool("${row.key}:call:$index", shown)
        }

        // Files the script changed without a matching edit call still deserve a row: the user must
        // see every file the assistant touched, not just the ones a script named.
        call.patches.forEachIndexed { index, file ->
            if (placed[index]) return@forEachIndexed
            out += ChatRow.Tool(
                "${row.key}:file:$index",
                ToolCallData(
                    id = "${call.id}:file:$index",
                    name = "edit",
                    status = "completed",
                    inputJson = JSONObject().put("path", file.file).toString(2),
                    output = "",
                    error = null,
                    errorType = null,
                    subtitle = file.file,
                    subject = file.file.substringAfterLast('/').ifBlank { file.file },
                    patches = listOf(file),
                    todos = emptyList(),
                    startedAt = call.startedAt,
                    completedAt = call.completedAt,
                    metadataJson = null,
                ),
            )
        }

        if (call.failed && !attachedError) {
            out += ChatRow.Tool(
                "${row.key}:error",
                call.copy(
                    name = "execute",
                    status = "error",
                    inputJson = "",
                    output = call.output.takeIf { it.isNotBlank() }.orEmpty(),
                    subtitle = "",
                    subject = null,
                    patches = emptyList(),
                    todos = emptyList(),
                    questions = emptyList(),
                    questionAnswers = emptyList(),
                    innerCalls = emptyList(),
                ),
            )
        }
        return out.ifEmpty { listOf(row) }
    }

    /** "Đọc 3 · Sửa 2 · Tìm tệp 1", in the order the tools first appear. */
    fun summary(rows: List<ChatRow.Tool>): String {
        val counts = LinkedHashMap<ToolKind, Int>()
        for (row in rows) {
            val kind = ChatTools.kindOf(row.call.name)
            counts[kind] = (counts[kind] ?: 0) + row.call.repeatCount
        }
        return counts.entries.joinToString(" · ") { (kind, count) ->
            ChatTools.shortLabel(kind).replaceFirstChar { it.uppercase() } + " " + count
        }
    }

    fun samePath(file: String, input: String): Boolean =
        input.isNotBlank() &&
            (file == input || file.endsWith("/$input") || input.endsWith("/$file"))

    private fun firstInputString(json: String, vararg keys: String): String? {
        if (json.isBlank()) return null
        val objectValue = runCatching { JSONObject(json) }.getOrNull() ?: return null
        for (key in keys) {
            val value = objectValue.optString(key, "")
            if (value.isNotBlank()) return value
        }
        return null
    }
}
