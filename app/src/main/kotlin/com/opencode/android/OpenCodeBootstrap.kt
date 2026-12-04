package com.opencode.android

import android.content.Context
import java.io.File

/**
 * Public facade for the runtime.
 *
 * The old bootstrap owned paths, constants, env, install state, installer wiring and native
 * helpers all at once. The core is now split by responsibility:
 * - [RuntimePaths] / [RuntimeConfig]  : immutable contract (paths + constants)
 * - [RuntimeContract] / [RuntimeEnv]  : resolved process/shell environment
 * - [OpenCodeEnvironment]              : env script, resolv.conf, CA, login profile
 * - [NativeRuntime] / [GlibcRuntime]   : APK helpers and glibc relocation
 * - [InstallStateStore]                : install/update/maintenance state
 * - [InstallCoordinator]               : install/repair/update decisions + server password
 * - [OpenCodeInstaller]                : install/update/repair workflow
 *
 * This object keeps the stable API used by the service, activity, terminal and package service.
 */
object OpenCodeBootstrap {

    internal const val LOG_TAG = RuntimeConfig.LOG_TAG

    /** The command the user types inside the terminal to start the OpenCode TUI. */
    const val OPENCODE_COMMAND = "opencode"

    fun interface InstallListener {
        fun onOpenCodeInstallStateChanged(state: OpenCodeInstallState?)
    }

    /* ------------------------------------------------------------------ paths (aliases) */

    internal const val PREFIX = RuntimePaths.PREFIX
    internal const val DATA_DIR = RuntimePaths.DATA_DIR
    internal const val GLIBC_ALIAS_DIR = RuntimePaths.GLIBC_ALIAS_DIR
    internal const val ETC_ALIAS_DIR = RuntimePaths.ETC_ALIAS_DIR
    internal const val HOME = RuntimePaths.HOME
    internal const val OC_HOME = RuntimePaths.OC_HOME
    internal const val INSTALL_DIR = RuntimePaths.INSTALL_DIR
    internal const val LINK_DIR = RuntimePaths.LINK_DIR
    internal const val LINK_PATH = RuntimePaths.LINK_PATH
    internal const val READY_MARKER_PATH = RuntimePaths.READY_MARKER_PATH
    internal const val LAUNCHER_PATH = RuntimePaths.LAUNCHER_PATH
    internal const val LAUNCHER_MARKER_PATH = RuntimePaths.LAUNCHER_MARKER_PATH
    internal const val PTY_BIN_PATH = RuntimePaths.PTY_BIN_PATH
    internal const val PTY_SOCKET_DIR = RuntimePaths.PTY_SOCKET_DIR
    internal const val PTY_MARKER_PATH = RuntimePaths.PTY_MARKER_PATH
    internal const val OPENCODE_CACHE_BIN_DIR = RuntimePaths.OPENCODE_CACHE_BIN_DIR
    internal const val RIPGREP_CACHE_PATH = RuntimePaths.RIPGREP_CACHE_PATH
    internal const val TMP_DIR = RuntimePaths.TMP_DIR
    internal const val GLIBC_LIB_DIR = RuntimePaths.GLIBC_LIB_DIR
    internal const val GLIBC_LIBRARY_PATH = RuntimePaths.GLIBC_LIBRARY_PATH
    internal const val OPENCODE_BIN_PATH = RuntimePaths.OPENCODE_BIN_PATH
    internal const val PKG_PATH = RuntimePaths.PKG_PATH
    internal const val BRIDGE_PATH = RuntimePaths.BRIDGE_PATH
    internal const val PATHMAP_PATH = RuntimePaths.PATHMAP_PATH
    internal const val GOPATCH_PATH = RuntimePaths.GOPATCH_PATH
    internal const val OCRUN_PATH = RuntimePaths.OCRUN_PATH
    internal const val BRIDGE_MARKER_PATH = RuntimePaths.BRIDGE_MARKER_PATH
    internal const val NATIVE_TOOLS_MARKER_PATH = RuntimePaths.NATIVE_TOOLS_MARKER_PATH
    internal const val ENV_SCRIPT_PATH = RuntimePaths.ENV_SCRIPT_PATH
    internal const val GRADLE_USER_HOME = RuntimePaths.GRADLE_USER_HOME
    internal const val GRADLE_PROPERTIES_PATH = RuntimePaths.GRADLE_PROPERTIES_PATH
    internal const val ANDROID_USER_HOME = RuntimePaths.ANDROID_USER_HOME
    internal const val GRADLE_BLOCK_BEGIN = RuntimePaths.GRADLE_BLOCK_BEGIN
    internal const val GRADLE_BLOCK_END = RuntimePaths.GRADLE_BLOCK_END
    const val SERVER_USER = RuntimeContract.AUTH_USER
    internal const val SERVER_PASSWORD_PATH = RuntimePaths.SERVER_PASSWORD_PATH
    internal const val LEGACY_SETUP_SCRIPT_PATH = RuntimePaths.LEGACY_SETUP_SCRIPT_PATH
    internal const val RESOLV_CONF_PATH = RuntimePaths.RESOLV_CONF_PATH
    internal const val GLIBC_ETC_DIR = RuntimePaths.GLIBC_ETC_DIR
    internal const val MAINTENANCE_STAMP_PATH = RuntimePaths.MAINTENANCE_STAMP_PATH
    internal const val OPENSSL_CONF_PATH = RuntimePaths.OPENSSL_CONF_PATH
    internal const val OPENSSL_MODULES_PATH = RuntimePaths.OPENSSL_MODULES_PATH
    internal const val OPENSSL_ENGINES_PATH = RuntimePaths.OPENSSL_ENGINES_PATH
    internal const val CA_BUNDLE_PATH = RuntimePaths.CA_BUNDLE_PATH
    internal const val CA_BUNDLE_ASSET = RuntimePaths.CA_BUNDLE_ASSET
    internal const val PREFIX_TERMUX = RuntimePaths.PREFIX_TERMUX
    internal const val HOME_TERMUX = RuntimePaths.HOME_TERMUX

