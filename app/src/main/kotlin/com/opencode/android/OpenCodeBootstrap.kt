package com.opencode.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import android.util.Base64
import android.util.Log
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import java.io.BufferedInputStream
import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.Inet6Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.URL
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.regex.Pattern

/**
 * Bootstraps the official OpenCode CLI natively inside Android and keeps it runnable.
 *
 * The official OpenCode CLI is only published as a glibc ELF binary, while Android only ships
 * bionic. The binary runs through the glibc loader with `liboc-pathmap.so` preloaded, which
 * translates the missing FHS paths and makes `/proc/self/exe` resolve to the real binary, the way
 * a normal Linux program does:
 *
 * ```
 * download the official npm tarball @opencode/cli-linux-<arch>
 *   -> unpack package/bin/opencode in Kotlin (no tar binary needed)
 *   -> relocate the glibc runtime and make the launcher run it through ld-linux + liboc-pathmap
 *   -> start the binary through the loader: /proc/self/exe is the binary, so OpenCode can spawn
 *      its own background `serve` process
 * ```
 *
 * Everything is done from this single object so that the installation keeps its progress,
 * survives the app being killed mid download and is able to repair itself afterwards. No root,
 * no proot and no chroot is needed.
 */
object OpenCodeBootstrap {

    internal const val LOG_TAG = "OpenCodeBootstrap"

    /* ------------------------------------------------------------------ public API */

    /** The command the user types inside the terminal to start the OpenCode TUI. */
    const val OPENCODE_COMMAND = "opencode"

    /**
     * A listener that is notified every time the state of the installation changes. The callback
     * is always invoked on the UI thread.
     */
    fun interface InstallListener {
        fun onOpenCodeInstallStateChanged(state: OpenCodeInstallState?)
    }

    /* ------------------------------------------------------------------ paths */

    /** App-private Termux-like prefix, eg. `/data/data/com.opencode.android/files/usr`. */
    internal const val PREFIX = RuntimePaths.PREFIX /* alias */

    /**
     * Root of the sandbox (`context.getApplicationInfo().dataDir`). It has exactly the same length
     * as the prefix that is baked into the Termux packages
     * (`/data/data/com.termux/files/usr`), which makes it possible to relocate compiled-in paths
     * in place: every byte is replaced one to one, so no offset moves.
     */
    internal const val DATA_DIR = RuntimePaths.DATA_DIR /* alias */

    /** Alias of [PREFIX]/glibc, target of the relocated loader search path. */
    internal const val GLIBC_ALIAS_DIR = RuntimePaths.GLIBC_ALIAS_DIR /* alias */

    /** Alias of [PREFIX]/etc, target of the relocated login profile of bash. */
    internal const val ETC_ALIAS_DIR = RuntimePaths.ETC_ALIAS_DIR /* alias */

    /** App-private Termux-like home, eg. `/data/data/com.opencode.android/files/home`. */
    internal const val HOME = RuntimePaths.HOME /* alias */

    /** State directory of the installer. */
    internal const val OC_HOME = RuntimePaths.OC_HOME /* alias */

    /** Directory holding the installed OpenCode builds. */
    internal const val INSTALL_DIR = RuntimePaths.INSTALL_DIR /* alias */

    /** Directory holding the `opencode` symlink. */
    internal const val LINK_DIR = RuntimePaths.LINK_DIR /* alias */

    /** Symlink pointing to the currently installed binary. */
    internal const val LINK_PATH = RuntimePaths.LINK_PATH /* alias */

    /** Contains the version that is currently installed. */
    internal const val READY_MARKER_PATH = RuntimePaths.READY_MARKER_PATH /* alias */

    /** Fixed bionic launcher that runs the installed OpenCode build through the glibc loader. */
    internal const val LAUNCHER_PATH = RuntimePaths.LAUNCHER_PATH /* alias */

    /** Records which app build extracted the current OpenCode launcher. */
    internal const val LAUNCHER_MARKER_PATH = RuntimePaths.LAUNCHER_MARKER_PATH /* alias */

    /**
     * The `opencode-pty` helper that the web terminal spawns. It is built from pure C by this
     * project and shipped as a bionic asset, so it no longer depends on the version-specific
     * glibc executable embedded in a downloaded OpenCode CLI.
     */
    internal const val PTY_BIN_PATH = RuntimePaths.PTY_BIN_PATH /* alias */

