package com.opencode.android

import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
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
    private const val UPDATE_URL = "https://opencode.ai/update/api/latest/cli/npm"
    private const val SESSION_PATH = "/api/session"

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
    ) {
        /**
         * True while the agent is working: the server writes a new `busy` time when a turn starts
         * and an `idle` time when it ends, so the most recent of the two tells the state.
         */
        val running: Boolean get() = busy > idle
    }

    fun sessionList(port: Int, secret: String, timeoutMs: Int = 5000): List<Session>? {
        val body = body(port, SESSION_PATH, secret, timeoutMs) ?: return null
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

    /**
     * Create a session in [directory]. The server derives the project list from the sessions, so
     * opening a folder this way makes it appear in the web UI.
     *
     * @return the HTTP status code of the request.
     */
    fun createSession(port: Int, secret: String, directory: String): Int {
        val payload = JSONObject()
            .put("location", JSONObject().put("directory", directory))
            .toString()
        return LoopbackHttp.post(
            port = port,
            path = SESSION_PATH,
            secret = secret,
            body = payload,
            timeoutMs = 15000,
        ).code
    }

    /** The latest OpenCode version published by the update endpoint, or null when offline. */
    fun latestVersion(): String? {
        val body = try {
            val connection = URL(UPDATE_URL).openConnection() as HttpURLConnection
            try {
                connection.connectTimeout = 12000
                connection.readTimeout = 12000
                connection.requestMethod = "GET"
                connection.useCaches = false
                connection.setRequestProperty("Accept", "application/json")
                connection.setRequestProperty("User-Agent", "OpenCodeForAndroid")
                if (connection.responseCode != HttpURLConnection.HTTP_OK) return null
                connection.inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
            } finally {
                connection.disconnect()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not fetch the latest OpenCode version", e)
            return null
        }
        return try {
            JSONObject(body).optString("version", "").ifEmpty { null }
        } catch (e: Exception) {
            Regex("\"version\"\\s*:\\s*\"([^\"]+)\"").find(body)?.groupValues?.getOrNull(1)
        }
    }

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
        val seconds = TimeUnit.MILLISECONDS.toSeconds(System.currentTimeMillis() - since)
            .coerceAtLeast(0L)
        return when {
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
