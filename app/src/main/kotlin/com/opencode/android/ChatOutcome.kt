package com.opencode.android

import org.json.JSONObject
import java.util.Locale

/**
 * How the last finished turn of a session ended.
 *
 * The background notifier needs more than "the session stopped running": a finished turn can be a
 * normal reply, a provider rate limit, a connection problem, a generic failure or an interruption.
 * [detail] is either a short preview of the reply or the provider error message.
 */
data class ChatTurnOutcome(
    val kind: Kind,
    /** Human readable error or the start of the reply, empty when the server returned neither. */
    val detail: String = "",
    /** Error type reported by the server, for example `rate_limit`; empty when there was none. */
    val errorType: String = "",
) {
    enum class Kind {
        /** The agent produced a reply and settled normally. */
        COMPLETED,

        /** The provider rejected the request because of a rate limit, quota or usage cap. */
        RATE_LIMITED,

        /** The agent could not reach the model provider (network, DNS, TLS, timeout). */
        CONNECTION,

        /** Any other turn-level failure. */
        FAILED,

        /** The user stopped the turn; no notification is useful in that case. */
        ABORTED,
    }
}

/**
 * Classifies the newest message of a session.
 *
 * OpenCode records a failed turn on the assistant message (`error`/`retry`) and/or on the trailing
 * `idle` message (`outcome`/`error`), so both places are inspected. The parser is pure and
 * tolerant: an unknown payload returns null instead of inventing a successful result, which keeps
 * the notification honest when the server changes shape.
 */
object ChatOutcomeParser {

    private const val OUTCOME_SUCCEEDED = "succeeded"

    private val WHITESPACE = Regex("\\s+")

    private val ABORT_MARKERS = listOf(
        "aborted by the user", "aborted by user", "user aborted",
        "cancelled by the user", "canceled by the user", "cancelled by user", "canceled by user",
        "user cancelled", "user canceled", "user stopped", "stopped by user",
        "interrupted by the user", "interrupted by user", "operation was aborted",
    )

    /** Exact outcomes the server records for an interruption. */
    private val ABORT_OUTCOMES = setOf("aborted", "cancelled", "canceled", "interrupted")

    /**
     * Providers and SDKs spell the same condition differently, so the type and the message are
     * both searched instead of depending on one producer.
     */
    private val RATE_LIMIT_MARKERS = listOf(
        "rate limit", "rate_limit", "ratelimit", "too many requests", "429",
        "quota", "resource_exhausted", "insufficient_quota", "usage limit",
        "usage_limit", "limit reached", "overloaded", "credits", "billing",
        "hạn mức", "giới hạn",
    )

    private val CONNECTION_MARKERS = listOf(
        "connection", "econnrefused", "econnreset", "etimedout", "enotfound",
        "network error", "networkerror", "fetch failed", "socket hang up",
        "unreachable", "no such host", "dns", "timed out", "timeout",
        "ssl", "tls", "certificate",
    )

    fun parse(root: JSONObject): ChatTurnOutcome? {
        val data = root.optJSONArray("data") ?: return null
        var idle: JSONObject? = null
        var assistant: JSONObject? = null
        // The message endpoint is ordered newest first: the first assistant message is the one the
        // user is waiting for, and a trailing idle note (if any) describes the same settled turn.
        for (index in 0 until data.length()) {
            val message = data.optJSONObject(index) ?: continue
            when (message.optString("type", "")) {
                "assistant" -> if (assistant == null) assistant = message
                "idle" -> if (idle == null) idle = message
            }
            if (assistant != null && idle != null) break
        }

        val idleOutcome = idle?.optString("outcome", "").orEmpty()
        // The trailing `idle` note is the server's summary of the turn. Its outcome is more
        // authoritative than an assistant `retry` object, which can remain in the transcript after
        // an earlier attempt failed and the next one succeeded.
        val idleFailure = failure(idle?.opt("error"))
        val assistantFailure = assistant?.let { failure(it.opt("error")) }
        val retryFailure = assistant?.optJSONObject("retry")
            ?.let { failure(it.opt("error")) }
        val authoritativeFailure = idleFailure ?: assistantFailure
        if (authoritativeFailure != null) return classify(authoritativeFailure, idleOutcome)

        if (idleOutcome == OUTCOME_SUCCEEDED) {
            return ChatTurnOutcome(
                ChatTurnOutcome.Kind.COMPLETED,
                assistant?.let(::replyPreview).orEmpty(),
            )
        }
        if (idleOutcome.isNotEmpty()) {
            // The server settled the turn without a structured error object. Surface its outcome
            // instead of claiming success.
            if (isAborted(idleOutcome)) {
                return ChatTurnOutcome(ChatTurnOutcome.Kind.ABORTED, idleOutcome)
            }
            return ChatTurnOutcome(ChatTurnOutcome.Kind.FAILED, idleOutcome)
        }

        if (retryFailure != null) return classify(retryFailure, idleOutcome)
        assistant ?: return null
        return ChatTurnOutcome(ChatTurnOutcome.Kind.COMPLETED, replyPreview(assistant))
    }