    /* ------------------------------------------------------------------ config aliases */

    internal const val BRIDGE_VERSION = RuntimeConfig.BRIDGE_VERSION
    internal const val LAUNCHER_VERSION = RuntimeConfig.LAUNCHER_VERSION
    internal const val PROFILE_MARKER = RuntimeConfig.PROFILE_MARKER
    internal const val BASHRC_BLOCK_BEGIN = RuntimeConfig.BASHRC_BLOCK_BEGIN
    internal const val BASHRC_BLOCK_END = RuntimeConfig.BASHRC_BLOCK_END
    internal const val HTTP_CONNECT_TIMEOUT_MS = RuntimeConfig.HTTP_CONNECT_TIMEOUT_MS
    internal const val HTTP_READ_TIMEOUT_MS = RuntimeConfig.HTTP_READ_TIMEOUT_MS
    internal const val VERIFY_TIMEOUT_MS = RuntimeConfig.VERIFY_TIMEOUT_MS
    internal const val PROCESS_POLL_INTERVAL_MS = RuntimeConfig.PROCESS_POLL_INTERVAL_MS
    internal const val MAX_OUTPUT_CHARS = RuntimeConfig.MAX_OUTPUT_CHARS
    internal const val MAX_DETAIL_CHARS = RuntimeConfig.MAX_DETAIL_CHARS
    internal const val MAINTENANCE_VERSION = RuntimeConfig.MAINTENANCE_VERSION
    internal const val CA_BUNDLE_SHA256 = RuntimeConfig.CA_BUNDLE_SHA256
    internal const val MIN_CA_BUNDLE_SIZE = RuntimeConfig.MIN_CA_BUNDLE_SIZE
    const val NOTIFICATION_CHANNEL_ID = RuntimeConfig.NOTIFICATION_CHANNEL_ID
    const val NOTIFICATION_CHANNEL_NAME = RuntimeConfig.NOTIFICATION_CHANNEL_NAME
    const val NOTIFICATION_ID = RuntimeConfig.NOTIFICATION_ID
    internal val CORE_PACKAGES: List<String> get() = RuntimeConfig.CORE_PACKAGES
    internal val VERSION_OUTPUT_PATTERN = Regex("(?s).*\\d+\\.\\d+.*")

