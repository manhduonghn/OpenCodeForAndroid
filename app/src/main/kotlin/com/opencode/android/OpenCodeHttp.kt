package com.opencode.android

import android.util.Base64
import java.nio.charset.StandardCharsets

/**
 * Credential and socket helpers shared by the loopback client, the activity and the services.
 *
 * Keeping the user name and password encoding in one place matters: the server accepts a request
 * only when they are encoded exactly the same way everywhere. The actual requests live in
 * [LoopbackHttp]; the port probe is re-exported here so callers that only need reachability do not
 * depend on the HTTP client.
 */
object OpenCodeHttp {

    /** Value of the `Authorization` header for the local OpenCode server. */
    fun basicAuth(secret: String): String = basicAuth(RuntimeContract.AUTH_USER, secret)

    /** Value of the `Authorization` header for an arbitrary user, eg. a GitHub token. */
    fun basicAuth(user: String, secret: String): String =
        "Basic " + Base64.encodeToString(
            "$user:$secret".toByteArray(StandardCharsets.UTF_8),
            Base64.NO_WRAP,
        )

    /** True when something accepts a TCP connection on the loopback [port]. */
    fun isPortOpen(port: Int, timeoutMs: Int = 500): Boolean =
        LoopbackHttp.isPortOpen(port, timeoutMs)
}
