package com.opencode.android

import android.content.Context
import android.os.SystemClock
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit

/**
 * GitHub support of the settings screen: GitHub CLI (`gh`) based device login, the repository
 * list and `git clone`.
 *
 * The OAuth device flow is implemented here instead of relying on the interactive prompt of
 * `gh`, because `gh` runs without a TTY inside an Android app and would not show a code. The
 * token is handed to `gh auth login --with-token`, so `gh` and `git` store it in their own
 * configuration below the app HOME.
 */
object OpenCodeGitHub {

    private const val TAG = "OpenCodeGitHub"

    private const val CLIENT_ID = "178c6fc778ccc68e1d6a"
    private const val DEVICE_CODE_URL = "https://github.com/login/device/code"
    private const val ACCESS_TOKEN_URL = "https://github.com/login/oauth/access_token"
    private const val VERIFY_URL = "https://github.com/login/device"

    /**
     * Every OAuth scope GitHub offers to OAuth apps, so the token can clone and push to private
     * repositories, update workflow files, manage packages, gists, keys, hooks and repositories
     * without asking the user to authorise again.
     *
     * The sub-scopes (`repo:status`, `read:user`, …) are listed even though `repo` and `user`
     * already include them: GitHub normalises the granted list, and keeping the full list here
     * documents what the login asks for. `offline_access` is intentionally absent — it would
     * replace the long-lived token with one that expires after a few hours.
     */
    private const val SCOPES = "repo repo:status repo_deployment public_repo repo:invite " +
        "security_events admin:repo_hook write:repo_hook read:repo_hook " +
        "admin:org write:org read:org " +
        "admin:public_key write:public_key read:public_key admin:org_hook " +
        "gist notifications user read:user user:email user:follow " +
        "project read:project delete_repo " +
        "write:packages read:packages delete:packages " +
        "admin:gpg_key write:gpg_key read:gpg_key " +
        "codespace workflow read:audit_log"

    /** Hosts that `gh auth setup-git` would configure; the app writes the same helper for both. */
    private val GIT_CREDENTIAL_HOSTS = listOf("github.com", "gist.github.com")

    /** scp-like (`git@github.com:owner/repo`) and `ssh://git@github.com/owner/repo` URLs. */
    private val SSH_GITHUB_URL = Regex("^(?:ssh://)?git@github\\.com[:/](.+)$")

    /**
     * Generation of the device login. A new login invalidates the polling loop of the previous
     * one, so a delayed response from GitHub can never finish a login the user already replaced
     * or cancelled.
     */
    @Volatile
    private var loginSession = 0

    /** Session cancelled by [cancelLogin]; it is cleared by the next [beginLogin]. */
    @Volatile
    private var cancelledSession = -1

    class LoginCancelledException : IllegalStateException("Đã huỷ đăng nhập.")

    /** Start a new device login and return the session token to pass to [completeLogin]. */
    @Synchronized
    fun beginLogin(): Int {
        loginSession += 1
        cancelledSession = -1
        return loginSession
    }

    /** Kept for callers that only want to reset the cancellation flag. */
    fun resetLoginCancel() {
        beginLogin()
    }

    @Synchronized
    fun cancelLogin() {
        cancelledSession = loginSession
    }

    private fun loginCancelled(session: Int): Boolean =
        session != loginSession || cancelledSession == session

    data class DeviceCode(
        val deviceCode: String,
        val userCode: String,
        val verificationUri: String,
        val interval: Int,
        val expiresIn: Long,
    )

    data class Repo(
        val name: String,
        val description: String,
        val privateRepo: Boolean,
        /** Clone URL used by `git clone`. */
        val url: String,
        val webUrl: String = "https://github.com/$name",
        val updatedAt: String = "",
        val pushedAt: String = "",
        val primaryLanguage: String = "",
        val isFork: Boolean = false,
        val isArchived: Boolean = false,
    )

    /**
     * Cancellation token of an in-flight clone. [run] attaches the git process, so cancelling
     * terminates it instead of waiting for a large repository to finish.
     */
    class CloneHandle {
        @Volatile
        var cancelled: Boolean = false
            private set

        @Volatile
        private var process: Process? = null

        internal fun attach(started: Process) {
            process = started
            if (cancelled) started.destroy()
        }

        fun cancel() {
            cancelled = true
            process?.destroy()
        }
    }

    /** One entry of `git status --porcelain`, with the two-letter status code of git. */
    data class GitChange(val path: String, val indexStatus: Char, val workTreeStatus: Char) {
        val code: String
            get() = when {
                indexStatus == '?' && workTreeStatus == '?' -> "??"
                else -> buildString {
                    if (indexStatus != ' ') append(indexStatus)
                    if (workTreeStatus != ' ') append(workTreeStatus)
                }.ifEmpty { "M" }
            }
    }

