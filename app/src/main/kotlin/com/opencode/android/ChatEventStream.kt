package com.opencode.android

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets

/**
 * Long-lived SSE subscription to `/api/event`.
 *
 * The native chat does not need the Compose app's fine-grained delta events: every event that
 * touches the open session schedules one debounced transcript read, which keeps streaming
 * correct even when this connection misses frames. The stream only classifies the event so the
 * screen can skip unrelated sessions and refresh the session list.
 */
class ChatEventStream(
    private val port: Int,
    private val secret: String,
    private val listener: Listener,
) {

    interface Listener {
        fun onEvent(type: String, data: JSONObject?)
        fun onConnection(connected: Boolean, detail: String?)
    }

    @Volatile
    private var running = false

    @Volatile
    private var connection: HttpURLConnection? = null

    private var thread: Thread? = null

    fun start() {
        if (running) return
        running = true
        thread = Thread({ runLoop() }, "opencode-chat-events").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        running = false
        try {
            connection?.disconnect()
        } catch (_: Exception) {
        }
        connection = null
        thread = null
    }

    private fun runLoop() {
        var backoff = 500L
        while (running) {
            val connected = try {
                readOnce()
                true
            } catch (e: Exception) {
                false
            }
            if (!running) break
            listener.onConnection(false, null)
            try {
                Thread.sleep(backoff)
            } catch (_: InterruptedException) {
                break
            }
            backoff = when {
                connected -> 500L
                backoff < 5_000L -> (backoff * 2).coerceAtMost(5_000L)
                else -> 5_000L
            }
        }
    }

    private fun readOnce() {
        val url = URL("http://127.0.0.1:$port/api/event")
        val active = url.openConnection() as HttpURLConnection
        connection = active
        try {
            active.connectTimeout = 3_000
            active.readTimeout = 0
            active.useCaches = false
            active.setRequestProperty("Accept", "text/event-stream")
            active.setRequestProperty("Authorization", OpenCodeHttp.basicAuth(secret))
            val status = active.responseCode
            if (status !in 200..299) throw IllegalStateException("HTTP $status")
            listener.onConnection(true, null)
            active.inputStream.bufferedReader(StandardCharsets.UTF_8).use { reader ->
                while (running) {
                    val line = reader.readLine() ?: break
                    if (!line.startsWith("data:")) continue
                    val payload = line.substring(5).trim()
                    if (payload.isEmpty()) continue
                    val envelope = try {
                        JSONObject(payload)
                    } catch (_: Exception) {
                        continue
                    }
                    val type = envelope.optString("type", "")
                    if (type.isEmpty()) continue
                    val data = envelope.optJSONObject("data")
                    listener.onEvent(type, data)
                }
            }
        } finally {
            try {
                active.disconnect()
            } catch (_: Exception) {
            }
            if (connection === active) connection = null
        }
    }
}