    /**
     * Directory below which the `opencode-pty` daemon creates its unix socket. It falls back to
     * `/tmp`, which does not exist on Android, so without this the daemon dies with EACCES and the
     * terminal never opens. The path must stay short: a unix socket path is limited to 107 bytes
     * and `<dir>/opencode-pty-<uid>/<32 hex>.sock` already uses 57 of them, so neither [OC_HOME]
     * nor `$PREFIX/tmp/opencode` fits.
     */
    internal const val PTY_SOCKET_DIR = RuntimePaths.PTY_SOCKET_DIR /* alias */

    /** Records which app build extracted the C terminal helper. */
    internal const val PTY_MARKER_PATH = RuntimePaths.PTY_MARKER_PATH /* alias */

    /** Timeout for `opencode-pty --version`, also the sanity check of the helper. */
    private const val PTY_VERIFY_TIMEOUT_MS = 20_000L

    /** Timeout for `rg --version` through the cache wrapper. */
    private const val RIPGREP_VERIFY_TIMEOUT_MS = 10_000L

    /**
     * Directory in which OpenCode caches helper binaries that it downloads itself (`rg`, the pty
     * helper, …). It belongs to OpenCode, so the app only seeds entries it can provide in a form
     * that Android can execute.
     */
    internal const val OPENCODE_CACHE_BIN_DIR = RuntimePaths.OPENCODE_CACHE_BIN_DIR /* alias */

    /**
     * Cached ripgrep of OpenCode. OpenCode downloads ripgrep 15.1.0 for `arm64-linux` here and
     * reuses the file on every start. That build is a glibc executable with
     * `PT_INTERP=/lib/ld-linux-aarch64.so.1`, a path that does not exist on Android, so the
     * built-in `grep`/`glob` tools fail with "ripgrep execution failed". The app replaces the
     * cache entry with a wrapper around the bionic ripgrep of the prefix.
     */
    internal const val RIPGREP_CACHE_PATH = RuntimePaths.RIPGREP_CACHE_PATH /* alias */

    /** Directory used while downloading and patching. */
    internal const val TMP_DIR = RuntimePaths.TMP_DIR /* alias */

    /** Directory holding the glibc loader shipped by `glibc-runner`. */
    internal const val GLIBC_LIB_DIR = RuntimePaths.GLIBC_LIB_DIR /* alias */

    /**
     * Loader search path for the app's own glibc launches. It must match
     * `oc_library_path()` in native/common/oc_contract.h: prefix libraries first, then the glibc
     * runtime, so a patched Termux build wins over the distribution copy.
     */
    internal const val GLIBC_LIBRARY_PATH = RuntimePaths.GLIBC_LIBRARY_PATH /* alias */

    /** Symlink to the currently installed OpenCode binary, `opencode`. */
    internal const val OPENCODE_BIN_PATH = RuntimePaths.OPENCODE_BIN_PATH /* alias */

    /** Symlink to [BRIDGE_PATH], `pkg`. */
    internal const val PKG_PATH = RuntimePaths.PKG_PATH /* alias */

    /** Kotlin/Native executable behind `pkg`. */
    internal const val BRIDGE_PATH = RuntimePaths.BRIDGE_PATH /* alias */

    /** glibc preload library that maps the Termux roots into this prefix. */
    internal const val PATHMAP_PATH = RuntimePaths.PATHMAP_PATH /* alias */

    /** Static helper that patches and starts downloaded programs. */
    internal const val GOPATCH_PATH = RuntimePaths.GOPATCH_PATH /* alias */

    /** Entry point for downloaded programs, `oc-run`. */
    internal const val OCRUN_PATH = RuntimePaths.OCRUN_PATH /* alias */

    /** Records which app build extracted the current bridge. */
    internal const val BRIDGE_MARKER_PATH = RuntimePaths.BRIDGE_MARKER_PATH /* alias */

    /** Records which app build extracted the native helpers (`oc-gopatch`, `liboc-pathmap.so`). */
    internal const val NATIVE_TOOLS_MARKER_PATH = RuntimePaths.NATIVE_TOOLS_MARKER_PATH /* alias */

    /** Environment snippet that the shell startup files of the runtime source. */
    internal const val ENV_SCRIPT_PATH = RuntimePaths.ENV_SCRIPT_PATH /* alias */

    /**
     * Gradle user home. Gradle normally derives it from the JVM `user.home`, which the Termux JDK
     * resolves to the home of the Termux app. Exporting it explicitly keeps the build cache,
     * `gradle.properties` and the wrapper distribution inside this app's sandbox.
     */
    internal const val GRADLE_USER_HOME = RuntimePaths.GRADLE_USER_HOME /* alias */

    /** Managed file below [GRADLE_USER_HOME] that points AGP at the native `aapt2`. */
    internal const val GRADLE_PROPERTIES_PATH = RuntimePaths.GRADLE_PROPERTIES_PATH /* alias */

