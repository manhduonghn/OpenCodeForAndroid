package com.opencode.android

import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.Locale

/**
 * Everything the runtime needs, resolved once from the Android/file-system world.
 *
 * This is deliberately a plain data class: the renderers in [RuntimeEnv] and [RuntimeContract] are
 * pure JVM code and can be unit tested without an emulator. Resolving Android-specific inputs
 * (Context, SharedPreferences, file system) happens in `OpenCodeService.buildContract()`, the only
 * adapter that constructs these values.
 */
data class RuntimeInputs(
    val abi: String,
    val prefix: String,
    val home: String,
    val ocHome: String,
    val port: Int,
    val binaryPath: String,
    val binarySha256: String = "",
    val binaryVersion: String = "",
    val loader: String,
    val preload: String?,
    val glibcLibDir: String,
    /** Native library dir of the APK (apk_data_file, still executable with targetSdk 36). */
    val nativeLibraryDir: String = "",
    /** Bionic W^X exec shim from [nativeLibraryDir], preloaded into shell processes. */
    val execShim: String? = null,
    /** APK PIE used as the target of the PATH wrappers that route every prefix executable. */
    val execWrapperBin: String? = null,
    val ptyBin: String?,
    val ptySocketDir: String,
    val ripgrepPath: String = "",
    val pathmapPath: String = "",
    val javaHome: String?,
    val javaToolOptions: String,
    val gradleUserHome: String,
    val androidUserHome: String,
    val androidSdkHome: File?,
    val bashPath: String?,
    val envScriptPath: String,
    val caBundlePath: String?,
    val opensslConfPath: String?,
    val opensslModulesPath: String?,
    val opensslEnginesPath: String?,
    val gitExecPath: String?,
    val gitTemplateDir: String?,
    val gitSystemConfigPath: String?,
    val apkStamp: String = "",
    val packagesStamp: String = "",
    val nativeStamp: String = "",
)

/**
 * The single runtime contract shared by the service shell, the terminal and the WebView.
 *
 * It has three renderers, all derived from the same [env] map:
 *  - [spawnEnvironment] — the `ProcessBuilder.environment()` of the server;
 *  - [shellExports] — the `export KEY=value` block of the package environment script;
 *  - [toJson] — the persistent `$OC_HOME/runtime.json` (never contains a secret).
 *
 * [contractHash] is the identity of the environment. The service writes it to
 * `$OC_HOME/.server-contract` when it spawns and compares it before adopting a server that survived
 * a process death. This replaces the hand-maintained `serverEnvironmentCurrent()` list and the
 * `serverEnvironmentStamp()` string.
 */