    private fun failure(value: Any?): Failure? {
        if (value == null || value == JSONObject.NULL) return null
        if (value is String) {
            val message = clean(value)
            return if (message.isEmpty()) null else Failure("", message)
        }
        if (value !is JSONObject) return null
        val data = value.optJSONObject("data")
        // OpenCode itself uses `name` + `data.message`; some SDKs surface `type` + `message`.
        val type = value.optString("type", "")
            .ifBlank { value.optString("name", "") }
            .trim()
        var rawMessage = value.optString("message", "").trim()
        if (rawMessage.isEmpty()) rawMessage = data?.optString("message", "").orEmpty().trim()
        if (rawMessage.isEmpty()) {
            // A plain string in `data` is the next best description.
            rawMessage = (value.opt("data") as? String).orEmpty().trim()
        }
        if (rawMessage.isEmpty()) {
            // Without a message, a status code still classifies a 429/quota response.
            val code = data?.opt("statusCode")
                ?: data?.opt("status")
                ?: value.opt("statusCode")
                ?: value.opt("status")
            if (code != null && code != JSONObject.NULL) rawMessage = code.toString()
        }
        val message = clean(rawMessage)
        if (type.isEmpty() && message.isEmpty()) return null
        return Failure(type, message)
    }

    /** Provider messages often append the raw response body after a `{`; it is noise in a… */
    private fun clean(raw: String): String =
        raw.substringBefore("{").trim().trimEnd(':')

    private fun classify(failure: Failure, idleOutcome: String): ChatTurnOutcome {
        val text = "${failure.type} ${failure.message}".lowercase(Locale.ROOT)
        val type = failure.type.lowercase(Locale.ROOT)
        val kind = when {
            // The server's own outcome wins over the wording of the error.
            isAborted(idleOutcome) -> ChatTurnOutcome.Kind.ABORTED
            // A provider limit can mention a timeout or a dropped request; it is still a limit.
            RATE_LIMIT_MARKERS.any { text.contains(it) } -> ChatTurnOutcome.Kind.RATE_LIMITED
            CONNECTION_MARKERS.any { text.contains(it) } -> ChatTurnOutcome.Kind.CONNECTION
            ABORT_MARKERS.any { text.contains(it) } -> ChatTurnOutcome.Kind.ABORTED
            // Error types such as `MessageAbortedError` carry the interruption only in the type.
            isAbortType(type) -> ChatTurnOutcome.Kind.ABORTED
            else -> ChatTurnOutcome.Kind.FAILED
        }
        return ChatTurnOutcome(kind, failure.message, failure.type)
    }

    private fun isAbortType(type: String): Boolean =
        type.contains("abort") || type.contains("cancel") || type.contains("interrupt")

    private fun replyPreview(message: JSONObject): String {
        val text = StringBuilder()
        message.optJSONArray("content")?.let { content ->
            for (index in 0 until content.length()) {
                val part = content.optJSONObject(index) ?: continue
                if (part.optString("type", "") != "text") continue
                val chunk = part.optString("text", "")
                if (chunk.isBlank()) continue
                if (text.isNotEmpty()) text.append('\n')
                text.append(chunk)
            }
        }
        if (text.isEmpty()) text.append(message.optString("text", ""))
        return collapse(text.toString())
    }

    private fun collapse(text: String): String = text.replace(WHITESPACE, " ").trim()

    private fun isAborted(text: String): Boolean {
        if (text.isEmpty()) return false
        val lower = text.lowercase(Locale.ROOT).trim()
        if (lower in ABORT_OUTCOMES) return true
        return ABORT_MARKERS.any { lower.contains(it) }
    }

    private data class Failure(val type: String, val message: String)
}