    /** Android user home used by the SDK command-line tools (`sdkmanager`, `avdmanager`). */
    internal const val ANDROID_USER_HOME = RuntimePaths.ANDROID_USER_HOME /* alias */

    /** Markers of the block that the app manages in [GRADLE_PROPERTIES_PATH]. */
    internal const val GRADLE_BLOCK_BEGIN = RuntimePaths.GRADLE_BLOCK_BEGIN /* alias */
    internal const val GRADLE_BLOCK_END = RuntimePaths.GRADLE_BLOCK_END /* alias */

    /**
     * HTTP Basic user name the `opencode serve` of the 2.x line expects. Kept as an alias of the
     * contract constant so the bootstrap, the HTTP client and the pairing link cannot disagree.
     */
    const val SERVER_USER = RuntimeContract.AUTH_USER

    /** Password of the server, exported by the environment and used by the WebView. */
    internal const val SERVER_PASSWORD_PATH = RuntimePaths.SERVER_PASSWORD_PATH /* alias */

    /** Installer script of older versions, removed on sight. */
    internal const val LEGACY_SETUP_SCRIPT_PATH = RuntimePaths.LEGACY_SETUP_SCRIPT_PATH /* alias */

    /** DNS configuration of Termux. */
    internal const val RESOLV_CONF_PATH = RuntimePaths.RESOLV_CONF_PATH /* alias */

    /**
     * Configuration directory of the glibc runtime. libc reads `resolv.conf`, `hosts` and
     * `nsswitch.conf` from here (via the `<dataDir>/glibc` alias), which is where the resolver
     * configuration has to be written.
     */
    internal const val GLIBC_ETC_DIR = RuntimePaths.GLIBC_ETC_DIR /* alias */

    /*
     * `.glibc-relocated` and the 8 MB relocation limit live in GlibcRuntime, together with the
     * rewrite that writes and reads them.
     */

    /**
     * State of the prefix that the last full maintenance pass repaired. When the app, the APK,
     * the package marker and the package directories are unchanged, the next start only runs the
     * cheap pass instead of scanning bin/, lib/ and the node tree again.
     */
    internal const val MAINTENANCE_STAMP_PATH = RuntimePaths.MAINTENANCE_STAMP_PATH /* alias */

    /** Bumped when the maintenance stamp has to be invalidated for a new app build. */
    internal const val MAINTENANCE_VERSION = 1

    /**
     * Configuration file of the OpenSSL package. Termux installs it below `etc/tls`, because
     * the package also keeps its certificate store there. The compiled-in default still points
     * at `/data/data/com.termux/files/usr/etc/tls/openssl.cnf`, which belongs to the Termux app
     * and is unreadable here, so the variable has to be exported explicitly.
     */
    internal const val OPENSSL_CONF_PATH = RuntimePaths.OPENSSL_CONF_PATH /* alias */

    /**
     * Provider modules of OpenSSL 3 (`legacy.so`, …). Like the configuration file, the compiled
     * default points into the Termux app, so a program that loads a provider other than the
     * built-in default one would fail with "module not found".
     */
    internal const val OPENSSL_MODULES_PATH = RuntimePaths.OPENSSL_MODULES_PATH /* alias */

    /** Engines of OpenSSL 3 (`capi.so`, …), also looked up in the unreadable Termux prefix. */
    internal const val OPENSSL_ENGINES_PATH = RuntimePaths.OPENSSL_ENGINES_PATH /* alias */

    /**
     * CA bundle that every TLS stack of the runtime uses. It is seeded from the APK when the
     * `ca-certificates` package is missing or left a truncated file behind, see [ensureCaBundle].
     */
    internal const val CA_BUNDLE_PATH = RuntimePaths.CA_BUNDLE_PATH /* alias */

    /** Mozilla CA bundle shipped in the APK, the asset that seeds [CA_BUNDLE_PATH]. */
    internal const val CA_BUNDLE_ASSET = RuntimePaths.CA_BUNDLE_ASSET /* alias */

    /**
     * SHA-256 of [CA_BUNDLE_ASSET]. The asset is verified before it is materialized, so a broken
     * APK cannot silently install a corrupt trust store.
     */
    internal const val CA_BUNDLE_SHA256 =
        "796f1389bfea13c0ed78f663b765baaff54a508e5483786bd6ece73c5e3e3cbe"

    /** A real bundle is ~200 KB; anything below this is the truncated file seen after a crash. */
    internal const val MIN_CA_BUNDLE_SIZE = 1024L