    data class GitStatus(
        val root: File,
        val branch: String,
        val ahead: Int,
        val behind: Int,
        val changes: List<GitChange>,
    ) {
        val isClean: Boolean get() = changes.isEmpty()
    }

    class Result(val exitCode: Int, val output: String) {
        val ok: Boolean get() = exitCode == 0
    }

    fun gitAvailable(): Boolean = File(OpenCodeBootstrap.PREFIX, "bin/git").canExecute()

    fun ghAvailable(): Boolean = File(OpenCodeBootstrap.PREFIX, "bin/gh").canExecute()

    /**
     * Absolute path of git. Android's ProcessBuilder does not look the program up in the PATH of
     * the environment it is given, it searches the PATH of the app process (which only contains
     * /system/bin). A bare "git" therefore fails with ENOENT even after git was installed into
     * the prefix, while `gh` always worked because [runGh] uses its absolute path.
     */
    private fun gitBinary(): String {
        val git = File(OpenCodeBootstrap.PREFIX, "bin/git")
        return if (git.canExecute()) git.absolutePath else "git"
    }

    fun bothAvailable(): Boolean = gitAvailable() && ghAvailable()

    /** The token file the foreground service reads to export GH_TOKEN for OpenCode. */
    private fun tokenFile(): File = File(OpenCodeBootstrap.OC_HOME, "github-token")

    fun storedToken(): String? = try {
        tokenFile().takeIf { it.isFile }?.readText()?.trim()?.ifEmpty { null }
    } catch (e: Exception) {
        null
    }

    private fun storeToken(token: String) {
        try {
            val file = tokenFile()
            file.parentFile?.mkdirs()
            file.writeText(token)
            file.setReadable(false, false)
            file.setReadable(true, true)
            file.setWritable(false, false)
            file.setWritable(true, true)
        } catch (e: Exception) {
            Log.w(TAG, "Could not store the GitHub token", e)
        }
    }

    private fun clearToken() {
        try {
            tokenFile().delete()
        } catch (e: Exception) {
            // Not important.
        }
        try {
            scopesFile().delete()
        } catch (e: Exception) {
            // Not important.
        }
    }

    /**
     * The scopes of [tokenFile]. Older builds stored a token that only had `repo read:org gist`;
     * comparing this marker with [SCOPES] lets the settings screen ask for a fresh login instead
     * of silently keeping a token that cannot push workflows or packages.
     */
    private fun scopesFile(): File = File(OpenCodeBootstrap.OC_HOME, "github-scopes")

    private fun storedScopes(): String? = try {
        scopesFile().takeIf { it.isFile }?.readText()?.trim()?.ifEmpty { null }
    } catch (e: Exception) {
        null
    }

    private fun storeScopes() {
        try {
            val file = scopesFile()
            file.parentFile?.mkdirs()
            file.writeText(SCOPES)
        } catch (e: Exception) {
            Log.w(TAG, "Could not store the GitHub token scopes", e)
        }
    }

    /** True when a stored token was issued before the login requested the full scope set. */
    fun needsScopeUpgrade(): Boolean =
        storedToken() != null && storedScopes() != SCOPES

    /** Install git and gh into the private prefix, blocking the calling thread. */
    fun install(context: Context, onStatus: (String) -> Unit): Result {
        return try {
            OpenCodePackages.install(
                File(OpenCodeBootstrap.PREFIX),
                listOf("git", "gh"),
                object : OpenCodePackages.Progress {
                    override fun onStatus(message: String) = onStatus(message)

                    override fun onPercent(percent: Int, detail: String) {
                        onStatus(detail.ifEmpty { "$percent%" })
                    }
                },
            )
            // The extraction already repairs the package, run the same repair for a prefix that
            // was installed by an older build, then refresh the shell environment so git and gh
            // find their helpers and the shared libraries of the prefix.
            try {
                OpenCodePackages.repair(File(OpenCodeBootstrap.PREFIX))
            } catch (e: Exception) {
                Log.w(TAG, "Could not repair the package environment", e)
            }
            try {
                OpenCodeBootstrap.ensurePackageEnvironment(context)
            } catch (e: Exception) {
                Log.w(TAG, "Could not refresh the shell environment", e)
            }
            Result(if (bothAvailable()) 0 else 1, "")
        } catch (e: Exception) {
            Log.w(TAG, "Could not install git/gh", e)
            Result(-1, e.message ?: e.toString())
        }
    }

    fun isLoggedIn(): Boolean {
        if (!ghAvailable()) return false
        val result = runGh(arrayOf("auth", "status", "-h", "github.com"))
        if (!result.ok) return false
        val lower = result.output.lowercase()
        if (lower.contains("not logged")) return false
        if (!lower.contains("logged in to github.com")) return false
        // A token stored by an older build does not have the full scopes. Report "not logged in"
        // so the settings screen offers the login again.
        return !needsScopeUpgrade()
    }

