package com.opencode.android

import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Client for the loopback HTTP API of the OpenCode server.
 *
 * The 2.x server protects `/api/...` with HTTP Basic auth (`opencode:<server password>`). Every
 * method here is blocking and must be called from a background thread; transport, auth and error
 * handling live in [LoopbackHttp] so this object only parses the OpenCode payloads.
 */
object OpenCodeApi {

    private const val TAG = "OpenCodeApi"
    private const val SESSION_PATH = "/api/session"
    private const val ACTIVE_PATH = "/api/session/active"

    data class Session(
        val id: String,
        val title: String,
        val directory: String,
        val agent: String,
        val model: String,
        val updated: Long,
        /** Last time the server started work on the session, ms since the epoch. */
        val busy: Long = 0L,
        /** Last time the session went idle, ms since the epoch. */
        val idle: Long = 0L,
        /** Result of the last turn (`succeeded`, …), empty while none has finished. */
        val outcome: String = "",
        /** True when `/api/session/active` lists the session: the authoritative running state. */
        val active: Boolean = false,
    ) {
        /**
         * True while the agent is working. `/api/session/active` is the authority; the timestamps
         * are only a fallback for callers that could not read it, and the most recent of `busy`
         * and `idle` tells the state.
         */
        val running: Boolean get() = active || busy > idle
    }

    fun sessionList(port: Int, secret: String, timeoutMs: Int = 5000): List<Session>? {
        // Top-level sessions only: `/api/session` without a parent filter also returns the child
        // transcripts spawned by `task`/`subagent` tool calls, which are not chats the user opens.
        val path = "$SESSION_PATH?parentID=null&archived=false&order=desc&limit=100"
        val body = body(port, path, secret, timeoutMs) ?: return null
        return try {
            val data = JSONObject(body).optJSONArray("data") ?: JSONArray()
            val sessions = ArrayList<Session>(data.length())
            for (index in 0 until data.length()) {
                data.optJSONObject(index)?.let { sessions.add(parseSession(it)) }
            }
            sessions.sortedByDescending { it.updated }
        } catch (e: Exception) {
            Log.w(TAG, "Could not parse the session list", e)
            null
        }
    }

    /**
     * Ids with a run in flight, from `/api/session/active`. Returns null when the request failed so
     * the caller can tell "nothing is running" apart from "the server did not answer"; reporting
     * every session as finished after a failed read would post false completion notifications.
     */
    fun activeSessionIds(port: Int, secret: String, timeoutMs: Int = 5000): Set<String>? {
        val payload = body(port, ACTIVE_PATH, secret, timeoutMs) ?: return null
        return try {
            val data = JSONObject(payload).optJSONObject("data") ?: return emptySet()
            val result = LinkedHashSet<String>()
            val keys = data.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                if (key.startsWith("ses_")) result += key
            }
            result
        } catch (e: Exception) {
            Log.w(TAG, "Could not parse the active sessions", e)
            null
        }
    }

    fun session(port: Int, secret: String, id: String, timeoutMs: Int = 5000): Session? {
        if (id.isEmpty()) return null
        val body = body(port, "$SESSION_PATH/$id", secret, timeoutMs) ?: return null
        return try {
            JSONObject(body).optJSONObject("data")?.let { parseSession(it) }
        } catch (e: Exception) {
            Log.w(TAG, "Could not parse the session $id", e)
            null
        }
    }

    /** Result of [createSession]: the HTTP status and the id when the server returned one. */
    data class SessionCreation(val code: Int, val id: String?) {
        val ok: Boolean get() = code in 200..299
    }

    /**
     * Create a session in [directory]. The server derives the project list from the sessions, so
     * opening a folder this way makes it appear in the chat's project list.
     *
     * The id is needed by the caller that wants to open the new chat immediately; a caller that
     * only registers the project can check [SessionCreation.ok].
     */
    fun createSession(port: Int, secret: String, directory: String): SessionCreation {
        val payload = JSONObject()
            .put("location", JSONObject().put("directory", directory))
            .toString()
        val response = LoopbackHttp.post(
            port = port,
            path = SESSION_PATH,
            secret = secret,
            body = payload,
            timeoutMs = 15000,
        )
        val id = try {
            response.body?.let { body ->
                JSONObject(body).optJSONObject("data")
                    ?.optString("id", "")
                    ?.trim()
                    ?.takeIf { it.startsWith("ses_") }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not parse the created session", e)
            null
        }
        return SessionCreation(response.code, id)
    }

    /** The latest OpenCode version published for this device, or null when offline. */
    fun latestVersion(): String? = OpenCodeRelease.latestVersion()

    /** Human readable age of a session, used by the notification and the session list. */
    fun relativeAge(updated: Long): String {
        if (updated <= 0L) return ""
        val minutes = TimeUnit.MILLISECONDS.toMinutes(System.currentTimeMillis() - updated)
        return when {
            minutes < 1 -> "vừa xong"
            minutes < 60 -> "$minutes phút trước"
            minutes < 1440 -> "${TimeUnit.MINUTES.toHours(minutes)} giờ trước"
            else -> "${TimeUnit.MINUTES.toDays(minutes)} ngày trước"
        }
    }

    /** Human readable duration since [since], used for a session that is working. */
    fun elapsed(since: Long): String {
        if (since <= 0L) return ""
        return duration(since, System.currentTimeMillis())
    }

    /** Compact duration between two timestamps, used for finished tool calls and replies. */
    fun duration(startedAt: Long, completedAt: Long): String {
        if (startedAt <= 0L || completedAt <= startedAt) return ""
        val millis = completedAt - startedAt
        val seconds = TimeUnit.MILLISECONDS.toSeconds(millis).coerceAtLeast(0L)
        return when {
            millis < 1_000L -> "$millis ms"
            seconds < 60 -> "$seconds giây"
            seconds < 3600 -> "${seconds / 60} phút"
            seconds < 86_400 -> {
                val hours = seconds / 3600
                val minutes = (seconds % 3600) / 60
                if (minutes == 0L) "$hours giờ" else "$hours giờ $minutes phút"
            }
            else -> "${seconds / 86_400} ngày"
        }
    }

    private fun body(port: Int, path: String, secret: String, timeoutMs: Int): String? {
        val response = LoopbackHttp.get(port, path, secret, timeoutMs = timeoutMs)
        if (!response.ok) {
            if (response.code >= 0) Log.w(TAG, "HTTP ${response.code} for $path")
            return null
        }
        return response.body
    }

    private fun parseSession(item: JSONObject): Session {
        val location = item.optJSONObject("location")
        val model = item.optJSONObject("model")
        val time = item.optJSONObject("time")
        val modelName = model?.optString("id", "").orEmpty()
        val provider = model?.optString("providerID", "").orEmpty()
        return Session(
            id = item.optString("id", ""),
            title = item.optString("title", "").ifEmpty { "Phiên chưa đặt tên" },
            directory = location?.optString("directory", "").orEmpty(),
            agent = item.optString("agent", ""),
            model = if (provider.isEmpty()) modelName else "$provider/$modelName",
            updated = time?.optLong("updated", 0L) ?: 0L,
            busy = time?.optLong("busy", 0L) ?: 0L,
            idle = time?.optLong("idle", 0L) ?: 0L,
            outcome = item.optString("outcome", ""),
        )
    }
}