    /* ------------------------------------------------------------------ constants */

    /** Bumped when the bridge binary has to be extracted again, even for the same app build. */
    internal const val BRIDGE_VERSION = 1

    /** Bumped when the OpenCode launcher has to be extracted again. */
    internal const val LAUNCHER_VERSION = 1

    /** First line of the profile this app writes, a profile without it is left alone. */
    internal const val PROFILE_MARKER =
        "# Managed by the OpenCode for Android app. opencode-profile-version: 2"

    /** Markers of the block that hooks the package environment into etc/bash.bashrc. */
    internal const val BASHRC_BLOCK_BEGIN = "# >>> OpenCode for Android package environment >>>"
    internal const val BASHRC_BLOCK_END = "# <<< OpenCode for Android package environment <<<"

    internal const val HTTP_CONNECT_TIMEOUT_MS = 20_000L
    internal const val HTTP_READ_TIMEOUT_MS = 60_000L
    internal const val VERIFY_TIMEOUT_MS = 90_000L

    internal const val PROCESS_POLL_INTERVAL_MS = 100L

    /** Maximum number of characters of a single command output kept in memory. */
    internal const val MAX_OUTPUT_CHARS = 256 * 1024

    /** Maximum length of the detail part of a notification. */
    internal const val MAX_DETAIL_CHARS = 900

    /** Prefix that the Termux packages are built for, it has the same length as [DATA_DIR]. */
    internal const val PREFIX_TERMUX = RuntimePaths.PREFIX_TERMUX /* alias */

    /** Home directory that is baked into the Termux profile scripts. */
    internal const val HOME_TERMUX = RuntimePaths.HOME_TERMUX /* alias */

    /**
     * Termux packages that are extracted into the app-private prefix before OpenCode is
     * downloaded: a shell, the core utilities (they provide `bin/env`, which the `#!/…/bin/env`
     * launchers of npm and pip need), the OpenSSL libraries used by git/gh/libcurl, the
     * certificate store and the glibc runtime (the loader and libraries that run OpenCode).
     *
     * The GNU text tools and ripgrep are part of the base toolchain as well. Android only ships
     * toybox versions of grep/sed/find/awk: they reject common GNU syntax (`grep -P`, the BRE
     * `\|`, `sed \s`/`\b`) and the built-in search tools of OpenCode need a bionic ripgrep. The
     * prefix has to come with working versions, otherwise a code-reading command fails with a
     * syntax error that looks like a bug in the file being read.
     *
     * `coreutils` currently pulls `openssl` in as a dependency, but that is an implementation
     * detail of the repository. Listing it here keeps the TLS libraries installed even if the
     * dependency graph changes.
     */
    internal val CORE_PACKAGES =
        listOf(
            "bash", "coreutils", "openssl", "ca-certificates", "glibc",
            "grep", "sed", "gawk", "findutils", "diffutils", "ripgrep",
        )

    internal val VERSION_OUTPUT_PATTERN = Pattern.compile("(?s).*\\d+\\.\\d+.*")

    /** Notification channel used for the progress and the result of an installation. */
    const val NOTIFICATION_CHANNEL_ID = "opencode_notification_channel"

    /** Name of the notification channel. */
    const val NOTIFICATION_CHANNEL_NAME = "OpenCode"

    /** Id of the notification used for the progress and the result of an installation. */
    const val NOTIFICATION_ID = 1338

    internal val sLock = Any()

    /** The installer that is currently running, null when nothing is being installed. */
    internal var sInstaller: OpenCodeInstaller? = null

    /** True while the silent maintenance of the runtime runs in the background. */
    internal var sMaintenanceRunning = false

    /** An update request that arrived while maintenance held the runtime. */
    internal var sUpdatePending = false

    /** The listeners that want to know about the progress of the installation. */
    internal val sListeners = CopyOnWriteArrayList<InstallListener>()

    /** The callbacks that are waiting for the installation to finish. */
    internal val sInstallWaiters = ArrayList<() -> Unit>()

    /** The state of the installation, it is mirrored on the disk. */
    internal var sState = OpenCodeInstallState()

    /** Cached server password, see [getServerPassword]. */
    private var sServerPassword: String? = null

    /** Last application context, used for best-effort native helper extraction. */
    @Volatile internal var appContext: Context? = null

    /** The handler of the UI thread, used to notify the listeners. */
    internal val sMainHandler = Handler(Looper.getMainLooper())

    /* ------------------------------------------------------------------ public API */