    fun currentUser(): String? {
        if (!isLoggedIn()) return null
        val result = runGh(arrayOf("api", "user", "-q", ".login"))
        if (!result.ok) return null
        val name = result.output.trim()
        if (name.isEmpty() || name.contains('\n') || name.contains(' ')) return null
        return name
    }

    fun logout() {
        if (ghAvailable()) runGh(arrayOf("auth", "logout", "-h", "github.com"))
        clearToken()
    }

    /** Ask GitHub for a device code. */
    fun requestDeviceCode(): DeviceCode {
        val body = postForm(
            DEVICE_CODE_URL,
            mapOf("client_id" to CLIENT_ID, "scope" to SCOPES),
        )
        val json = JSONObject(body)
        val deviceCode = json.optString("device_code", "")
        val userCode = json.optString("user_code", "")
        if (deviceCode.isEmpty() || userCode.isEmpty()) {
            val error = json.optString("error_description", json.optString("error", body))
            throw IllegalStateException("GitHub không trả về mã đăng nhập: $error")
        }
        return DeviceCode(
            deviceCode = deviceCode,
            userCode = userCode,
            verificationUri = json.optString("verification_uri", VERIFY_URL),
            interval = maxOf(5, json.optInt("interval", 5)),
            expiresIn = maxOf(60L, json.optLong("expires_in", 900L)),
        )
    }

    /**
     * Poll GitHub until the user confirms the code, then store the token in gh.
     *
     * [session] is the value returned by [beginLogin]. When another login starts, or when
     * [cancelLogin] is called, this loop throws [LoginCancelledException] even if a request was
     * already in flight.
     */
    fun completeLogin(device: DeviceCode, session: Int = loginSession) {
        val deadline = SystemClock.uptimeMillis() + device.expiresIn * 1000L
        var interval = maxOf(5, device.interval)
        while (SystemClock.uptimeMillis() < deadline) {
            if (loginCancelled(session)) throw LoginCancelledException()
            val body = try {
                postForm(
                    ACCESS_TOKEN_URL,
                    mapOf(
                        "client_id" to CLIENT_ID,
                        "device_code" to device.deviceCode,
                        "grant_type" to "urn:ietf:params:oauth:grant-type:device_code",
                    ),
                )
            } catch (e: IOException) {
                if (loginCancelled(session)) throw LoginCancelledException()
                // A dropped connection must not end the login: GitHub keeps the device code valid
                // until its deadline, so wait for the next poll and ask again.
                Log.w(TAG, "Could not poll the device login; retrying", e)
                sleepUntil(SystemClock.uptimeMillis() + interval * 1000L, session)
                continue
            }
            if (loginCancelled(session)) throw LoginCancelledException()
            val json = JSONObject(body)
            val token = json.optString("access_token", "")
            if (token.isNotEmpty()) {
                storeToken(token)
                val auth = runGh(
                    arrayOf("auth", "login", "--with-token", "-h", "github.com"),
                    input = token,
                )
                if (!auth.ok) {
                    clearToken()
                    val detail = auth.output.trim().take(200)
                    throw IllegalStateException(
                        "Không lưu được token vào gh" + if (detail.isEmpty()) "." else ": $detail",
                    )
                }
                // `gh auth setup-git` is unusable here: gh runs through /system/bin/linker64, so
                // it records the loader instead of gh as the credential helper and every push
                // fails with `error: expected absolute path: "auth"`. Write the helper ourselves.
                setGitCredentialHelper()
                // Remember the scopes of this token, so the next app update can tell whether the
                // login already asked for everything.
                storeScopes()
                if (!isLoggedIn()) {
                    throw IllegalStateException("gh chưa ghi nhận đăng nhập. Hãy thử lại.")
                }
                return
            }
            when (json.optString("error", "")) {
                "authorization_pending" -> Unit
                "slow_down" -> interval += 5
                "expired_token" ->
                    throw IllegalStateException("Mã đăng nhập đã hết hạn. Bấm Đăng nhập lại để lấy mã mới.")
                "access_denied" ->
                    throw IllegalStateException("Bạn đã từ chối cấp quyền cho ứng dụng.")
                else -> {
                    val description = json.optString("error_description", json.optString("error", ""))
                    throw IllegalStateException(
                        description.ifEmpty { "Không lấy được access token." },
                    )
                }
            }
            sleepUntil(SystemClock.uptimeMillis() + interval * 1000L, session)
        }
        if (loginCancelled(session)) throw LoginCancelledException()
        throw IllegalStateException("Hết thời gian chờ xác thực. Bấm Đăng nhập lại để lấy mã mới.")
    }