data class RuntimeContract(
    val schema: Int = SCHEMA,
    val abi: String,
    val prefix: String,
    val home: String,
    val ocHome: String,
    val port: Int,
    val binaryPath: String,
    val binarySha256: String,
    val binaryVersion: String,
    val loader: String,
    val preload: String?,
    val glibcLibDir: String,
    val nativeLibraryDir: String,
    val execShim: String?,
    val execWrapperBin: String?,
    val execWrapperDir: String,
    val libraryPath: List<String>,
    val ptyBin: String?,
    val ptySocketDir: String,
    val ripgrepPath: String,
    val pathmapPath: String,
    val healthPath: String,
    val authUser: String,
    val pairPath: String,
    val connectPath: String,
    val passwordRef: String,
    /** Non-secret process environment. Secrets are merged in by [spawnEnvironment]. */
    val env: Map<String, String>,
    val apkStamp: String,
    val packagesStamp: String,
    val nativeStamp: String,
) {

    /**
     * The exact environment of the server process. Secrets stay out of the contract file and are
     * injected here, at spawn time, so `runtime.json` never has to be secured beyond mode 0600.
     */
    fun spawnEnvironment(password: String, gitHubToken: String?): Map<String, String> {
        val result = LinkedHashMap(env)
        if (password.isNotEmpty()) result[OPENCODE_SERVER_PASSWORD] = password
        if (!gitHubToken.isNullOrEmpty()) result["GH_TOKEN"] = gitHubToken
        result[OPENCODE_PORT] = port.toString()
        return result
    }

    /**
     * Environment passed to `/system/bin/sh`, the parent of the real server. It is the only place
     * where the bionic exec shim is added to a JVM-spawned process: the shim's `execve()` route
     * strips it before the glibc loader starts, so the server itself never loads a bionic `.so`.
     */
    fun serverProcessEnvironment(password: String, gitHubToken: String?): Map<String, String> {
        val result = spawnEnvironment(password, gitHubToken).toMutableMap()
        // liboc-pathmap.so rewrites the paths it returns to the Termux spelling when OC_USER_HOME
        // is set. That is useful for legacy programs, but the CLI derives its workspace root from
        // getcwd(): with the hint present it sees /data/data/com.termux/files/home, which does not
        // exist in this sandbox, and every location lookup fails with "Location not found".
        // HOME is still exported with the real path, and child processes get OC_USER_HOME back
        // from oc-gopatch/oc-exec, so only the server loses the misleading translation.
        result.remove("OC_USER_HOME")
        if (execShim != null) {
            result["LD_PRELOAD"] = execShim
        } else {
            result.remove("LD_PRELOAD")
        }
        return result
    }

    /**
     * Environment of a shell process: the interactive terminal and the shells started by the
     * `opencode-pty` helper (both its PTY and pipe mode).
     *
     * A shell needs these values before any rc file or login profile runs. In particular
     * `LD_LIBRARY_PATH` must already contain `$PREFIX/lib` when bash is exec'd, otherwise Android's
     * linker cannot find `libandroid-support.so` (a `DT_NEEDED` of the packaged bash) and dies
     * before `etc/profile` gets a chance to source the generated script. The exec shim is added
     * here for the same reason: it must be present in the very first bionic process.
     *
     * Everything else comes from [env], the same map that produced the server process and the
     * generated shell script. There is deliberately no second list of terminal variables.
     */
    fun shellEnvironment(terminal: Boolean = false): Map<String, String> {
        // [env] already owns OC_PREFIX/OC_USER_HOME (RuntimeEnv.build writes them once) and the
        // path-map preload reads those exact keys. Only the exec shim is added here: it is a
        // process-local launcher detail, not part of the exported contract.
        val result = LinkedHashMap(env)
        execShim?.let { result["LD_PRELOAD"] = it }
        if (terminal) result["OPENCODE_TERMINAL"] = "1"
        return result
    }

    /**
     * Environment for short bionic helper processes started directly by the JVM (asset verification,
     * package extraction). It keeps the app's paths and OS hints from [env], but deliberately drops
     * `LD_LIBRARY_PATH`/`LD_PRELOAD`: those helpers are bionic or receive a glibc loader explicitly,
     * and a prefix library path there would shadow Android's own libraries.
     */
    fun bootstrapEnvironment(overrides: Map<String, String> = emptyMap()): Map<String, String> {
        val result = LinkedHashMap<String, String>()
        for (key in listOf(
            "HOME", "PREFIX", "PATH", "TMPDIR", "TERM", "COLORTERM", "LANG",
            "DEBIAN_FRONTEND", "TZDIR", "TERMINFO",
        )) {
            env[key]?.let { result[key] = it }
        }
        result["OC_PREFIX"] = prefix
        result["OC_USER_HOME"] = home
        env["OC_EXEC_SHIM"]?.let { result["OC_EXEC_SHIM"] = it }
        env["OC_EXEC_WRAPPER_BIN"]?.let { result["OC_EXEC_WRAPPER_BIN"] = it }
        env["OC_EXEC_WRAPPER_DIR"]?.let { result["OC_EXEC_WRAPPER_DIR"] = it }
        result["OC_GLIBC_LOADER"] = loader
        result["OC_GLIBC_LIB_DIR"] = glibcLibDir
        result.putAll(overrides)
        return result
    }

    /**
     * The loader search path. Prefix libraries come first so a patched Termux build wins over the
     * distribution copy, exactly like `oc_library_path()` in native/common/oc_contract.h and the
     * native launcher. This is the only place the Kotlin side spells it out.
     */
    val libraryPathForLoader: String
        get() = "$prefix/lib:$glibcLibDir"

    /** The shell command that executes the downloaded glibc binary through this prefix's loader. */
    fun launchCommand(pidFile: String): String {
        val preloadPath = preload?.takeIf { it.isNotEmpty() }
        val preloadArg = preloadPath?.let { " --preload '${shellQuote(it)}'" }.orEmpty()
        // OC_REAL_EXE belongs to the loader route, not to the shared environment: exporting it
        // here (only when pathmap is really preloaded) keeps it out of the bionic shells that
        // inherit serverProcessEnvironment(), while the first glibc process still gets the true
        // /proc/self/exe. pathmap's cmdline fallback covers a launch that omits it.
        val realExe = if (preloadPath != null) {
            "export OC_REAL_EXE='${shellQuote(binaryPath)}'; "
        } else {
            ""
        }
        val exec = "exec '$loader'$preloadArg --library-path '${shellQuote(libraryPathForLoader)}'" +
            " '${shellQuote(binaryPath)}' serve --hostname 127.0.0.1 --port $port"
        return "echo \$\$ > '${shellQuote(pidFile)}'; $realExe$exec"
    }

    /**
     * Reusable `export` block for the generated shell script. The shell script keeps its
     * shell-only helpers (wrappers, npm caches, locale fallbacks), but every variable that also
     * exists in the server process comes from this single map.
     */
    fun shellExports(): String = buildString {
        append("# Generated from RuntimeContract (schema $schema). Do not edit by hand.\n")
        for ((key, value) in env.toSortedMap()) {
            if (key == BASH_ENV) continue // the script sets BASH_ENV to its own path below
            append("export ").append(key).append("='").append(shellQuote(value)).append("'\n")
        }
        append("export ").append(BASH_ENV).append("='").append(shellQuote(envScriptPathValue())).append("'\n")
        // Never write the password into the script. The generated environment reads the 0600
        // file at source time, so the secret is resolved by the shell, not baked into the APK.
        append("if [ -r \"$passwordFilePath\" ]; then\n")
        append("  OPENCODE_SERVER_PASSWORD=\"$(cat \"$passwordFilePath\")\"\n")
        append("  export OPENCODE_SERVER_PASSWORD\n")
        append("fi\n")
    }

    /** Stable identity of the environment. Secrets and generation are excluded on purpose. */
    fun contractHash(): String {
        val canonical = buildString {
            append("schema=").append(schema).append('\n')
            append("abi=").append(abi).append('\n')
            append("prefix=").append(prefix).append('\n')
            append("home=").append(home).append('\n')
            append("ocHome=").append(ocHome).append('\n')
            append("port=").append(port).append('\n')
            append("binary=").append(binaryPath).append('\n')
            append("sha=").append(binarySha256).append('\n')
            append("loader=").append(loader).append('\n')
            append("preload=").append(preload.orEmpty()).append('\n')
            append("nativeLibDir=").append(nativeLibraryDir).append('\n')
            append("execShim=").append(execShim.orEmpty()).append('\n')
            append("execWrapperBin=").append(execWrapperBin.orEmpty()).append('\n')
            append("execWrapperDir=").append(execWrapperDir).append('\n')
            append("libraryPath=").append(libraryPath.joinToString(":")).append('\n')
            append("pty=").append(ptyBin.orEmpty()).append('\n')
            append("socket=").append(ptySocketDir).append('\n')
            append("pathmap=").append(pathmapPath).append('\n')
            append("apk=").append(apkStamp).append('\n')
            append("packages=").append(packagesStamp).append('\n')
            append("native=").append(nativeStamp).append('\n')
            for ((key, value) in env.toSortedMap()) {
                if (key == OPENCODE_SERVER_PASSWORD || key == "GH_TOKEN" || key == OPENCODE_PORT) continue
                append(key).append('=').append(value).append('\n')
            }
        }
        return sha256(canonical)
    }

    /** Persistent manifest for the CLI/watchdog. It contains a reference to the secret, never the value. */
    fun toJson(): String {
        val json = JSONObject()
        json.put("schema", schema)
        json.put("abi", abi)
        json.put("port", port)
        json.put("health", healthPath)
        val paths = JSONObject()
        paths.put("prefix", prefix)
        paths.put("home", home)
        paths.put("ocHome", ocHome)
        json.put("paths", paths)
        val binary = JSONObject()
        binary.put("path", binaryPath)
        binary.put("sha256", binarySha256)
        binary.put("version", binaryVersion)
        json.put("binary", binary)
        val launch = JSONObject()
        launch.put("loader", loader)
        launch.put("preload", preload ?: JSONObject.NULL)
        launch.put("libraryPath", org.json.JSONArray(libraryPath))
        json.put("launch", launch)
        val exec = JSONObject()
        exec.put("nativeLibraryDir", nativeLibraryDir)
        exec.put("shim", execShim ?: JSONObject.NULL)
        exec.put("wrapperBin", execWrapperBin ?: JSONObject.NULL)
        exec.put("wrapperDir", execWrapperDir)
        json.put("exec", exec)
        val helpers = JSONObject()
        helpers.put("pty", ptyBin ?: JSONObject.NULL)
        helpers.put("ptySocketDir", ptySocketDir)
        helpers.put("ripgrep", ripgrepPath)
        helpers.put("pathmap", pathmapPath)
        json.put("helpers", helpers)
        val auth = JSONObject()
        auth.put("user", authUser)
        auth.put("passwordRef", passwordRef)
        auth.put("pair", pairPath)
        auth.put("connect", connectPath)
        json.put("auth", auth)
        val stamps = JSONObject()
        stamps.put("apk", apkStamp)
        stamps.put("packages", packagesStamp)
        stamps.put("native", nativeStamp)
        json.put("stamps", stamps)
        json.put("contractHash", contractHash())
        return json.toString(2)
    }

    private fun envScriptPathValue(): String = env[BASH_ENV] ?: ""

    private val passwordFilePath: String get() = "$ocHome/server-password"

    companion object {
        // Bumped when the server environment changes without changing `env`: an orphan of an
        // older build must not be adopted, or it keeps the old (wrong) workspace location.
        const val SCHEMA = 2

        /** Default `opencode serve` port. The shell script only needs a placeholder input. */
        const val DEFAULT_PORT = 49374

        const val OPENCODE_SERVER_PASSWORD = "OPENCODE_SERVER_PASSWORD"
        const val OPENCODE_PORT = "OPENCODE_PORT"
        const val BASH_ENV = "BASH_ENV"

        /** The HTTP surface of the local server, in one place for every client. */
        const val AUTH_USER = "opencode"
        const val HEALTH_PATH = "/api/info"
        const val PAIR_PATH = "/api/pair"
        const val CONNECT_PATH = "/auth/connect/"
        const val COOKIE_PREFIX = "opencode_session_"

        /** Read the hash a spawned server stamped into `$OC_HOME/.server-contract`. */
        fun readHash(file: File): String? = try {
            if (!file.isFile) null else file.readText().trim().ifEmpty { null }
        } catch (e: Exception) {
            null
        }

        fun writeHash(file: File, hash: String) {
            try {
                file.parentFile?.mkdirs()
                file.writeText(hash + "\n")
            } catch (e: Exception) {
                // The stamp is an optimisation: without it adoption falls back to a restart.
            }
        }

        fun sha256(value: String): String {
            val bytes = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
            return buildString(bytes.size * 2) {
                for (byte in bytes) {
                    val unsigned = byte.toInt() and 0xFF
                    append(Character.forDigit(unsigned ushr 4, 16))
                    append(Character.forDigit(unsigned and 0x0F, 16))
                }
            }
        }

        /** Shell-safe single-quoted content. POSIX has no escape inside single quotes except ending them. */
        fun shellQuote(value: String): String = value.replace("'", "'\\''")

        /** Stable hex of a byte array, used for binary stamps. */
        fun hex(bytes: ByteArray): String = buildString(bytes.size * 2) {
            for (byte in bytes) append(String.format(Locale.US, "%02x", byte.toInt() and 0xFF))
        }
    }
}