    /**
     * Make sure that the OpenCode runtime is complete and call [onReady] afterwards.
     *
     * If something is missing, the installer is started and [onReady] is called once the
     * installation finished (successfully or not). The callback is always invoked on the UI
     * thread. When an installation is already running, the request is queued and the progress is
     * shown by the listeners.
     */
    @JvmOverloads
    fun setupIfNeeded(context: Context?, onReady: (() -> Unit)? = null) {
        if (context == null) return
        appContext = context.applicationContext

        // Nothing has to be downloaded. Refresh the CLI entry points in the background without
        // showing any progress UI, otherwise the installation dialog would flash on every cold
        // start even though OpenCode is already installed.
        if (!isInstallRunning()) {
            val problems = runtimeProblems()
            if (problems.isEmpty()) {
                clearFinishedState()
                maintainInBackground(context)
                runOnUiThread(context, onReady)
                return
            }
            // An app update adds the Kotlin/Native bridge and replaces the old shell launchers with
            // symlinks. That only needs the cheap maintenance pass, not a 100 MB reinstall.
            if (problems.all { isEntryPointProblem(it) }) {
                Log.i(LOG_TAG, "Only the CLI entry points need to be refreshed: $problems")
                clearFinishedState()
                maintainInBackground(context)
                runOnUiThread(context, onReady)
                return
            }
        }

        val installer: OpenCodeInstaller
        synchronized(sLock) {
            val running = sInstaller
            if (running != null) {
                Log.i(LOG_TAG, "An installation is already running, queueing the request.")
                if (onReady != null) sInstallWaiters.add(onReady)
                return
            }
            installer = OpenCodeInstaller(context, false)
            sInstaller = installer
            if (onReady != null) sInstallWaiters.add(onReady)
        }

        installer.start()
    }

    /**
     * Force a (re)installation of the OpenCode runtime. The user is asked through the
     * notification, the installation itself runs in the background.
     */
    fun requestUpdate(context: Context?) {
        if (context == null) return
        appContext = context.applicationContext

        if (!isPrefixReady()) {
            Log.w(LOG_TAG, "The Linux toolchain prefix is not ready yet, cannot update OpenCode.")
            return
        }

        val installer: OpenCodeInstaller
        synchronized(sLock) {
            if (sInstaller != null) {
                Log.i(LOG_TAG, "An installation is already running, ignoring the update request.")
                return
            }
            if (sMaintenanceRunning) {
                // A deep maintenance pass may be repairing the same files; run the update right
                // after it instead of racing it.
                sUpdatePending = true
                Log.i(LOG_TAG, "Maintenance is running, queueing the update request.")
                return
            }
            installer = OpenCodeInstaller(context, true)
            sInstaller = installer
        }

        installer.start()
    }

    /**
     * Cheap check run whenever the app comes to the foreground: if the runtime is broken it is
     * repaired, otherwise nothing happens.
     */
    fun checkRuntime(context: Context?) {
        if (context == null) return
        appContext = context.applicationContext
        if (!isPrefixReady()) return

        val problems = runtimeProblems()
        if (problems.isEmpty()) {
            // Everything is fine, but the entry points may belong to an older build of the app, so
            // refresh them in the background.
            clearFinishedState()
            maintainInBackground(context)
        } else {
            Log.i(LOG_TAG, "The OpenCode runtime is incomplete: ${problems.joinToString(", ")}")
            setupIfNeeded(context, null)
        }
    }

    /**
     * Drop the state of an installation that finished (successfully or not) when the runtime is
     * complete, so that a stale result is not shown again on the next start.
     */
    private fun clearFinishedState() {
        synchronized(sLock) {
            if (sInstaller != null) return
            sState = OpenCodeInstallState()
        }
        OpenCodeInstallState.clear()
    }

    /**
     * Refresh the CLI entry points in the background. No progress is published and no dialog is
     * shown, so this is safe to call on every start of the app.
     */
    private fun maintainInBackground(context: Context) {
        synchronized(sLock) {
            // Never touch the runtime while an installation is replacing it.
            if (sInstaller != null || sMaintenanceRunning) return
            sMaintenanceRunning = true
        }

        Thread({
            try {
                // Housekeeping must never compete with the server start or the WebView with a
                // normal priority, so a deep pass does not make the app feel slow on a cold start.
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
                OpenCodeInstaller(context, false).apply {
                    logOnly = true
                    doMaintenance()
                }
            } catch (e: Exception) {
                Log.e(LOG_TAG, "Failed to maintain the OpenCode runtime", e)
            } finally {
                var updateQueued = false
                synchronized(sLock) {
                    sMaintenanceRunning = false
                    updateQueued = sUpdatePending
                    sUpdatePending = false
                }
                if (updateQueued) requestUpdate(context)
            }
        }, "opencode-maintenance").start()
    }