    /** Sleep in short slices so a cancelled login does not have to wait for the poll interval. */
    private fun sleepUntil(deadline: Long, session: Int) {
        while (SystemClock.uptimeMillis() < deadline) {
            if (loginCancelled(session)) throw LoginCancelledException()
            try {
                Thread.sleep(250L)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw LoginCancelledException()
            }
        }
    }

    fun listRepos(): Result {
        return runGh(
            arrayOf(
                "repo", "list", "--limit", "100",
                "--json",
                "nameWithOwner,description,isPrivate,url,updatedAt,pushedAt," +
                    "primaryLanguage,isFork,isArchived",
            ),
        )
    }

    fun parseRepos(output: String): List<Repo> {
        val text = output.trim()
        val start = text.indexOf('[')
        val end = text.lastIndexOf(']')
        if (start < 0 || end <= start) return emptyList()
        val array = JSONArray(text.substring(start, end + 1))
        val repos = ArrayList<Repo>(array.length())
        for (index in 0 until array.length()) {
            val item = array.optJSONObject(index) ?: continue
            val name = item.optString("nameWithOwner", "")
            if (name.isEmpty()) continue
            val description = item.optString("description", "").let {
                if (it == "null") "" else it
            }
            val webUrl = item.optString("url", "").let {
                if (it.isEmpty() || it == "null") "https://github.com/$name" else it
            }
            repos.add(
                Repo(
                    name = name,
                    description = description,
                    privateRepo = item.optBoolean("isPrivate", false),
                    url = "https://github.com/$name.git",
                    webUrl = webUrl,
                    updatedAt = item.optString("updatedAt", "").let {
                        if (it == "null") "" else it
                    },
                    pushedAt = item.optString("pushedAt", "").let {
                        if (it == "null") "" else it
                    },
                    primaryLanguage = item.optJSONObject("primaryLanguage")
                        ?.optString("name", "")
                        .orEmpty(),
                    isFork = item.optBoolean("isFork", false),
                    isArchived = item.optBoolean("isArchived", false),
                ),
            )
        }
        return repos
    }

    fun normalizeCloneUrl(repo: String): String {
        var url = repo.trim()
        if (url.isEmpty()) return url
        while (url.endsWith("/")) url = url.dropLast(1)
        // The prefix has no ssh binary and the GitHub login is an HTTPS token, so the ssh:// and
        // scp-like URLs of GitHub would always fail. Rewrite them to HTTPS, which can use the
        // stored token.
        SSH_GITHUB_URL.find(url)?.let { match ->
            url = "https://github.com/" + match.groupValues[1]
        }
        if (url.startsWith("github.com/") || url.startsWith("www.github.com/")) {
            url = "https://$url"
        } else if (!url.contains("://") && !url.startsWith("git@") && url.indexOf('/') > 0) {
            url = "https://github.com/$url"
        }
        if (url.startsWith("https://github.com/") && !url.endsWith(".git")) url += ".git"
        return url
    }

    /**
     * Environment used by every git command that talks to GitHub.
     *
     * The git package of Termux was built with SHELL_PATH pointing at the Termux app. Git runs a
     * `!` credential helper through that shell, so the helper of `gh auth setup-git` cannot start
     * inside this sandbox and private clones would fail. Send the token to libcurl instead, the
     * request is authenticated before git asks a helper. An empty helper also keeps the unusable
     * one out of the way when the token was revoked.
     */
    private fun gitNetworkEnv(): HashMap<String, String> {
        val env = HashMap<String, String>()
        env["GIT_TERMINAL_PROMPT"] = "0"
        storedToken()?.let { token ->
            env["GIT_CONFIG_COUNT"] = "2"
            env["GIT_CONFIG_KEY_0"] = "http.https://github.com/.extraheader"
            env["GIT_CONFIG_VALUE_0"] =
                "Authorization: ${OpenCodeHttp.basicAuth("x-access-token", token)}"
            env["GIT_CONFIG_KEY_1"] = "credential.helper"
            env["GIT_CONFIG_VALUE_1"] = ""
        }
        return env
    }