    /* ------------------------------------------------------------------ shared state (delegated) */

    internal var sInstaller: OpenCodeInstaller?
        get() = InstallStateStore.installer
        set(value) { InstallStateStore.installer = value }
    internal var sMaintenanceRunning: Boolean
        get() = InstallStateStore.maintenanceRunning
        set(value) { InstallStateStore.maintenanceRunning = value }
    internal var sUpdatePending: Boolean
        get() = InstallStateStore.updatePending
        set(value) { InstallStateStore.updatePending = value }
    internal val sLock: Any get() = InstallStateStore.lock
    internal val sListeners get() = InstallStateStore.listeners
    internal val sInstallWaiters get() = InstallStateStore.installWaiters
    internal var sState: OpenCodeInstallState
        get() = InstallStateStore.state
        set(value) { InstallStateStore.state = value }
    internal var appContext: Context?
        get() = InstallStateStore.appContext
        set(value) { InstallStateStore.appContext = value }
    internal val sMainHandler get() = InstallStateStore.mainHandler

    /* ------------------------------------------------------------------ install API */

    @JvmOverloads
    fun setupIfNeeded(context: Context?, onReady: (() -> Unit)? = null) =
        InstallCoordinator.setupIfNeeded(context, onReady)

    fun requestUpdate(context: Context?) = InstallCoordinator.requestUpdate(context)
    fun checkRuntime(context: Context?) = InstallCoordinator.checkRuntime(context)
    fun restoreState() = InstallCoordinator.restoreState()

    fun getInstallState(): OpenCodeInstallState = InstallStateStore.snapshot()
    fun refreshResolvConf(context: Context?) = OpenCodeEnvironment.refreshResolvConf(context)
    fun getServerPassword(context: Context?): String = InstallCoordinator.getServerPassword(context)
    fun isInstallRunning(): Boolean = InstallStateStore.isInstallRunning()
    fun addInstallListener(listener: InstallListener?) = InstallStateStore.addListener(listener)
    fun removeInstallListener(listener: InstallListener?) = InstallStateStore.removeListener(listener)

    fun runtimeProblems(): List<String> = InstallCoordinator.runtimeProblems()
    fun isRuntimeComplete(): Boolean = InstallCoordinator.isRuntimeComplete()
    fun getInstalledVersion(): String = OpenCodeFiles.readTrimmed(File(READY_MARKER_PATH))
    fun isPrefixReady(): Boolean = InstallCoordinator.isPrefixReady()

    /* ------------------------------------------------------------------ environment / runtime */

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

    fun getOpenCodeArch(): String? = OpenCodeRelease.arch()

    /* ------------------------------------------------------------------ native helpers */

