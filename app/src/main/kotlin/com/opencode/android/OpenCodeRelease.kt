package com.opencode.android

import android.util.Log
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.regex.Pattern

/**
 * The one description of the published OpenCode releases.
 *
 * The installer and the update check used to answer "which version is the latest?" with two
 * independent HTTP clients and two copies of the same URL and version regex. They could disagree:
 * the update endpoint sometimes announces a version that is not published for every platform,
 * while the npm platform package is the archive the installer actually downloads. [latestVersion]
 * therefore prefers the npm metadata and only falls back to the update endpoint, and both the
 * installer and the UI read the answer from here.
 */
internal object OpenCodeRelease {

    /** Endpoint telling which OpenCode version is the latest one. */
    const val UPDATE_URL = "https://opencode.ai/update/api/latest/cli/npm"

    /** npm registry used for the platform metadata and the download URL. */
    internal const val NPM_REGISTRY_URL = "https://registry.npmjs.org"

    /** User agent of every request to an external host. */
    internal const val USER_AGENT = "OpenCodeForAndroid"

    private const val TAG = "OpenCodeRelease"
    private const val CONNECT_TIMEOUT_MS = 20_000
    private const val READ_TIMEOUT_MS = 60_000
    private const val MAX_BODY = 1024 * 1024
    private const val MAX_REDIRECTS = 6

    /** The npm packages that carry the platform build, the 2.x line renamed the scope. */
    internal val PACKAGE_PREFIXES = arrayOf("@opencode/cli-linux-", "@opencode-ai/cli-linux-")

    private val VERSION_PATTERN = Pattern.compile("\"version\"\\s*:\\s*\"([^\"]+)\"")

    /** One published platform build of OpenCode, as described by the npm registry. */
    class Release(
        val name: String,
        val version: String,
        val tarball: String,
        val integrity: String,
    )

    /** @return the npm architecture of the OpenCode build for this device, or null. */
    fun arch(): String? {
        val abi = android.os.Build.SUPPORTED_ABIS.firstOrNull()?.lowercase(Locale.US) ?: return null
        return when {
            abi.startsWith("arm64") -> "arm64"
            abi == "x86_64" || abi == "amd64" -> "x64"
            else -> null
        }
    }

    /**
     * The version that an install would produce right now, or null when the network is down.
     *
     * The npm platform package is authoritative: its version always matches the tarball, so the
     * update screen and the installer cannot show different versions.
     */
    fun latestVersion(): String? {
        arch()?.let { resolve(it) }?.let { return it.version }
        return extractVersion(fetch(UPDATE_URL))
    }

    /**
     * Ask the npm registry for the newest platform build. The package was renamed when the
     * 2.x line was published, so both names are tried. The tarball URL and the integrity value
     * are taken from the metadata instead of being assembled by hand, so a rename or a different
     * file layout cannot produce a 404.
     */
    fun resolve(arch: String): Release? {
        for (prefix in PACKAGE_PREFIXES) {
            val name = prefix + arch
            val body = fetch("$NPM_REGISTRY_URL/$name/latest") ?: continue
            try {
                val json = JSONObject(body)
                val dist = json.optJSONObject("dist") ?: continue
                val version = json.optString("version", "")
                val tarball = dist.optString("tarball", "")
                if (version.isNotEmpty() && tarball.isNotEmpty()) {
                    return Release(name, version, tarball, dist.optString("integrity", ""))
                }
            } catch (e: Exception) {
                Log.w(TAG, "Could not read the npm metadata of $name: ${e.message}")
            }
        }
        return null
    }

    /** @return the version field of a JSON payload, or null when it is missing. */
    fun extractVersion(json: String?): String? {
        if (json == null) return null
        val matcher = VERSION_PATTERN.matcher(json)
        return if (matcher.find()) matcher.group(1) else null
    }

    /**
     * GET a small text document from an external host.
     *
     * Redirects are followed by hand because [HttpURLConnection] drops the `Range` header on a
     * redirect; the download path reuses the same rule through its own `openConnection`.
     */
    fun fetch(url: String): String? {
        val connection = try {
            openConnection(url)
        } catch (e: Exception) {
            Log.w(TAG, "The request to $url failed: ${e.message}")
            return null
        }
        return try {
            val body = StringBuilder()
            connection.inputStream.bufferedReader().use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break
                    body.append(line)
                    if (body.length > MAX_BODY) break
                }
            }
            body.toString()
        } catch (e: Exception) {
            Log.w(TAG, "The request to $url failed: ${e.message}")
            null
        } finally {
            connection.disconnect()
        }
    }

    /** Open a connection and follow redirects by hand, keeping the requested redirect count. */
    private fun openConnection(url: String): HttpURLConnection {
        var current = url
        for (hop in 0 until MAX_REDIRECTS) {
            val connection = URL(current).openConnection() as HttpURLConnection
            connection.instanceFollowRedirects = false
            connection.connectTimeout = CONNECT_TIMEOUT_MS
            connection.readTimeout = READ_TIMEOUT_MS
            connection.setRequestProperty("User-Agent", USER_AGENT)
            connection.setRequestProperty("Accept", "application/json")
            val code = connection.responseCode
            if (code == HttpURLConnection.HTTP_MOVED_PERM ||
                code == HttpURLConnection.HTTP_MOVED_TEMP ||
                code == HttpURLConnection.HTTP_SEE_OTHER ||
                code == 307 ||
                code == 308
            ) {
                val location = connection.getHeaderField("Location")
                connection.disconnect()
                if (location == null) throw IOException("Missing Location header for $current")
                current = URL(URL(current), location).toString()
                continue
            }
            if (code < 200 || code >= 300) {
                connection.disconnect()
                throw IOException("The server answered with HTTP $code for $current")
            }
            return connection
        }
        throw IOException("Too many redirects for $url")
    }
}