    /**
     * Clone [repoUrl] into [destination]. Every output line is handed to [onLine] while git is
     * still running. [handle] can terminate the process when the user cancels the progress dialog.
     */
    fun clone(
        repoUrl: String,
        destination: File,
        onLine: ((String) -> Unit)? = null,
        handle: CloneHandle = CloneHandle(),
    ): Result {
        val url = normalizeCloneUrl(repoUrl)
        if (url.isEmpty()) return Result(-1, "empty URL")
        if (handle.cancelled) return Result(-2, "cancelled")
        val extraEnv = gitNetworkEnv()
        val cert = File(OpenCodeBootstrap.PREFIX, "etc/tls/cert.pem")
        if (!cert.isFile) {
            return Result(
                -1,
                "Không tìm thấy CA bundle của runtime ($cert). " +
                    "Hãy mở app để nó cài lại gói ca-certificates rồi thử lại.",
            )
        }
        val command = mutableListOf(gitBinary())
        // Termux's libcurl falls back to the CA file of the Termux app, which does not exist here.
        // Pass the bundle of this prefix explicitly, even when etc/gitconfig was not written yet.
        command += "-c"
        command += "http.sslCAInfo=${cert.absolutePath}"
        command += listOf(
            "clone",
            "--progress",
            "--",
            url,
            destination.absolutePath,
        )
        return run(
            command.toTypedArray(),
            directory = destination.parentFile ?: File(OpenCodeBootstrap.HOME),
            input = null,
            timeoutMs = 900000L,
            extraEnv = extraEnv,
            onLine = onLine,
            onProcess = { handle.attach(it) },
            isCancelled = { handle.cancelled },
        )
    }

    /** Nearest parent of [directory] that contains a `.git` entry, or null outside a repository. */
    fun findRepoRoot(directory: File): File? {
        var current: File? = try {
            directory.canonicalFile
        } catch (e: Exception) {
            directory.absoluteFile
        }
        var depth = 0
        while (current != null && depth++ < 80) {
            val git = File(current, ".git")
            if (git.isDirectory || git.isFile) return current
            current = current.parentFile
        }
        return null
    }

    /** Working-tree status of [root], or null when git is missing or the repository is unreadable. */
    fun status(root: File): GitStatus? {
        if (!gitAvailable()) return null
        val result = run(
            arrayOf(
                gitBinary(),
                "-C", root.absolutePath,
                "-c", "core.quotepath=false",
                "-c", "safe.directory=*",
                "status", "--porcelain=v1", "-b",
            ),
            directory = File(OpenCodeBootstrap.HOME),
            input = null,
            timeoutMs = 60000L,
        )
        if (!result.ok) return null

        var branch = "HEAD"
        var ahead = 0
        var behind = 0
        val changes = ArrayList<GitChange>()
        for (line in result.output.lineSequence()) {
            if (line.startsWith("## ")) {
                val header = line.removePrefix("## ")
                branch = when {
                    header.startsWith("No commits yet on ") ->
                        header.removePrefix("No commits yet on ").trim()
                    header.startsWith("HEAD (no branch)") -> "HEAD"
                    else -> header.substringBefore("...").substringBefore(" ").trim()
                }.ifEmpty { "HEAD" }
                Regex("ahead (\\d+)").find(header)?.let {
                    ahead = it.groupValues[1].toIntOrNull() ?: 0
                }
                Regex("behind (\\d+)").find(header)?.let {
                    behind = it.groupValues[1].toIntOrNull() ?: 0
                }
                continue
            }
            // "XY path"; a rename is "XY old -> new" and only the new name is interesting.
            if (line.length < 4) continue
            val path = line.substring(3).let { value ->
                val arrow = value.indexOf(" -> ")
                if (arrow >= 0) value.substring(arrow + 4) else value
            }
            if (path.isEmpty()) continue
            changes.add(GitChange(path, line[0], line[1]))
        }
        return GitStatus(root, branch, ahead, behind, changes)
    }

    /**
     * Create a local commit with [message].
     *
     * When [all] is true every change is staged first; otherwise only the files the user staged
     * explicitly are committed. Nothing is sent to GitHub, so automatic calls cannot create
     * commits on the remote.
     */
    fun commit(root: File, message: String, all: Boolean = true): Result {
        val text = message.trim()
        if (text.isEmpty()) return Result(-1, "Commit message is empty")
        if (!gitAvailable()) return Result(-1, "git is not installed")
        if (all) {
            val add = run(
                gitBase(root) + arrayOf("add", "--all"),
                File(OpenCodeBootstrap.HOME),
                null,
                120000L,
            )
            if (!add.ok) return add
        }
        return run(
            gitBase(root) + arrayOf("commit", "-m", text),
            File(OpenCodeBootstrap.HOME),
            null,
            120000L,
        )
    }

    /** Stage one path of [root]. */
    fun stage(root: File, path: String): Result = run(
        gitBase(root) + arrayOf("add", "--", path),
        File(OpenCodeBootstrap.HOME),
        null,
        120000L,
    )

    /** Remove one path from the index, keeping its working-tree content. */
    fun unstage(root: File, path: String): Result {
        val reset = run(
            gitBase(root) + arrayOf("reset", "--", path),
            File(OpenCodeBootstrap.HOME),
            null,
            120000L,
        )
        if (reset.ok) return reset
        // An unborn branch has no HEAD to reset to; dropping the entry from the index has the
        // same visible effect for a repository without commits.
        return run(
            gitBase(root) + arrayOf("rm", "--cached", "--ignore-unmatch", "--", path),
            File(OpenCodeBootstrap.HOME),
            null,
            120000L,
        )
    }