    /**
     * Read the state of the last installation from the disk. It has to be called once when the
     * process of the app starts, so that the screen of the app shows the real progress even when
     * Android killed the app while it was downloading something.
     */
    fun restoreState() {
        synchronized(sLock) {
            // An installation that is still running has a state that is up to date.
            if (sInstaller != null) return

            val saved = OpenCodeInstallState.load()
            // A succeeded or failed installation is stale when the runtime is complete, the app
            // must not show the result of an earlier run again on every start.
            if (!saved.running && (saved.done || saved.failed) && runtimeProblems().isEmpty()) {
                OpenCodeInstallState.clear()
                return
            }

            if (saved.running) {
                // The process was killed, the installation is not running anymore.
                saved.running = false
                saved.detail = "The app was closed, the installation was interrupted."
                saved.addStep("The previous installation was interrupted, it is resumed automatically.")
            }

            sState = saved
        }
    }

    /** The current state of the installation, never null. */
    fun getInstallState(): OpenCodeInstallState = synchronized(sLock) { copyOf(sState) }

    /**
     * Write the resolver configuration that the glibc runtime of this prefix reads.
     *
     * glibc cannot use the resolver of Android (bionic hands DNS over to netd); it reads its
     * nameservers from `$PREFIX/glibc/etc/resolv.conf`. The servers of the active network are
     * used, because they change with Wi-Fi, mobile data and VPN, so the file is rewritten every
     * time the network changes and the server starts. Public resolvers are only used when the
     * active network reports no resolver of its own.
     *
     * The order matters. Android reports the IPv6 DNS server first on many carriers, and glibc
     * tries the servers in the order they are listed. When the device has no IPv6 connectivity,
     * each lookup waits for the IPv6 timeout before it falls back to IPv4, and on a network whose
     * only resolver is IPv6-only every lookup fails with `EAI_AGAIN` even though the IPv4 side of
     * the connection works. IPv4 servers are therefore written first, and an IPv6 server is only
     * kept when this device actually has a global IPv6 address to reach it.
     */
    fun refreshResolvConf(context: Context?) = OpenCodeEnvironment.refreshResolvConf(context)

    fun getServerPassword(context: Context?): String = synchronized(sLock) {
        sServerPassword?.let { return it }

        var password: String? = null
        if (context != null) {
            try {
                password = OpenCodeSettings.serverPassword(context)
            } catch (e: Exception) {
                Log.w(LOG_TAG, "Could not read the server password", e)
            }
        }

        if (password == null || password.length < 16) {
            val random = ByteArray(24)
            SecureRandom().nextBytes(random)
            password = buildString(random.size * 2) {
                for (b in random) append(String.format(java.util.Locale.US, "%02x", b.toInt() and 0xFF))
            }
            if (context != null) {
                try {
                    OpenCodeSettings.setServerPassword(context, password)
                } catch (e: Exception) {
                    Log.w(LOG_TAG, "Could not store the server password", e)
                }
            }
        }

        val result = password ?: ""
        sServerPassword = result
        result
    }

    /** True while an installation is running. */
    fun isInstallRunning(): Boolean = synchronized(sLock) { sInstaller != null }

    /** Register a listener that is notified about every change of the state. */
    fun addInstallListener(listener: InstallListener?) {
        if (listener != null) sListeners.add(listener)
    }

    /** Unregister a listener. */
    fun removeInstallListener(listener: InstallListener?) {
        if (listener != null) sListeners.remove(listener)
    }

    /**
     * The list of things that are missing for OpenCode to run. An empty list means that the
     * runtime is complete.
     */
    fun runtimeProblems(): List<String> {
        val problems = ArrayList<String>()

        if (!isPrefixReady()) problems.add("the Linux toolchain ($PREFIX/bin/bash)")
        if (!File("$PREFIX/bin/sh").exists()) problems.add("the shell link ($PREFIX/bin/sh)")
        if (!File(READY_MARKER_PATH).isFile) problems.add("the installed version marker ($READY_MARKER_PATH)")
        if (!File(LINK_PATH).exists()) problems.add("the opencode symlink ($LINK_PATH)")
        if (!isExecutable(File(OPENCODE_BIN_PATH))) problems.add("the opencode command ($OPENCODE_BIN_PATH)")
        if (!isExecutable(File(BRIDGE_PATH))) problems.add("the CLI bridge ($BRIDGE_PATH)")
        if (!File(PKG_PATH).exists()) problems.add("the pkg symlink ($PKG_PATH)")
        if (findGlibcLoader() == null) problems.add("the glibc loader ($GLIBC_LIB_DIR/ld-linux-*.so.*)")

        return problems
    }

