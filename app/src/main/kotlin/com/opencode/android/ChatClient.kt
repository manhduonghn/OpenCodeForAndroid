package com.opencode.android

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import java.security.SecureRandom
import java.util.Base64
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

/**
 * Blocking client for the native chat. All methods must run off the UI thread.
 *
 * Authentication is the same HTTP Basic password the runtime writes for the local server; pairing
 * tokens and cookies are only needed by a browser and would add a second credential to keep in
 * sync.
 */
class ChatClient(
    private val port: Int,
    @Volatile var secret: String,
) {

    class ChatApiException(message: String, val statusCode: Int = -1) : Exception(message)

    /**
     * A file the composer sends inline. The server accepts a `data:` URI in a prompt's `files`
     * array, which keeps the native client from having to stage uploads through a temp directory.
     */
    data class OutgoingAttachment(
        val name: String,
        val mime: String,
        val data: ByteArray,
    ) {
        override fun equals(other: Any?): Boolean =
            other is OutgoingAttachment && other.name == name && other.mime == mime &&
                other.data.contentEquals(data)

        override fun hashCode(): Int = 31 * name.hashCode() + data.contentHashCode()
    }

    data class ModelOption(
        val id: String,
        val modelId: String,
        val providerId: String,
        val name: String,
        val variants: List<String>,
    ) {
        val label: String get() = name.ifBlank { modelId }
    }

    data class AgentOption(
        val id: String,
        val name: String,
        val description: String,
        val mode: String,
    )

    /** A slash command from `GET /api/command`. */
    data class CommandOption(
        val name: String,
        val description: String,
    )

    /** A file suggestion from `GET /api/fs/find`, used by `@` mentions. */
    data class FileOption(
        val relativePath: String,
        val absolutePath: String,
        val directory: String,
    ) {
        val name: String
            get() = relativePath.trimEnd('/').substringAfterLast('/')
    }

    /** A skill from `GET /api/skill`, used by `@` mentions. */
    data class SkillOption(
        val id: String,
        val name: String,
        val description: String,
    )

    /**
     * A `@file` mention carried by a prompt. [start]/[end] are offsets into the sent text and
     * must cover the literal `@path` token the server should treat as the mention.
     */
    data class MentionFile(
        val uri: String,
        val name: String,
        val description: String,
        val start: Int,
        val end: Int,
    )

    /** An `@agent` or `@skill` mention span in the sent text. */
    data class MentionTarget(
        val id: String,
        val start: Int,
        val end: Int,
    )

    private val random = SecureRandom()
    private val messageCounter = AtomicInteger(0)

    // ------------------------------------------------------------------ sessions

    fun sessions(): List<ChatSession> {
        val root = get("/api/session?parentID=null&archived=false&order=desc&limit=100")
        val parsed = ChatParser.parseSessions(root)
        // `/api/session/active` is the only authority for "a run is in flight"; the list payload
        // has no idle watermark, so without this every session that ever ran would look busy.
        val activeIds = runCatching { activeSessionIds() }.getOrDefault(emptySet())
        return parsed.map { session -> session.copy(active = session.id in activeIds) }
    }

    fun session(id: String): ChatSession {
        val root = get("/api/session/${encode(id)}")
        val data = root.optJSONObject("data")
            ?: throw ChatApiException("Không đọc được thông tin phiên")
        return ChatParser.parseSession(data)
    }

    /**
     * The direct child sessions of [parentID], i.e. the transcripts spawned by its `task`/`subagent`
     * tool calls. Running state comes from `/api/session/active` for the same reason as [sessions].
     */
    fun childSessions(parentID: String): List<ChatSession> {
        val root = get("/api/session?parentID=${encode(parentID)}&archived=false&order=desc&limit=100")
        val parsed = ChatParser.parseSessions(root)
        val activeIds = runCatching { activeSessionIds() }.getOrDefault(emptySet())
        return parsed.map { session -> session.copy(active = session.id in activeIds) }
    }

    /** IDs of the sessions with a run in flight. `/api/session/active` is the server's answer. */
    fun activeSessionIds(): Set<String> {
        val data = get("/api/session/active").optJSONObject("data") ?: return emptySet()
        val result = LinkedHashSet<String>()
        val keys = data.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            if (key.startsWith("ses_")) result += key
        }
        return result
    }

    fun messages(sessionID: String, cursor: String? = null, limit: Int = 60): ChatPage {
        val path = if (cursor.isNullOrEmpty()) {
            "/api/session/${encode(sessionID)}/message?order=desc&limit=$limit"
        } else {
            "/api/session/${encode(sessionID)}/message?limit=$limit&cursor=${encode(cursor)}"
        }
        return ChatParser.parseMessages(get(path))
    }

    /** One page of a shell's combined output. [cursor] and [size] are absolute byte offsets. */
    data class ShellOutputPage(val output: String, val cursor: Int, val size: Int)

    data class ShellInfo(val id: String, val status: String, val exit: Int?)

    /**
     * Tails the capture the server keeps for a running shell. Passing [Int.MAX_VALUE] as the
     * cursor probes the capture's size without reading it, which is how a late follower starts
     * at the newest bytes instead of the whole file.
     */
    fun shellOutput(shellID: String, directory: String, cursor: Int, limit: Int): ShellOutputPage {
        val query = StringBuilder()
        if (directory.isNotBlank()) {
            query.append("location%5Bdirectory%5D=").append(encode(directory))
        }
        if (query.isNotEmpty()) query.append('&')
        query.append("cursor=").append(cursor).append("&limit=").append(limit)
        val root = get("/api/shell/${encode(shellID)}/output?$query", timeoutMs = 20_000)
        val data = root.optJSONObject("data")
            ?: throw ChatApiException("Không đọc được đầu ra của shell")
        return ShellOutputPage(
            output = data.optString("output", ""),
            cursor = data.optInt("cursor", cursor),
            size = data.optInt("size", 0),
        )
    }

    /** The shell's own status, used to stop following a capture once the command exits. */
    fun shellInfo(shellID: String, directory: String): ShellInfo {
        val root = get("/api/shell/${encode(shellID)}${location(directory)}")
        val data = root.optJSONObject("data")
            ?: throw ChatApiException("Không đọc được trạng thái shell")
        return ShellInfo(
            id = data.optString("id", shellID),
            status = data.optString("status", ""),
            exit = if (data.has("exit") && !data.isNull("exit")) data.optInt("exit", 0) else null,
        )
    }

    /** Terminates the shell and discards its retained output, like the server's DELETE route. */
    fun stopShell(shellID: String, directory: String) {
        send("DELETE", "/api/shell/${encode(shellID)}${location(directory)}", null)
    }

    /**
     * How the newest settled turn of [sessionID] ended. The background notifier calls this after
     * `/api/session/active` reports that the run left the active set; it reads the real message
     * error instead of guessing from the session timestamps.
     */
    fun turnOutcome(sessionID: String, timeoutMs: Int = 5_000): ChatTurnOutcome? {
        val path = "/api/session/${encode(sessionID)}/message?order=desc&limit=8"
        return ChatOutcomeParser.parse(get(path, timeoutMs))
    }

    /**
     * The ids of the sessions below [rootID]. A question asked by a subagent blocks that child
     * session, so the parent transcript has to know the whole family to surface it. The server
     * lists sessions by `parentID`, so this walks the tree level by level with a depth and size
     * cap; a failed level is skipped rather than failing the whole read.
     */
    fun descendantSessionIds(rootID: String, maxDepth: Int = 4, maxSessions: Int = 200): Set<String> {
        val result = LinkedHashSet<String>()
        val visited = HashSet<String>()
        var frontier = listOf(rootID)
        var depth = 0
        while (frontier.isNotEmpty() && depth < maxDepth && result.size < maxSessions) {
            val next = ArrayList<String>()
            for (parent in frontier) {
                if (!visited.add(parent)) continue
                val root = runCatching {
                    get("/api/session?parentID=${encode(parent)}&archived=false&order=desc&limit=100")
                }.getOrNull() ?: continue
                val data = root.optJSONArray("data") ?: continue
                for (index in 0 until data.length()) {
                    val id = data.optJSONObject(index)
                        ?.optString("id", "")
                        ?.takeIf { it.isNotEmpty() }
                        ?: continue
                    if (result.size >= maxSessions) break
                    if (result.add(id)) next += id
                }
            }
            frontier = next
            depth++
        }
        return result
    }

    fun createSession(directory: String): ChatSession {
        val body = JSONObject()
            .put("location", JSONObject().put("directory", directory))
            .toString()
        val root = send("POST", "/api/session", body)
        val data = root?.optJSONObject("data")
            ?: throw ChatApiException("Máy chủ không trả về phiên mới")
        return ChatParser.parseSession(data)
    }

    fun renameSession(id: String, title: String) {
        send(
            "PATCH",
            "/api/session/${encode(id)}",
            JSONObject().put("title", title).toString(),
        )
    }

    fun archiveSession(id: String) {
        send(
            "PATCH",
            "/api/session/${encode(id)}",
            JSONObject().put("archived", true).toString(),
        )
    }

    fun deleteSession(id: String) {
        send("DELETE", "/api/session/${encode(id)}", null)
    }

    fun compactSession(id: String) {
        send("POST", "/api/session/${encode(id)}/compact", "{}")
    }

    /** The full session transfer payload for export (`GET /api/experimental/session/{id}/export`). */
    fun exportSession(id: String): JSONObject =
        get("/api/experimental/session/${encode(id)}/export", EXPORT_TIMEOUT_MS)

    /** Prompts still waiting in the session's inbox (`GET /api/session/{id}/inbox`). */
    fun pendingInputs(sessionID: String): List<PendingInput> =
        ChatParser.parsePendingInputs(get("/api/session/${encode(sessionID)}/inbox"))

    /** Switch a waiting prompt between `steer` and `queue` (`PATCH …/inbox/{input}`). */
    fun setPendingInputDelivery(sessionID: String, inputID: String, delivery: String) {
        send(
            "PATCH",
            "/api/session/${encode(sessionID)}/inbox/${encode(inputID)}",
            JSONObject().put("delivery", delivery).toString(),
        )
    }

    /** Remove a waiting prompt (`DELETE …/inbox/{input}`). */
    fun cancelPendingInput(sessionID: String, inputID: String) {
        send("DELETE", "/api/session/${encode(sessionID)}/inbox/${encode(inputID)}", null)
    }

    // ------------------------------------------------------------------ prompts

    fun sendPrompt(
        sessionID: String,
        text: String,
        attachments: List<OutgoingAttachment> = emptyList(),
        mentions: List<MentionFile> = emptyList(),
        agentMentions: List<MentionTarget> = emptyList(),
        skillMentions: List<MentionTarget> = emptyList(),
        delivery: String? = null,
    ) {
        val body = JSONObject().put("id", newMessageID())
        if (delivery != null) body.put("delivery", delivery)
        if (attachments.isEmpty() && mentions.isEmpty() &&
            agentMentions.isEmpty() && skillMentions.isEmpty()
        ) {
            body.put("text", text)
        } else {
            val files = JSONArray()
            val references = JSONArray()
            val modelText = StringBuilder(text)
            attachments.forEach { attachment ->
                val dataURL = "data:${attachment.mime};base64," +
                    Base64.getEncoder().encodeToString(attachment.data)
                files.put(
                    JSONObject()
                        .put("uri", dataURL)
                        .put("name", attachment.name),
                )
                references.put(
                    JSONObject()
                        .put("name", attachment.name)
                        .put("mime", attachment.mime)
                        .put("path", attachment.name),
                )
                if (modelText.isNotEmpty()) modelText.append('\n')
                modelText.append("Attached file: `").append(attachment.name).append('`')
            }
            mentions.forEach { mention ->
                files.put(
                    JSONObject()
                        .put("uri", mention.uri)
                        .put("name", mention.name)
                        .put("description", mention.description)
                        .put(
                            "mention",
                            JSONObject()
                                .put("text", text.substring(mention.start, mention.end))
                                .put("start", mention.start)
                                .put("end", mention.end),
                        ),
                )
            }
            // `displayText` is what the transcript shows; the reference lines are model-visible
            // only. Desktop clients use the same shape, so the reply renders cleanly elsewhere.
            body.put("text", modelText.toString())
            if (files.length() > 0) body.put("files", files)
            if (agentMentions.isNotEmpty()) {
                body.put("agents", mentionTargets(text, agentMentions, "name"))
            }
            if (skillMentions.isNotEmpty()) {
                body.put("skills", mentionTargets(text, skillMentions, "id"))
            }
            if (attachments.isNotEmpty()) {
                body.put(
                    "metadata",
                    JSONObject()
                        .put("displayText", text)
                        .put("attachments", references),
                )
            }
        }
        send("POST", "/api/session/${encode(sessionID)}/prompt", body.toString())
    }

    /**
     * Runs a slash command (`POST /api/session/{id}/command`). The command gets the text after
     * its name, so arguments typed in the composer reach the command unchanged.
     */
    fun runCommand(
        sessionID: String,
        name: String,
        text: String,
        attachments: List<OutgoingAttachment> = emptyList(),
        mentions: List<MentionFile> = emptyList(),
        agentMentions: List<MentionTarget> = emptyList(),
        skillMentions: List<MentionTarget> = emptyList(),
        delivery: String? = null,
    ) {
        val body = JSONObject().put("name", name).put("text", text)
        if (delivery != null) body.put("delivery", delivery)
        val files = JSONArray()
        attachments.forEach { attachment ->
            val dataURL = "data:${attachment.mime};base64," +
                Base64.getEncoder().encodeToString(attachment.data)
            files.put(JSONObject().put("uri", dataURL).put("name", attachment.name))
        }
        mentions.forEach { mention ->
            files.put(
                JSONObject()
                    .put("uri", mention.uri)
                    .put("name", mention.name)
                    .put("description", mention.description)
                    .put(
                        "mention",
                        JSONObject()
                            .put("text", text.substring(mention.start, mention.end))
                            .put("start", mention.start)
                            .put("end", mention.end),
                    ),
            )
        }
        if (files.length() > 0) body.put("files", files)
        if (agentMentions.isNotEmpty()) {
            body.put("agents", mentionTargets(text, agentMentions, "name"))
        }
        if (skillMentions.isNotEmpty()) {
            body.put("skills", mentionTargets(text, skillMentions, "id"))
        }
        send("POST", "/api/session/${encode(sessionID)}/command", body.toString())
    }

    fun interrupt(sessionID: String) {
        send("POST", "/api/session/${encode(sessionID)}/interrupt?resume=true", null)
    }

    fun switchModel(sessionID: String, model: ModelOption, variant: String?) {
        val modelBody = JSONObject()
            .put("id", model.modelId)
            .put("providerID", model.providerId)
        if (!variant.isNullOrEmpty()) modelBody.put("variant", variant)
        send(
            "POST",
            "/api/session/${encode(sessionID)}/model",
            JSONObject().put("model", modelBody).toString(),
        )
    }

    fun switchAgent(sessionID: String, agentID: String) {
        send(
            "POST",
            "/api/session/${encode(sessionID)}/agent",
            JSONObject().put("agent", agentID).toString(),
        )
    }

    // ------------------------------------------------------------------ pending attention

    fun permissions(directory: String, timeoutMs: Int = READ_TIMEOUT_MS): List<PermissionRequest> =
        ChatParser.parsePermissions(
            get("/api/permission/request${location(directory)}", timeoutMs),
        )

    fun forms(directory: String, timeoutMs: Int = READ_TIMEOUT_MS): List<FormRequest> =
        ChatParser.parseForms(get("/api/form${location(directory)}", timeoutMs))

    fun replyPermission(sessionID: String, requestID: String, decision: String, message: String? = null) {
        val body = JSONObject().put("decision", decision)
        if (!message.isNullOrBlank()) body.put("message", message)
        send(
            "POST",
            "/api/session/${encode(sessionID)}/permission/${encode(requestID)}/reply",
            body.toString(),
        )
    }

    fun replyForm(sessionID: String, formID: String, answer: JSONObject, directory: String? = null) {
        val query = if (sessionID == "global") location(directory.orEmpty()) else ""
        send(
            "POST",
            "/api/session/${encode(sessionID)}/form/${encode(formID)}/reply$query",
            JSONObject().put("answer", answer).toString(),
        )
    }

    fun cancelForm(sessionID: String, formID: String, message: String? = null, directory: String? = null) {
        val params = ArrayList<String>()
        if (sessionID == "global" && !directory.isNullOrBlank()) {
            params += "location%5Bdirectory%5D=${encode(directory)}"
        }
        if (!message.isNullOrBlank()) params += "message=${encode(message)}"
        val suffix = if (params.isEmpty()) "" else "?" + params.joinToString("&")
        send(
            "DELETE",
            "/api/session/${encode(sessionID)}/form/${encode(formID)}$suffix",
            null,
        )
    }

    // ------------------------------------------------------------------ catalog

    /** Slash commands available in [directory] (`GET /api/command`). */
    fun commands(directory: String): List<CommandOption> {
        val root = get("/api/command${location(directory)}")
        val data = root.optJSONArray("data") ?: return emptyList()
        val result = ArrayList<CommandOption>(data.length())
        for (index in 0 until data.length()) {
            val item = data.optJSONObject(index) ?: continue
            val name = item.optString("name", "")
            if (name.isEmpty()) continue
            result += CommandOption(name, item.optString("description", ""))
        }
        return result.sortedBy { it.name.lowercase(Locale.ROOT) }
    }

    /** Files under [directory] matching [query] (`GET /api/fs/find`), for `@` mentions. */
    fun findFiles(directory: String, query: String, limit: Int = 20): List<FileOption> {
        val base = if (directory.isBlank()) {
            "?"
        } else {
            "?location%5Bdirectory%5D=${encode(directory)}&"
        }
        val path = "/api/fs/find${base}query=${encode(query)}&type=file&limit=$limit"
        val root = get(path)
        val data = root.optJSONArray("data") ?: return emptyList()
        val rootDir = directory.removeSuffix("/")
        val result = ArrayList<FileOption>(data.length())
        for (index in 0 until data.length()) {
            val raw = data.optJSONObject(index)?.optString("path", "")
                ?: data.optString(index, "")
            if (raw.isEmpty()) continue
            val relative = raw.removePrefix("./").removePrefix("/")
            val absolute = if (raw.startsWith("/")) raw else "$rootDir/$relative"
            result += FileOption(relative, absolute, directory)
        }
        return result
    }

    fun models(directory: String): List<ModelOption> {
        val root = get("/api/model${location(directory)}")
        val data = root.optJSONArray("data") ?: return emptyList()
        val result = ArrayList<ModelOption>(data.length())
        for (index in 0 until data.length()) {
            data.optJSONObject(index)?.let { item ->
                parseModel(item)?.let { result += it }
            }
        }
        return result.sortedBy { it.label.lowercase(Locale.ROOT) }
    }

    /**
     * The model a session without an explicit selection runs as (`GET /api/model/default`).
     * It lets the composer name the model before the user has ever picked one.
     */
    fun defaultModel(directory: String): ModelOption? =
        get("/api/model/default${location(directory)}")
            .optJSONObject("data")
            ?.let { parseModel(it) }

    private fun parseModel(item: JSONObject): ModelOption? {
        val modelID = item.optString("modelID", item.optString("id", ""))
        val provider = item.optString("providerID", "")
        if (modelID.isEmpty() || provider.isEmpty()) return null
        if (item.has("enabled") && !item.optBoolean("enabled", true)) return null
        val status = item.optString("status", "active")
        if (status.isNotEmpty() && status != "active") return null
        val variants = ArrayList<String>()
        item.optJSONArray("variants")?.let { array ->
            for (variantIndex in 0 until array.length()) {
                val variant = array.optJSONObject(variantIndex) ?: continue
                variant.optString("id", "")
                    .takeIf { it.isNotEmpty() && it != "default" }
                    ?.let { variants += it }
            }
        }
        return ModelOption(
            id = item.optString("id", modelID),
            modelId = modelID,
            providerId = provider,
            name = item.optString("name", modelID),
            variants = variants,
        )
    }

    fun agents(directory: String): List<AgentOption> {
        val root = get("/api/agent${location(directory)}")
        val data = root.optJSONArray("data") ?: return emptyList()
        val result = ArrayList<AgentOption>(data.length())
        for (index in 0 until data.length()) {
            val item = data.optJSONObject(index) ?: continue
            if (item.optBoolean("hidden", false)) continue
            val id = item.optString("id", "")
            if (id.isEmpty()) continue
            val mode = item.optString("mode", "")
            if (mode == "subagent") continue
            result += AgentOption(
                id = id,
                name = item.optString("name", id),
                description = item.optString("description", ""),
                mode = mode,
            )
        }
        return result
    }

    /** Subagents offered by `@` autocomplete (`GET /api/agent`, mode not `primary`). */
    fun mentionAgents(directory: String): List<AgentOption> {
        val root = get("/api/agent${location(directory)}")
        val data = root.optJSONArray("data") ?: return emptyList()
        val result = ArrayList<AgentOption>(data.length())
        for (index in 0 until data.length()) {
            val item = data.optJSONObject(index) ?: continue
            if (item.optBoolean("hidden", false)) continue
            val mode = item.optString("mode", "")
            if (mode == "primary") continue
            val id = item.optString("id", item.optString("name", ""))
            if (id.isEmpty()) continue
            result += AgentOption(
                id = id,
                name = item.optString("name", id),
                description = item.optString("description", ""),
                mode = mode,
            )
        }
        return result.sortedBy { it.name.lowercase(Locale.ROOT) }
    }

    /** Skills offered by `@` autocomplete (`GET /api/skill`). */
    fun skills(directory: String): List<SkillOption> {
        val root = get("/api/skill${location(directory)}")
        val data = root.optJSONArray("data") ?: return emptyList()
        val result = ArrayList<SkillOption>(data.length())
        for (index in 0 until data.length()) {
            val item = data.optJSONObject(index) ?: continue
            val id = item.optString("id", "")
            if (id.isEmpty()) continue
            result += SkillOption(
                id = id,
                name = item.optString("name", id),
                description = item.optString("description", ""),
            )
        }
        return result.sortedBy { it.name.lowercase(Locale.ROOT) }
    }

    // ------------------------------------------------------------------ transport

    /** `[{name|id, mention:{text,start,end}}]` for an agent or skill mention array. */
    private fun mentionTargets(
        text: String,
        mentions: List<MentionTarget>,
        idKey: String,
    ): JSONArray {
        val array = JSONArray()
        mentions.forEach { mention ->
            array.put(
                JSONObject()
                    .put(idKey, mention.id)
                    .put(
                        "mention",
                        JSONObject()
                            .put("text", text.substring(mention.start, mention.end))
                            .put("start", mention.start)
                            .put("end", mention.end),
                    ),
            )
        }
        return array
    }

    private fun get(path: String, timeoutMs: Int = READ_TIMEOUT_MS): JSONObject {
        val response = LoopbackHttp.get(port, path, secret, timeoutMs = timeoutMs)
        return parse(response, path)
    }

    private fun send(method: String, path: String, body: String?): JSONObject? {
        val response = when (method) {
            "POST" -> LoopbackHttp.post(port, path, secret, body, timeoutMs = WRITE_TIMEOUT_MS)
            "PATCH" -> LoopbackHttp.patch(port, path, secret, body, timeoutMs = WRITE_TIMEOUT_MS)
            "DELETE" -> LoopbackHttp.delete(port, path, secret, body, timeoutMs = WRITE_TIMEOUT_MS)
            else -> throw ChatApiException("Phương thức không hỗ trợ: $method")
        }
        if (!response.successful) throw failure(response, path)
        val text = response.bodyOrEmpty
        if (text.isBlank()) return null
        return try {
            JSONObject(text)
        } catch (e: Exception) {
            null
        }
    }

    private fun parse(response: LoopbackHttp.Response, path: String): JSONObject {
        if (!response.successful) throw failure(response, path)
        val text = response.bodyOrEmpty
        return try {
            JSONObject(text)
        } catch (e: Exception) {
            throw ChatApiException("Máy chủ trả về dữ liệu không hợp lệ cho $path")
        }
    }

    private fun failure(response: LoopbackHttp.Response, path: String): ChatApiException {
        val body = response.bodyOrEmpty
        val message = try {
            val json = JSONObject(body)
            val detail = json.optString("message", "")
            val tag = json.optString("_tag", "")
            when {
                detail.isNotEmpty() -> detail
                tag.isNotEmpty() -> tag
                else -> body.take(220)
            }
        } catch (e: Exception) {
            body.take(220)
        }
        val code = response.code
        return ChatApiException(
            if (message.isBlank()) "Máy chủ trả về HTTP $code" else message,
            code,
        )
    }

    private fun location(directory: String): String {
        if (directory.isBlank()) return ""
        return "?location%5Bdirectory%5D=${encode(directory)}"
    }

    private fun encode(value: String): String =
        URLEncoder.encode(value, "UTF-8").replace("+", "%20")

    /** The server admits message IDs in its own shape: `msg_`, time, then 14 base62 letters. */
    private fun newMessageID(): String {
        val alphabet = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz"
        val counter = messageCounter.incrementAndGet() and 0xfff
        val tick = System.currentTimeMillis() * 0x1000 + counter
        val timePart = String.format(Locale.US, "%012x", tick and 0xFFFFFFFFFFFFL)
        val randomPart = buildString {
            repeat(14) { append(alphabet[random.nextInt(alphabet.length)]) }
        }
        return "msg_$timePart$randomPart"
    }

    companion object {
        private const val READ_TIMEOUT_MS = 12_000
        private const val WRITE_TIMEOUT_MS = 30_000
        private const val EXPORT_TIMEOUT_MS = 60_000
    }
}

/**
 * `file://` URI with a percent-encoded absolute path, matching the mention URIs desktop clients
 * send. The server resolves the path against the session directory.
 */
internal fun mentionFileUri(path: String): String {
    val absolute = if (path.startsWith("/")) path else File(path).absolutePath
    val out = StringBuilder("file://")
    val allowed = "-._~!$&'()*+,;=:@/"
    for (byte in absolute.toByteArray(Charsets.UTF_8)) {
        val code = byte.toInt() and 0xFF
        val ch = code.toChar()
        if (code < 0x80 && (ch.isLetterOrDigit() || ch in allowed)) {
            out.append(ch)
        } else {
            out.append('%').append(String.format(Locale.US, "%02X", code))
        }
    }
    return out.toString()
}