    /**
     * Unified diff of one path. Untracked files have no diff against HEAD, so their content is
     * rendered as additions instead of showing an empty dialog.
     */
    fun diff(root: File, path: String): Result {
        // Compare against HEAD, not the index: a file that is already staged has no output with
        // plain `git diff`, and tapping its row should still show the change being committed.
        val head = run(
            gitBase(root) + arrayOf("diff", "--no-color", "HEAD", "--", path),
            File(OpenCodeBootstrap.HOME),
            null,
            120000L,
        )
        if (head.ok && head.output.isNotBlank()) return head
        // An unborn branch has no HEAD. `--cached` shows what was staged, plain `diff` the
        // working tree; either one is better than an empty dialog.
        val staged = run(
            gitBase(root) + arrayOf("diff", "--cached", "--no-color", "--", path),
            File(OpenCodeBootstrap.HOME),
            null,
            120000L,
        )
        if (staged.ok && staged.output.isNotBlank()) return staged
        val working = run(
            gitBase(root) + arrayOf("diff", "--no-color", "--", path),
            File(OpenCodeBootstrap.HOME),
            null,
            120000L,
        )
        if (working.ok && working.output.isNotBlank()) return working
        val file = File(root, path)
        if (file.isFile && file.length() <= 512L * 1024L) {
            return try {
                val text = file.readText()
                Result(0, text.lineSequence().joinToString("\n") { "+$it" })
            } catch (e: Exception) {
                head
            }
        }
        return head
    }

    /**
     * Push the commits of the current branch of [root] to GitHub.
     *
     * The push uses the same token header as [clone]; the credential helper of `gh` cannot run in
     * this sandbox. When the branch has no upstream yet it is pushed with `-u origin HEAD`.
     */
    fun push(root: File): Result {
        if (!gitAvailable()) return Result(-1, "git is not installed")
        val cert = File(OpenCodeBootstrap.PREFIX, "etc/tls/cert.pem")
        if (!cert.isFile) {
            return Result(
                -1,
                "Không tìm thấy CA bundle của runtime ($cert). " +
                    "Hãy mở app để nó cài lại gói ca-certificates rồi thử lại.",
            )
        }
        val base = gitBase(root, cert.absolutePath)
        val upstream = run(
            base + arrayOf("rev-parse", "--abbrev-ref", "--symbolic-full-name", "@{u}"),
            File(OpenCodeBootstrap.HOME),
            null,
            30000L,
        )
        val hasUpstream = upstream.ok && upstream.output.trim().isNotEmpty()
        val pushArgs = if (hasUpstream) {
            arrayOf("push")
        } else {
            arrayOf("push", "--set-upstream", "origin", "HEAD")
        }
        return run(
            base + pushArgs,
            File(OpenCodeBootstrap.HOME),
            null,
            300000L,
            extraEnv = gitNetworkEnv(),
        )
    }

    private fun gitBase(root: File, sslCert: String? = null): Array<String> {
        val args = ArrayList<String>()
        args.add(gitBinary())
        args.add("-c")
        args.add("safe.directory=*")
        if (sslCert != null) {
            args.add("-c")
            args.add("http.sslCAInfo=$sslCert")
        }
        args.add("-C")
        args.add(root.absolutePath)
        return args.toTypedArray()
    }

    /** Run gh with the environment of the app prefix. gh must be able to persist a token. */
    fun runGh(args: Array<String>, input: String? = null, timeoutMs: Long = 180000L): Result {
        val gh = File(OpenCodeBootstrap.PREFIX, "bin/gh")
        val command = if (gh.canExecute()) {
            arrayOf(gh.absolutePath) + args
        } else {
            arrayOf("gh") + args
        }
        return run(command, File(OpenCodeBootstrap.HOME), input, timeoutMs, null, null, persistToken = true)
    }

    /**
     * The credential helper command git must run.
     *
     * `gh` itself lives in `$PREFIX/bin` and is app data, so targetSdk 36 cannot exec it directly.
     * The APK exec wrapper in `libexec/oc-bin` starts it through the system linker and is therefore
     * a valid helper. The path is single-quoted for git's `!` shell helper.
     */
    private fun gitCredentialHelper(): String? {
        val wrapper = File(OpenCodeBootstrap.PREFIX, "libexec/oc-bin/gh")
        if (!wrapper.canExecute()) return null
        return "!'${RuntimeContract.shellQuote(wrapper.absolutePath)}' auth git-credential"
    }