    fun nativeLibraryDir(context: Context? = InstallStateStore.appContext): String? = NativeRuntime.nativeLibraryDir(context)
    fun execShim(context: Context? = InstallStateStore.appContext): String? = NativeRuntime.execShim(context)
    fun nativeGlibcLoader(context: Context? = InstallStateStore.appContext): String? = NativeRuntime.nativeGlibcLoader(context)
    fun nativeGopatch(context: Context? = InstallStateStore.appContext): String? = NativeRuntime.nativeGopatch(context)
    fun nativeOcRun(context: Context? = InstallStateStore.appContext): String? = NativeRuntime.nativeOcRun(context)
    fun nativePty(context: Context? = InstallStateStore.appContext): String? = NativeRuntime.nativePty(context)
    fun nativeRipgrep(context: Context? = InstallStateStore.appContext): String? = NativeRuntime.nativeRipgrep(context)
    fun wrapExecutable(command: Array<String>): Array<String> = NativeRuntime.wrapExecutable(command)
    fun findGlibcLoader(): String? = GlibcRuntime.findLoader()
    fun installNativeTools(context: Context? = InstallStateStore.appContext): Boolean = NativeRuntime.installNativeTools(context)
    fun terminalRuntimePath(context: Context? = InstallStateStore.appContext): String? = NativeRuntime.terminalRuntimePath(context)
    fun ensureTerminalRuntime(context: Context? = InstallStateStore.appContext): String? = NativeRuntime.ensureTerminalRuntime(context)
    internal fun ensureRipgrepRuntime(context: Context? = InstallStateStore.appContext) = NativeRuntime.ensureRipgrepRuntime(context)
    internal fun apkStamp(context: Context?): String = NativeRuntime.apkStamp(context)
    fun ensureGlibcRelocated(): Boolean = GlibcRuntime.ensureRelocated()
    internal fun patchFileStrings(file: File?, vararg replacements: String): Int =
        GlibcRuntime.patchFileStrings(file, *replacements)
    fun resolveLink(link: File): File = GlibcRuntime.resolveLink(link)
    fun isExecutable(file: File?): Boolean = GlibcRuntime.isExecutable(file)

    /* ------------------------------------------------------------------ legacy/internal helpers */

    internal fun runOnUiThread(context: Context?, runnable: (() -> Unit)?) =
        InstallStateStore.runOnUiThread(context, runnable)
    internal fun publishState() = InstallStateStore.publishState()
    internal fun copyOf(state: OpenCodeInstallState): OpenCodeInstallState = InstallStateStore.copyOf(state)

    internal fun writeTextFile(file: File, content: String) = OpenCodeFiles.writeText(file, content)
    internal fun writeTextFileQuietly(file: File, content: String) = OpenCodeFiles.writeTextQuietly(file, content)
    internal fun writeTextFileIfChanged(file: File, content: String) = OpenCodeFiles.writeTextIfChanged(file, content)
    internal fun readTextFile(file: File): String? = OpenCodeFiles.readText(file)
    internal fun readTextFileQuietly(file: File): String = OpenCodeFiles.readTextQuietly(file)
    internal fun readTrimmed(file: File): String = OpenCodeFiles.readTrimmed(file)
    internal fun copyFile(source: File, target: File): Boolean = OpenCodeFiles.copy(source, target)
    internal fun deleteQuietly(file: File?) = OpenCodeFiles.deleteQuietly(file)

    internal fun formatTransferDetail(done: Long, total: Long, rate: Double, etaSeconds: Long): String = buildString {
        append("OpenCode: ").append(formatSize(done))
        if (total > 0) append(" / ").append(formatSize(total))
        if (rate > 0.01) append(" - ").append(String.format(java.util.Locale.US, "%.2f MB/s", rate))
        if (etaSeconds > 0) append(" - ").append(formatEta(etaSeconds)).append(" left")
    }

    private fun formatEta(seconds: Long): String {
        if (seconds <= 0) return "?"
        val minutes = seconds / 60
        val rest = seconds % 60
        return if (minutes <= 0) "${rest}s" else "${minutes}m${rest}s"
    }

    private fun formatSize(bytes: Long): String =
        if (bytes <= 0) "0 B" else String.format(java.util.Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))

    internal fun tail(text: String?, count: Int): String {
        if (text == null) return ""
        val split = text.split("\n")
        val from = maxOf(0, split.size - count)
        return split.subList(from, split.size).joinToString("\n", postfix = "\n")
    }
}