/** Pure renderer: turns resolved inputs into the one contract all layers consume. */
object RuntimeEnv {

    fun build(inputs: RuntimeInputs): RuntimeContract {
        val env = LinkedHashMap<String, String>()
        val execWrapperDir = File(inputs.prefix, "libexec/oc-bin").absolutePath
        val pathEntries = ArrayList<String>()
        // Symlinks here point at the APK exec wrapper. Being first in PATH makes even a Go
        // program's raw execve() (which LD_PRELOAD cannot intercept) route through oc-gopatch.
        pathEntries.add(execWrapperDir)
        pathEntries.add("${inputs.prefix}/bin")
        inputs.javaHome?.let { pathEntries.add("$it/bin") }
        inputs.androidSdkHome?.let { sdk ->
            for (relative in listOf(
                "cmdline-tools/latest/bin", "cmdline-tools/bin", "tools/bin", "platform-tools",
            )) {
                File(sdk, relative).takeIf { it.isDirectory }?.let { pathEntries.add(it.absolutePath) }
            }
        }
        pathEntries.add("/system/bin")

        env["HOME"] = inputs.home
        env["PREFIX"] = inputs.prefix
        // The generic exec wrapper resolves commands below this prefix. It runs in server
        // processes too, which do not go through shellEnvironment(), so both hints live here.
        env["OC_PREFIX"] = inputs.prefix
        env["OC_USER_HOME"] = inputs.home
        env["PATH"] = pathEntries.joinToString(":")
        inputs.javaHome?.let { env["JAVA_HOME"] = it }
        env["JAVA_TOOL_OPTIONS"] = inputs.javaToolOptions
        env["GRADLE_USER_HOME"] = inputs.gradleUserHome
        env["ANDROID_USER_HOME"] = inputs.androidUserHome
        inputs.androidSdkHome?.let {
            env["ANDROID_HOME"] = it.absolutePath
            env["ANDROID_SDK_ROOT"] = it.absolutePath
        }
        // `pkg install` empties `$PREFIX/tmp`, so anything that must survive a package update
        // (downloaded archives, build staging, agent scratch files) belongs in OC_HOME/tmp.
        env["TMPDIR"] = "${inputs.ocHome}/tmp"
        // Native launchers keep a descriptor on this directory so the relocated semaphore library
        // can use the 40-byte /proc/self/fd/9/ alias regardless of the install path length.
        env["OC_SEMAPHORE_DIR"] = TermuxSemaphorePath.directory(File(inputs.prefix)).absolutePath
        env["TERM"] = "xterm-256color"
        env["LANG"] = "C.UTF-8"
        if (File(inputs.prefix, "share/zoneinfo").isDirectory) {
            env["TZDIR"] = "${inputs.prefix}/share/zoneinfo"
        }
        // Termux ncurses looks in the prefix database before the system one. It belongs to the
        // contract like every other runtime path, so the terminal does not need a second copy.
        if (File(inputs.prefix, "share/terminfo").isDirectory) {
            env["TERMINFO"] = "${inputs.prefix}/share/terminfo"
        }
        env["COLORTERM"] = "truecolor"
        inputs.bashPath?.let { env["SHELL"] = it }
        env[RuntimeContract.BASH_ENV] = inputs.envScriptPath
        env["DEBIAN_FRONTEND"] = "noninteractive"
        env["OPENCODE_DISABLE_AUTOUPDATE"] = "1"
        // OC_REAL_EXE is route-local, not part of the shared environment: only a process that
        // actually runs with liboc-pathmap.so preloaded may claim a different /proc/self/exe.
        // native/oc-exec, oc-gopatch and oc-launcher set it on that route; a bionic shell that
        // inherits this map must never see a stale value. pathmap recovers the target from
        // /proc/self/cmdline when the loader is started by hand.
        // The W^X shim lives in nativeLibraryDir (apk_data_file). It is exported to shells and
        // child processes, but every glibc route strips LD_PRELOAD before starting ld-linux.
        inputs.execShim?.let { env["OC_EXEC_SHIM"] = it }
        inputs.execWrapperBin?.let { env["OC_EXEC_WRAPPER_BIN"] = it }
        env["OC_EXEC_WRAPPER_DIR"] = execWrapperDir
        env["OC_GLIBC_LOADER"] = inputs.loader
        env["OC_GLIBC_LIB_DIR"] = inputs.glibcLibDir
        inputs.ptyBin?.let { env["OPENCODE_PTY_BIN"] = it }
        env["OPENCODE_PTY_SOCKET_DIR"] = inputs.ptySocketDir

        inputs.caBundlePath?.let { cert ->
            env["SSL_CERT_FILE"] = cert
            env["CURL_CA_BUNDLE"] = cert
            env["NODE_EXTRA_CA_CERTS"] = cert
            env["REQUESTS_CA_BUNDLE"] = cert
            env["PIP_CERT"] = cert
            env["GIT_SSL_CAINFO"] = cert
        }

        val libraryPath = ArrayList<String>()
        inputs.javaHome?.let { java ->
            File(java, "lib/server").takeIf { it.isDirectory }?.let { libraryPath.add(it.absolutePath) }
            File(java, "lib").takeIf { it.isDirectory }?.let { libraryPath.add(it.absolutePath) }
        }
        File(inputs.prefix, "lib").takeIf { it.isDirectory }?.let { libraryPath.add(it.absolutePath) }
        if (libraryPath.isNotEmpty()) {
            env["LD_LIBRARY_PATH"] = libraryPath.joinToString(":")
        }

        inputs.gitExecPath?.let { env["GIT_EXEC_PATH"] = it }
        inputs.gitTemplateDir?.let { env["GIT_TEMPLATE_DIR"] = it }
        if (inputs.gitSystemConfigPath != null) {
            env["GIT_CONFIG_SYSTEM"] = inputs.gitSystemConfigPath
        } else {
            env["GIT_CONFIG_NOSYSTEM"] = "1"
        }
        env["GIT_ATTR_NOSYSTEM"] = "1"
        inputs.opensslConfPath?.let { env["OPENSSL_CONF"] = it }
        inputs.opensslModulesPath?.let { env["OPENSSL_MODULES"] = it }
        inputs.opensslEnginesPath?.let { env["OPENSSL_ENGINES"] = it }

        return RuntimeContract(
            abi = inputs.abi,
            prefix = inputs.prefix,
            home = inputs.home,
            ocHome = inputs.ocHome,
            port = inputs.port,
            binaryPath = inputs.binaryPath,
            binarySha256 = inputs.binarySha256,
            binaryVersion = inputs.binaryVersion,
            loader = inputs.loader,
            preload = inputs.preload,
            glibcLibDir = inputs.glibcLibDir,
            nativeLibraryDir = inputs.nativeLibraryDir,
            execShim = inputs.execShim,
            execWrapperBin = inputs.execWrapperBin,
            execWrapperDir = execWrapperDir,
            libraryPath = libraryPath,
            ptyBin = inputs.ptyBin,
            ptySocketDir = inputs.ptySocketDir,
            ripgrepPath = inputs.ripgrepPath,
            pathmapPath = inputs.pathmapPath,
            healthPath = RuntimeContract.HEALTH_PATH,
            authUser = RuntimeContract.AUTH_USER,
            pairPath = RuntimeContract.PAIR_PATH,
            connectPath = RuntimeContract.CONNECT_PATH,
            passwordRef = "store:opencode_store/server_password",
            env = env,
            apkStamp = inputs.apkStamp,
            packagesStamp = inputs.packagesStamp,
            nativeStamp = inputs.nativeStamp,
        )
    }
}