    /**
     * Write the gh credential helper after a successful login.
     *
     * `gh auth setup-git` cannot do this in this sandbox: `/proc/self/exe` of gh is
     * `/system/bin/linker64`, so gh writes `!/system/bin/linker64 auth git-credential` and git
     * aborts every push with `error: expected absolute path: "auth"`. `--replace-all` also folds
     * the empty reset entry that setup-git leaves behind into the single working value.
     */
    private fun setGitCredentialHelper() {
        val helper = gitCredentialHelper() ?: return
        if (!gitAvailable()) return
        for (host in GIT_CREDENTIAL_HOSTS) {
            run(
                arrayOf(
                    gitBinary(),
                    "config",
                    "--global",
                    "--replace-all",
                    "credential.https://$host.helper",
                    helper,
                ),
                File(OpenCodeBootstrap.HOME),
                null,
                30000L,
            )
        }
    }

    /**
     * Repair the helper that an older build left in the global git config. A host without the
     * broken value is left untouched, so a helper the user configured there keeps working.
     */
    fun repairGitCredentialHelper() {
        val helper = gitCredentialHelper() ?: return
        if (!gitAvailable()) return
        for (host in GIT_CREDENTIAL_HOSTS) {
            val key = "credential.https://$host.helper"
            val current = run(
                arrayOf(gitBinary(), "config", "--global", "--get-all", key),
                File(OpenCodeBootstrap.HOME),
                null,
                30000L,
            )
            val broken = current.output.lineSequence()
                .map { it.trim() }
                .any { it.startsWith("!") && it.contains("/linker64") }
            if (!broken) continue
            run(
                arrayOf(gitBinary(), "config", "--global", "--replace-all", key, helper),
                File(OpenCodeBootstrap.HOME),
                null,
                30000L,
            )
        }
    }

