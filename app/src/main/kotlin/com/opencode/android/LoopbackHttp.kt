package com.opencode.android

import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.nio.charset.StandardCharsets

/**
 * The only HTTP client for the loopback OpenCode server.
 *
 * Before this existed, `OpenCodeApi`, `SessionGateway` and the activity each built an
 * [HttpURLConnection] by hand. They disagreed on timeouts, on when the `Authorization` header was
 * sent and on how a failed request was reported, which is how a stale token could reach the page.
 * Every request now goes through this object, so auth, timeouts and status handling have one
 * definition.
 *
 * All functions are blocking and must be called from a background thread.
 */
object LoopbackHttp {

    /** Result of a request. [code] is `-1` when no HTTP response was received at all. */
    data class Response(val code: Int, val body: String?) {
        val ok: Boolean get() = code == HttpURLConnection.HTTP_OK

        /** Any 2xx answer; the prompt, form and permission routes answer 200 or 204. */
        val successful: Boolean get() = code in 200..299
        val bodyOrEmpty: String get() = body.orEmpty()
    }

    /** The one health primitive: `/api/info` must answer 200 with the credential we will use. */
    fun healthy(port: Int, secret: String, timeoutMs: Int = 2000): Boolean {
        if (secret.isEmpty()) return false
        return get(port, RuntimeContract.HEALTH_PATH, secret, timeoutMs = timeoutMs).ok
    }

    fun get(
        port: Int,
        path: String,
        secret: String,
        accept: String? = "application/json",
        timeoutMs: Int = 4000,
    ): Response = request(
        port = port,
        path = path,
        secret = secret,
        method = "GET",
        body = null,
        accept = accept,
        timeoutMs = timeoutMs,
    )

    fun post(
        port: Int,
        path: String,
        secret: String,
        body: String? = null,
        accept: String? = "application/json",
        timeoutMs: Int = 4000,
    ): Response = request(
        port = port,
        path = path,
        secret = secret,
        method = "POST",
        body = body,
        accept = accept,
        timeoutMs = timeoutMs,
    )

    fun patch(
        port: Int,
        path: String,
        secret: String,
        body: String? = null,
        accept: String? = "application/json",
        timeoutMs: Int = 4000,
    ): Response = request(
        port = port,
        path = path,
        secret = secret,
        method = "PATCH",
        body = body,
        accept = accept,
        timeoutMs = timeoutMs,
    )

    fun delete(
        port: Int,
        path: String,
        secret: String,
        body: String? = null,
        accept: String? = "application/json",
        timeoutMs: Int = 4000,
    ): Response = request(
        port = port,
        path = path,
        secret = secret,
        method = "DELETE",
        body = body,
        accept = accept,
        timeoutMs = timeoutMs,
    )


    private fun request(
        port: Int,
        path: String,
        secret: String,
        method: String,
        body: String?,
        accept: String?,
        timeoutMs: Int,
    ): Response {
        val connection = try {
            URL(url(port, path)).openConnection() as HttpURLConnection
        } catch (e: Exception) {
            return Response(-1, null)
        }
        return try {
            connection.connectTimeout = timeoutMs
            connection.readTimeout = timeoutMs
            connection.useCaches = false
            connection.requestMethod = method
            if (accept != null) connection.setRequestProperty("Accept", accept)
            if (secret.isNotEmpty()) {
                connection.setRequestProperty("Authorization", OpenCodeHttp.basicAuth(secret))
            }
            if (body != null) {
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                val bytes = body.toByteArray(StandardCharsets.UTF_8)
                connection.setFixedLengthStreamingMode(bytes.size)
                connection.outputStream.use { it.write(bytes) }
            } else if (method == "POST") {
                // A pairing request has no payload. Streaming zero bytes keeps the server from
                // waiting for a body that will never arrive.
                connection.doOutput = true
                connection.setFixedLengthStreamingMode(0)
            }
            val status = connection.responseCode
            // Drain the answer so the socket can be reused, and so a large error body cannot
            // block the next request.
            val stream: InputStream? = if (status >= 400) connection.errorStream else connection.inputStream
            val text = try {
                stream?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() }
            } catch (e: Exception) {
                null
            }
            Response(status, text)
        } catch (e: Exception) {
            Response(-1, null)
        } finally {
            connection.disconnect()
        }
    }

    private fun url(port: Int, path: String): String {
        val base = "http://127.0.0.1:$port"
        return if (path.startsWith("/")) "$base$path" else "$base/$path"
    }

    /** True when something accepts a TCP connection on the loopback [port]. */
    fun isPortOpen(port: Int, timeoutMs: Int = 500): Boolean = try {
        Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), timeoutMs) }
        true
    } catch (e: Exception) {
        false
    }
}