    /** True for a problem that the maintenance pass repairs without downloading anything. */
    private fun isEntryPointProblem(problem: String): Boolean =
        problem == "the opencode command ($OPENCODE_BIN_PATH)" ||
            problem == "the opencode symlink ($LINK_PATH)" ||
            problem == "the CLI bridge ($BRIDGE_PATH)" ||
            problem == "the pkg symlink ($PKG_PATH)"

    /** True if the OpenCode runtime is complete and can be started. */
    fun isRuntimeComplete(): Boolean = runtimeProblems().isEmpty()

    /** The version of OpenCode that is currently installed, or an empty string. */
    fun getInstalledVersion(): String = readTrimmed(File(READY_MARKER_PATH))

    /** True if the app-private Linux toolchain prefix is usable. */
    fun isPrefixReady(): Boolean {
        val bash = File("$PREFIX/bin/bash")
        return bash.isFile && bash.canExecute()
    }

    /**
     * Write the environment of the installed Termux packages and hook it into the shell startup
     * files of the prefix. The package service calls this after every installation: the Termux
     * binaries link against `$PREFIX/lib` and the git build has its helper programs below the old
     * Termux prefix. Idempotent, safe to call at any time.
     */
    fun ensurePackageEnvironment(context: Context? = null) = OpenCodeEnvironment.ensurePackageEnvironment(context)

    fun javaHome(): String? = OpenCodeEnvironment.javaHome()

    fun runtimeInputs(
        port: Int = RuntimeContract.DEFAULT_PORT,
        apkStamp: String = "",
        packagesStamp: String = "",
        nativeStamp: String = "",
        context: Context? = null,
        resolvePty: Boolean = true,
    ): RuntimeInputs = OpenCodeEnvironment.runtimeInputs(port, apkStamp, packagesStamp, nativeStamp, context, resolvePty)

    internal fun commandInputs(context: Context? = null): RuntimeInputs = OpenCodeEnvironment.commandInputs(context)

    fun installedBinary(): File? = OpenCodeEnvironment.installedBinary()

    fun javaToolOptions(): String = OpenCodeEnvironment.javaToolOptions()

    fun androidSdkRoots(): List<File> = OpenCodeEnvironment.androidSdkRoots()

    fun androidSdkHome(): File? = OpenCodeEnvironment.androidSdkHome()

    /* ======================================================================================
     * Helpers
     * ====================================================================================== */

    /** @return the npm architecture of the OpenCode build for this device, or null. */
    fun getOpenCodeArch(): String? = OpenCodeRelease.arch()

    /* -------------------------------------------------------------- APK/native runtime facade */

    fun nativeLibraryDir(context: Context? = appContext): String? = NativeRuntime.nativeLibraryDir(context)

    fun execShim(context: Context? = appContext): String? = NativeRuntime.execShim(context)

    fun nativeGlibcLoader(context: Context? = appContext): String? = NativeRuntime.nativeGlibcLoader(context)

    fun nativeGopatch(context: Context? = appContext): String? = NativeRuntime.nativeGopatch(context)

    fun nativeOcRun(context: Context? = appContext): String? = NativeRuntime.nativeOcRun(context)

    fun nativePty(context: Context? = appContext): String? = NativeRuntime.nativePty(context)

    fun nativeRipgrep(context: Context? = appContext): String? = NativeRuntime.nativeRipgrep(context)

    fun wrapExecutable(command: Array<String>): Array<String> = NativeRuntime.wrapExecutable(command)

    /** @return the glibc loader of the toolchain, or null if the glibc runtime is not installed. */
    fun findGlibcLoader(): String? = GlibcRuntime.findLoader()

    fun installNativeTools(context: Context? = appContext): Boolean = NativeRuntime.installNativeTools(context)

    fun terminalRuntimePath(context: Context? = appContext): String? = NativeRuntime.terminalRuntimePath(context)

    fun ensureTerminalRuntime(context: Context? = appContext): String? = NativeRuntime.ensureTerminalRuntime(context)

    internal fun ensureRipgrepRuntime(context: Context? = appContext) = NativeRuntime.ensureRipgrepRuntime(context)

    internal fun apkStamp(context: Context?): String = NativeRuntime.apkStamp(context)

    /* -------------------------------------------------------------- glibc runtime */