    private fun run(
        command: Array<String>,
        directory: File,
        input: String?,
        timeoutMs: Long,
        extraEnv: Map<String, String>? = null,
        onLine: ((String) -> Unit)? = null,
        persistToken: Boolean = false,
        onProcess: ((Process) -> Unit)? = null,
        isCancelled: (() -> Boolean)? = null,
    ): Result {
        return try {
            if (isCancelled?.invoke() == true) return Result(-2, "cancelled")
            // The app process is forked from zygote, so its own execve() cannot use a late
            // LD_PRELOAD. Wrap prefix binaries with the system linker / APK glibc loader;
            // the shim is placed in the child env for everything they exec later.
            val wrapped = OpenCodeBootstrap.wrapExecutable(command)
            val startsGlibcLoader = OpenCodeBootstrap.nativeGlibcLoader()
                ?.let { wrapped.firstOrNull() == it } ?: false
            val builder = ProcessBuilder(*wrapped)
            builder.directory(directory)
            builder.redirectErrorStream(true)
            val env = builder.environment()
            env.clear()
            env["HOME"] = OpenCodeBootstrap.HOME
            env["PREFIX"] = OpenCodeBootstrap.PREFIX
            env["PATH"] = "${OpenCodeBootstrap.PREFIX}/bin:/system/bin"
            // `$PREFIX/tmp` is emptied by `pkg install`; the app temp dir survives updates.
            env["TMPDIR"] = OpenCodeBootstrap.TMP_DIR
            env["TERM"] = "xterm-256color"
            env["LANG"] = "C.UTF-8"
            OpenCodeBootstrap.execShim()?.let {
                env["OC_EXEC_SHIM"] = it
                // ld-linux is started directly here: no shim in that process can strip
                // LD_PRELOAD, so a bionic preload must not reach it at all.
                if (!startsGlibcLoader) env["LD_PRELOAD"] = it
            }
            OpenCodeBootstrap.nativeGlibcLoader()?.let { env["OC_GLIBC_LOADER"] = it }
            if (File(OpenCodeBootstrap.PREFIX, "share/zoneinfo").isDirectory) {
                env["TZDIR"] = "${OpenCodeBootstrap.PREFIX}/share/zoneinfo"
            }
            File(OpenCodeBootstrap.PREFIX, "lib")
                .takeIf { it.isDirectory }
                ?.let { env["LD_LIBRARY_PATH"] = it.absolutePath }
            File(OpenCodeBootstrap.PREFIX, "libexec/git-core")
                .takeIf { it.isDirectory }
                ?.let { env["GIT_EXEC_PATH"] = it.absolutePath }
            File(OpenCodeBootstrap.PREFIX, "share/git-core/templates")
                .takeIf { it.isDirectory }
                ?.let { env["GIT_TEMPLATE_DIR"] = it.absolutePath }
            val systemConfig = File(OpenCodeBootstrap.PREFIX, "etc/gitconfig")
            if (systemConfig.isFile) env["GIT_CONFIG_SYSTEM"] = systemConfig.absolutePath
            else env["GIT_CONFIG_NOSYSTEM"] = "1"
            env["GIT_ATTR_NOSYSTEM"] = "1"
            File(OpenCodeBootstrap.CA_BUNDLE_PATH)
                .takeIf { it.isFile }
                ?.let { cert ->
                    env["SSL_CERT_FILE"] = cert.absolutePath
                    env["CURL_CA_BUNDLE"] = cert.absolutePath
                    env["GIT_SSL_CAINFO"] = cert.absolutePath
                }
            File(OpenCodeBootstrap.OPENSSL_CONF_PATH)
                .takeIf { it.isFile }
                ?.let { env["OPENSSL_CONF"] = it.absolutePath }
            File(OpenCodeBootstrap.OPENSSL_MODULES_PATH)
                .takeIf { it.isDirectory }
                ?.let { env["OPENSSL_MODULES"] = it.absolutePath }
            File(OpenCodeBootstrap.OPENSSL_ENGINES_PATH)
                .takeIf { it.isDirectory }
                ?.let { env["OPENSSL_ENGINES"] = it.absolutePath }
            extraEnv?.forEach { (key, value) -> env[key] = value }
            if (persistToken) {
                // gh refuses to store a token while GH_TOKEN is set.
                env.remove("GH_TOKEN")
                env.remove("GITHUB_TOKEN")
            } else {
                storedToken()?.let { env["GH_TOKEN"] = it }
            }

            val process = builder.start()
            onProcess?.invoke(process)
            val output = StringBuilder()
            val reader = Thread {
                try {
                    BufferedReader(InputStreamReader(process.inputStream, StandardCharsets.UTF_8)).use { stream ->
                        while (true) {
                            val line = stream.readLine() ?: break
                            synchronized(output) { output.append(line).append('\n') }
                            onLine?.let {
                                try {
                                    it(line)
                                } catch (e: Exception) {
                                    // The listener must not break the process.
                                }
                            }
                        }
                    }
                } catch (e: Exception) {
                    // The process ended.
                }
            }
            reader.isDaemon = true
            reader.start()

            if (input != null) {
                try {
                    BufferedWriter(OutputStreamWriter(process.outputStream, StandardCharsets.UTF_8)).use { writer ->
                        writer.write(input)
                        if (!input.endsWith("\n")) writer.write("\n")
                        writer.flush()
                    }
                } catch (e: Exception) {
                    // The process may not read stdin.
                }
            } else {
                try {
                    process.outputStream.close()
                } catch (e: Exception) {
                    // Not important.
                }
            }

            var exitCode = -1
            var cancelled = false
            val deadline = SystemClock.uptimeMillis() + timeoutMs
            while (true) {
                if (isCancelled?.invoke() == true) {
                    cancelled = true
                    process.destroy()
                    break
                }
                try {
                    exitCode = process.exitValue()
                    break
                } catch (e: IllegalThreadStateException) {
                    if (SystemClock.uptimeMillis() > deadline) {
                        process.destroy()
                        break
                    }
                    try {
                        Thread.sleep(50L)
                    } catch (e: InterruptedException) {
                        Thread.currentThread().interrupt()
                        cancelled = true
                        process.destroy()
                        break
                    }
                }
            }
            reader.join(1500L)
            Result(
                if (cancelled) -2 else exitCode,
                synchronized(output) { output.toString() },
            )
        } catch (e: Exception) {
            Log.w(TAG, "Could not run ${command.firstOrNull()}", e)
            Result(-1, e.message ?: e.toString())
        }
    }

    private fun postForm(url: String, params: Map<String, String>): String {
        val connection = URL(url).openConnection() as HttpURLConnection
        return try {
            connection.requestMethod = "POST"
            connection.connectTimeout = 20000
            connection.readTimeout = 20000
            connection.doOutput = true
            connection.useCaches = false
            connection.setRequestProperty("Accept", "application/json")
            connection.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            connection.setRequestProperty("User-Agent", "OpenCodeForAndroid")
            val body = params.entries.joinToString("&") { (key, value) ->
                URLEncoder.encode(key, "UTF-8") + "=" + URLEncoder.encode(value, "UTF-8")
            }
            val bytes = body.toByteArray(StandardCharsets.UTF_8)
            connection.setFixedLengthStreamingMode(bytes.size)
            connection.outputStream.use { it.write(bytes) }
            val status = connection.responseCode
            val stream = if (status >= 400) connection.errorStream else connection.inputStream
            if (stream == null) throw IllegalStateException("GitHub trả về HTTP $status")
            stream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
        } finally {
            connection.disconnect()
        }
    }

    /** Timeout helper used by older callers. */
    fun waitFor(process: Process, timeoutMs: Long): Boolean =
        process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
}
