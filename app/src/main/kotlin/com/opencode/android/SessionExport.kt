package com.opencode.android

import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

/**
 * Turns `GET /api/experimental/session/{id}/export` into the Markdown transcript the reference
 * client shares. JSON export is the server's `SessionTransfer` payload, pretty printed.
 *
 * The converter is pure so its shape can be unit tested without a server or a View.
 */
internal fun sessionExportMarkdown(root: JSONObject): String {
    val transfer = root.optJSONObject("data") ?: root
    val info = transfer.optJSONObject("info") ?: JSONObject()
    val messages = transfer.optJSONArray("messages") ?: JSONArray()
    val body = StringBuilder()
    for (index in 0 until messages.length()) {
        val message = messages.optJSONObject(index) ?: continue
        val section = when (message.optString("type")) {
            "user" -> "## User\n\n" + message.optString("text")
            "shell" -> {
                val output = message.optJSONObject("output")?.optString("output").orEmpty()
                "## Shell\n\n```\n$ ${message.optString("command")}\n$output\n```"
            }
            "assistant" -> assistantSection(message.optJSONArray("content"))
            else -> null
        }
        if (section.isNullOrBlank()) continue
        if (body.isNotEmpty()) body.append("\n\n---\n\n")
        body.append(section)
    }
    val title = info.optString("title").ifBlank { "Session" }
    val header = StringBuilder("# ").append(title)
    header.append("\n\n**Session ID:** ").append(info.optString("id"))
    val time = info.optJSONObject("time")
    appendTime(header, "Created", time?.optLong("created", 0L) ?: 0L)
    appendTime(header, "Updated", time?.optLong("updated", 0L) ?: 0L)
    return header.append("\n\n---\n\n").append(body).append('\n').toString()
}

internal fun sessionExportJson(root: JSONObject): String {
    val transfer = root.optJSONObject("data") ?: root
    return transfer.toString(2) + "\n"
}

/** A share-sheet file name: no path separators, control characters or runs of spaces. */
internal fun sessionExportFileName(title: String, extension: String): String {
    val unsafe = "/\\:?%*|\"<>".toSet()
    val cleaned = buildString {
        title.forEach { ch ->
            append(if (ch in unsafe || ch.isWhitespace() || ch.isISOControl()) ' ' else ch)
        }
    }
    val base = cleaned.split(' ').filter { it.isNotEmpty() }.joinToString(" ")
        .ifBlank { "Session" }
        .take(80)
    return "$base.$extension"
}

private fun assistantSection(content: JSONArray?): String? {
    if (content == null) return null
    val parts = ArrayList<String>()
    for (index in 0 until content.length()) {
        val part = content.optJSONObject(index) ?: continue
        when (part.optString("type")) {
            "text" -> part.optString("text").takeIf { it.isNotBlank() }?.let { parts += it }
            "tool" -> {
                val state = part.optJSONObject("state") ?: JSONObject()
                val input = state.opt("input")?.toString().orEmpty()
                val output = when (state.optString("status")) {
                    "error" -> state.optJSONObject("error")?.optString("message").orEmpty()
                    "streaming" -> ""
                    else -> {
                        val entries = state.optJSONArray("content")
                        val texts = ArrayList<String>()
                        if (entries != null) {
                            for (entryIndex in 0 until entries.length()) {
                                val entry = entries.optJSONObject(entryIndex) ?: continue
                                val text = if (entry.optString("type") == "text") {
                                    entry.optString("text")
                                } else {
                                    entry.optString("name", entry.optString("uri"))
                                }
                                if (text.isNotBlank()) texts += text
                            }
                        }
                        texts.joinToString("\n")
                    }
                }
                parts += "**Tool: ${part.optString("name", "tool")}**\n\n" +
                    "**Input:**\n```json\n$input\n```\n\n$output"
            }
        }
    }
    if (parts.isEmpty()) return null
    return "## Assistant\n\n" + parts.joinToString("\n\n")
}

private fun appendTime(header: StringBuilder, label: String, milliseconds: Long) {
    if (milliseconds <= 0L) return
    val date = Instant.ofEpochMilli(milliseconds).atZone(ZoneId.systemDefault())
    header.append("\n**").append(label).append(":** ")
        .append(DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT).format(date))
}