    /**
     * Make sure the glibc runtime of the prefix is relocated to this sandbox. Called
     * synchronously by the service before the server is spawned. See
     * [GlibcRuntime.ensureRelocated] for the rewrite and the generation rule.
     */
    fun ensureGlibcRelocated(): Boolean = GlibcRuntime.ensureRelocated()


    /** Replace strings inside a binary in place; used for the login shell paths of bash. */
    internal fun patchFileStrings(file: File?, vararg replacements: String): Int =
        GlibcRuntime.patchFileStrings(file, *replacements)

    /** @return the file the opencode symlink points to. */
    fun resolveLink(link: File): File = GlibcRuntime.resolveLink(link)

    /** @return true when the file exists and can be executed by the app. */
    fun isExecutable(file: File?): Boolean = GlibcRuntime.isExecutable(file)

    internal fun runOnUiThread(context: Context?, runnable: (() -> Unit)?) {
        if (runnable == null) return
        if (context == null) {
            runnable()
            return
        }
        sMainHandler.post { runnable() }
    }

    /** Save the state on the disk and notify the listeners about it. */
    internal fun publishState() {
        val snapshot: OpenCodeInstallState
        synchronized(sLock) {
            sState.updatedAt = SystemClock.uptimeMillis()
            snapshot = copyOf(sState)
        }

        OpenCodeInstallState.save(snapshot)

        for (listener in sListeners) {
            sMainHandler.post {
                try {
                    listener.onOpenCodeInstallStateChanged(snapshot)
                } catch (e: Exception) {
                    Log.e(LOG_TAG, "An install listener failed", e)
                }
            }
        }
    }

    /** @return a copy of the given state, the copy is safe to hand out. */
    private fun copyOf(state: OpenCodeInstallState): OpenCodeInstallState =
        OpenCodeInstallState().apply {
            stage = state.stage
            stagePercent = state.stagePercent
            overallPercent = state.overallPercent
            message = state.message
            detail = state.detail
            error = state.error
            bytesDone = state.bytesDone
            bytesTotal = state.bytesTotal
            running = state.running
            done = state.done
            failed = state.failed
            updatedAt = state.updatedAt
            steps.addAll(state.steps)
        }

    internal fun writeTextFile(file: File, content: String) {
        OpenCodeFiles.writeText(file, content)
    }

    internal fun writeTextFileQuietly(file: File, content: String) {
        OpenCodeFiles.writeTextQuietly(file, content)
    }

    /**
     * Write [content] only when the file does not have it yet. The maintenance pass runs on every
     * start, so rewriting unchanged shell files would touch the prefix and wake up watchers for
     * nothing.
     */
    internal fun writeTextFileIfChanged(file: File, content: String) {
        OpenCodeFiles.writeTextIfChanged(file, content)
    }

    /** @return the content of the file, or null when it does not exist. */
    internal fun readTextFile(file: File): String? = OpenCodeFiles.readText(file)

    internal fun readTextFileQuietly(file: File): String = OpenCodeFiles.readTextQuietly(file)

    internal fun readTrimmed(file: File): String = OpenCodeFiles.readTrimmed(file)

    internal fun copyFile(source: File, target: File): Boolean = OpenCodeFiles.copy(source, target)

    internal fun deleteQuietly(file: File?) {
        OpenCodeFiles.deleteQuietly(file)
    }

    /** The detail line of a download, eg. "OpenCode: 12.3 MB / 98.7 MB - 1.4 MB/s - 1m20s left". */
    internal fun formatTransferDetail(
        done: Long,
        total: Long,
        rate: Double,
        etaSeconds: Long,
    ): String = buildString {
        append("OpenCode: ").append(formatSize(done))
        if (total > 0) append(" / ").append(formatSize(total))
        if (rate > 0.01) append(" - ").append(String.format(Locale.US, "%.2f MB/s", rate))
        if (etaSeconds > 0) append(" - ").append(formatEta(etaSeconds)).append(" left")
    }

    private fun formatEta(seconds: Long): String {
        if (seconds <= 0) return "?"
        val minutes = seconds / 60
        val rest = seconds % 60
        return if (minutes <= 0) "${rest}s" else "${minutes}m${rest}s"
    }

    private fun formatSize(bytes: Long): String =
        if (bytes <= 0) "0 B" else "${bytes / (1024.0 * 1024.0)} MB"

    /** @return the last lines of a text, used for the notifications. */
    internal fun tail(text: String?, count: Int): String {
        if (text == null) return ""
        val split = text.split("\n")
        val from = maxOf(0, split.size - count)
        val sb = StringBuilder()
        for (i in from until split.size) sb.append(split[i]).append('\n')
        return sb.toString()
    }
}
