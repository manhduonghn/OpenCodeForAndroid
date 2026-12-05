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
 * The install, update, repair and verification workflow of the runtime.
 *
 * It used to be a nested class of [OpenCodeBootstrap]. The bootstrap still owns the public
 * entry points and the shared install state, so the small aliases below keep the moved code
 * reading the same constants and helpers without making the facade responsible for the 1,300
 * lines of workflow itself.
 */
private const val BRIDGE_MARKER_PATH = RuntimePaths.BRIDGE_MARKER_PATH
private const val BRIDGE_PATH = RuntimePaths.BRIDGE_PATH
private const val BRIDGE_VERSION = RuntimeConfig.BRIDGE_VERSION
private const val ETC_ALIAS_DIR = RuntimePaths.ETC_ALIAS_DIR
private const val GLIBC_LIBRARY_PATH = RuntimePaths.GLIBC_LIBRARY_PATH
private const val GLIBC_LIB_DIR = RuntimePaths.GLIBC_LIB_DIR
private const val HOME = RuntimePaths.HOME
private const val HOME_TERMUX = RuntimePaths.HOME_TERMUX
private const val HTTP_CONNECT_TIMEOUT_MS = RuntimeConfig.HTTP_CONNECT_TIMEOUT_MS
private const val HTTP_READ_TIMEOUT_MS = RuntimeConfig.HTTP_READ_TIMEOUT_MS
private const val INSTALL_DIR = RuntimePaths.INSTALL_DIR
private const val LAUNCHER_MARKER_PATH = RuntimePaths.LAUNCHER_MARKER_PATH
private const val LAUNCHER_PATH = RuntimePaths.LAUNCHER_PATH
private const val LAUNCHER_VERSION = RuntimeConfig.LAUNCHER_VERSION
private const val LEGACY_SETUP_SCRIPT_PATH = RuntimePaths.LEGACY_SETUP_SCRIPT_PATH
private const val LINK_DIR = RuntimePaths.LINK_DIR
private const val LINK_PATH = RuntimePaths.LINK_PATH
private const val LOG_TAG = RuntimeConfig.LOG_TAG
private const val MAINTENANCE_STAMP_PATH = RuntimePaths.MAINTENANCE_STAMP_PATH
private const val MAINTENANCE_VERSION = RuntimeConfig.MAINTENANCE_VERSION
private const val MAX_DETAIL_CHARS = RuntimeConfig.MAX_DETAIL_CHARS
private const val MAX_OUTPUT_CHARS = RuntimeConfig.MAX_OUTPUT_CHARS
private const val NOTIFICATION_CHANNEL_ID = RuntimeConfig.NOTIFICATION_CHANNEL_ID
private const val NOTIFICATION_CHANNEL_NAME = RuntimeConfig.NOTIFICATION_CHANNEL_NAME
private const val NOTIFICATION_ID = RuntimeConfig.NOTIFICATION_ID
private const val OPENCODE_BIN_PATH = RuntimePaths.OPENCODE_BIN_PATH
private const val PATHMAP_PATH = RuntimePaths.PATHMAP_PATH
private const val PKG_PATH = RuntimePaths.PKG_PATH
private const val PREFIX = RuntimePaths.PREFIX
private const val PREFIX_TERMUX = RuntimePaths.PREFIX_TERMUX
private const val PROCESS_POLL_INTERVAL_MS = RuntimeConfig.PROCESS_POLL_INTERVAL_MS
private const val READY_MARKER_PATH = RuntimePaths.READY_MARKER_PATH
private const val SERVER_PASSWORD_PATH = RuntimePaths.SERVER_PASSWORD_PATH
private const val TMP_DIR = RuntimePaths.TMP_DIR
private const val VERIFY_TIMEOUT_MS = RuntimeConfig.VERIFY_TIMEOUT_MS

private val CORE_PACKAGES = RuntimeConfig.CORE_PACKAGES
private val VERSION_OUTPUT_PATTERN = Regex("(?s).*\\d+\\.\\d+.*")

private val sLock: Any get() = InstallStateStore.lock
private val sState: OpenCodeInstallState get() = InstallStateStore.state
private val sInstallWaiters: ArrayList<() -> Unit> get() = InstallStateStore.installWaiters
private var sInstaller: OpenCodeInstaller?
    get() = InstallStateStore.installer
    set(value) {
        InstallStateStore.installer = value
    }

private fun commandInputs(context: Context?): RuntimeInputs = OpenCodeEnvironment.commandInputs(context)
private fun ensurePackageEnvironment(context: Context?) = OpenCodeEnvironment.ensurePackageEnvironment(context)
private fun ensureRipgrepRuntime(context: Context?) = NativeRuntime.ensureRipgrepRuntime(context)
private fun ensureTerminalRuntime(context: Context? = InstallStateStore.appContext): String? =
    NativeRuntime.ensureTerminalRuntime(context)
private fun nativeGlibcLoader(context: Context?): String? = NativeRuntime.nativeGlibcLoader(context)
private fun formatTransferDetail(done: Long, total: Long, rate: Double, etaSeconds: Long): String {
    val mb = 1024.0 * 1024.0
    fun size(bytes: Long): String =
        if (bytes <= 0) "0 B" else String.format(java.util.Locale.US, "%.1f MB", bytes / mb)
    return buildString {
        append("OpenCode: ").append(size(done))
        if (total > 0) append(" / ").append(size(total))
        if (rate > 0.01) {
            append(" - ").append(String.format(java.util.Locale.US, "%.2f MB/s", rate))
        }
        if (etaSeconds > 0) {
            val minutes = etaSeconds / 60
            val seconds = etaSeconds % 60
            append(" - ")
                .append(if (minutes <= 0) "${seconds}s" else "${minutes}m${seconds}s")
                .append(" left")
        }
    }
}
private fun publishState() = InstallStateStore.publishState()
private fun runOnUiThread(context: Context?, runnable: (() -> Unit)?) =
    InstallStateStore.runOnUiThread(context, runnable)
private fun tail(text: String?, count: Int): String { if (text == null) return ""; val split = text.split("\n"); val from = maxOf(0, split.size - count); return split.subList(from, split.size).joinToString("\n", postfix = "\n") }
private fun readTrimmed(file: File): String = OpenCodeFiles.readTrimmed(file)
private fun writeTextFile(file: File, content: String) = OpenCodeFiles.writeText(file, content)
private fun writeTextFileQuietly(file: File, content: String) =
    OpenCodeFiles.writeTextQuietly(file, content)
private fun writeTextFileIfChanged(file: File, content: String) =
    OpenCodeFiles.writeTextIfChanged(file, content)
private fun readTextFile(file: File): String? = OpenCodeFiles.readText(file)
private fun readTextFileQuietly(file: File): String = OpenCodeFiles.readTextQuietly(file)
private fun copyFile(source: File, target: File): Boolean = OpenCodeFiles.copy(source, target)
private fun deleteQuietly(file: File?) = OpenCodeFiles.deleteQuietly(file)
private fun patchFileStrings(file: File?, vararg replacements: String): Int =
    GlibcRuntime.patchFileStrings(file, *replacements)
private fun getServerPassword(context: Context?): String = InstallCoordinator.getServerPassword(context)
private fun getInstalledVersion(): String = OpenCodeFiles.readTrimmed(File(RuntimePaths.READY_MARKER_PATH))
private fun getOpenCodeArch(): String? = OpenCodeRelease.arch()
private fun refreshResolvConf(context: Context?) = OpenCodeEnvironment.refreshResolvConf(context)
private fun runtimeProblems(): List<String> = InstallCoordinator.runtimeProblems()
private fun findGlibcLoader(): String? = GlibcRuntime.findLoader()
private fun isExecutable(file: File?): Boolean = GlibcRuntime.isExecutable(file)
private fun resolveLink(link: File): File = GlibcRuntime.resolveLink(link)

/** Called for every line of the output of a process. */
private fun interface LineListener {
    fun onLine(line: String)
}

/** Called while a file is downloaded. */
private fun interface DownloadListener {
    fun onDownloadProgress(bytesDone: Long, bytesTotal: Long, detail: String)
}

/** The result of a child process. */
private class CmdResult(val exitCode: Int, output: String?, val error: String?) {
    val output: String = output ?: ""
}

/** Thrown when the installation cannot continue. */
private class InstallException(message: String) : Exception(message)

internal class OpenCodeInstaller(context: Context?, private val forceUpdate: Boolean) {

    private val context: Context? = context?.applicationContext
    // The paths and OS hints are the same contract values the terminal and the server use.
    // bootstrapEnvironment() intentionally omits LD_LIBRARY_PATH/LD_PRELOAD: the verification
    // process is started through an explicit glibc loader, and a bionic child must not pick up
    // a prefix library path that would shadow Android's own libraries.
    private val env: MutableMap<String, String> =
        RuntimeEnv.build(commandInputs(context)).bootstrapEnvironment().toMutableMap().apply {
            put("TERMUX_PKG_NO_MIRROR_SELECT", "1")
        }
    private var lastOutput = ""
    var logOnly = false

    fun start() {
        Thread({ run() }, "opencode-setup").start()
    }

    private fun run() {
        var success = false
        var errorMessage: String? = null
        var failure: Throwable? = null
        try {
            if (forceUpdate) {
                setStage(OpenCodeInstallState.STAGE_PREPARE, "Updating OpenCode...")
                doInstall()
            } else if (runtimeProblems().isNotEmpty()) {
                setStage(OpenCodeInstallState.STAGE_PREPARE, "Preparing the OpenCode runtime...")
                doInstall()
            } else {
                setStage(OpenCodeInstallState.STAGE_PREPARE, "Checking the OpenCode runtime...")
                doMaintenance()
            }
            success = true
        } catch (e: InstallException) {
            failure = e
            errorMessage = e.message
        } catch (e: Exception) {
            Log.e(LOG_TAG, "The OpenCode installation failed", e)
            failure = e
            errorMessage = "The OpenCode installation failed: $e"
        }

        if (success) {
            setStageDone()
            notifyFinished("OpenCode is ready", "Version ${getInstalledVersion()} is installed.")
        } else {
            handleFailure(errorMessage ?: "Unknown error", failure)
        }

        releaseWaiters()
    }

    /* -------------------------------------------------------------- install pipeline */

    private fun doInstall() {
        ensureRuntimeDirectories()

        setStage(OpenCodeInstallState.STAGE_APT_INSTALL, "Installing the Linux toolchain...")
        installPackages(CORE_PACKAGES, "Could not install the Linux toolchain")

        // The prefix may have been wiped above, recreate the writable directories and the
        // resolver configuration of the toolchain.
        ensureRuntimeDirectories()
        ensureResolvConf()

        // The OpenCode binary and its helpers run through the glibc loader of the prefix with
        // path translation (liboc-pathmap), so they do not need a patched PT_INTERP or RUNPATH.

        // The login shell of the terminal and the glibc runtime both contain the com.termux
        // prefix in their read-only data. Move it to the sandbox root, which has the same
        // length, so no offset of any ELF moves.
        GlibcRuntime.ensurePathAliases()
        patchLoginShellPaths()

        val loader = findGlibcLoader()
            ?: throw InstallException(
                "The glibc loader (ld-linux-*.so.*) was not found in $GLIBC_LIB_DIR." +
                    " Install the 'glibc-runner' package and try again.",
            )

        // Relocate the glibc runtime up front so the loader and libc read paths of this
        // sandbox; the OpenCode binary is verified through that loader below.
        GlibcRuntime.relocate(loader)

        val arch = getOpenCodeArch()
            ?: throw InstallException(
                "The CPU architecture \"${Build.SUPPORTED_ABIS[0]}\" has no official OpenCode build.",
            )

        val version = fetchLatestVersion()

        setStage(OpenCodeInstallState.STAGE_DOWNLOAD, "Downloading OpenCode $version...")
        val tarball = downloadTarball(arch, version)
        try {
            setStage(OpenCodeInstallState.STAGE_EXTRACT, "Extracting the OpenCode package...")
            val binary = extractBinary(tarball)
            val installed = installBinary(binary, version, loader)
            if (installed == null) {
                // The new build does not run, keep the old one if there is one.
                if (!resolveLink(File(LINK_PATH)).isFile) {
                    throw InstallException("The downloaded OpenCode build does not run on this device.")
                }
                status("WARNING: the downloaded build does not run on this device, keeping the installed one.")
            } else {
                linkTo(installed)
                try {
                    writeTextFile(File(READY_MARKER_PATH), version)
                } catch (e: IOException) {
                    throw InstallException("Could not write the installation markers: ${e.message}")
                }
            }
            // The web terminal helper comes from this APK, so it stays independent of the
            // version of the CLI that is installed here.
            if (ensureTerminalRuntime() == null) {
                status("WARNING: the terminal helper could not be prepared, the terminal may not start.")
            }
            ensureRipgrepRuntime(context)
            installEntrypoints()
        } finally {
            deleteQuietly(tarball)
        }

        // The old installer script must not stay around, it would fight with the app.
        deleteQuietly(File(LEGACY_SETUP_SCRIPT_PATH))
    }

    fun doMaintenance() {
        deleteQuietly(File(LEGACY_SETUP_SCRIPT_PATH))
        val started = SystemClock.uptimeMillis()
        val current = isMaintenanceCurrent()
        if (current) {
            doQuickMaintenance()
        } else {
            doDeepMaintenance()
        }
        // Write the stamp at the end: a full pass changes files in bin/ and etc/, so only the
        // state after the pass describes a repaired prefix. Writing it only when it changed
        // keeps the lock file untouched when a quick pass repairs nothing.
        writeTextFileIfChanged(File(MAINTENANCE_STAMP_PATH), maintenanceStamp() + "\n")
        Log.i(
            LOG_TAG,
            "Maintenance finished in ${SystemClock.uptimeMillis() - started} ms " +
                "(${if (current) "quick" else "full"} pass).",
        )
    }

    /**
     * The parts that have to run on every start even when the prefix did not change. They are
     * cheap (they read small markers instead of scanning the package trees) and keep an entry
     * point, the resolver or the terminal helper working after a crash.
     */
    private fun doQuickMaintenance() {
        GlibcRuntime.ensurePathAliases()
        ensureTerminalRuntime()
        ensureRipgrepRuntime(context)
        // The env script is rewritten when its content changed, so a fix in it reaches an
        // install that predates it without reinstalling a package first (the `pkg` wrapper).
        ensurePackageEnvironment(context)
        refreshResolvConf(context)
        installEntrypoints()
    }

    /**
     * Full self-heal of a prefix that changed: a package was installed, updated or removed,
     * the app was updated, or a file vanished. Only this pass scans the package trees and
     * rewrites binaries that a package update may have replaced with the Termux paths.
     */
    private fun doDeepMaintenance() {
        // Repair a prefix that was installed by an older build: dangling Termux symlinks,
        // dead Termux shebangs and the git ELF shell path. Then reinstall packages whose
        // marker entry exists but whose files are gone (an interrupted extraction).
        try {
            val repaired = OpenCodePackages.repair(File(PREFIX))
            if (repaired != null) Log.i(LOG_TAG, "Repaired the package environment: $repaired")
            val broken = OpenCodePackages.brokenPackages(File(PREFIX))
            val recorded = OpenCodePackages.installed(File(PREFIX))
            // A prefix installed by an older build predates coreutils: install it, the
            // `#!/…/bin/env node` launchers of npm need bin/env. The same check makes an
            // older prefix gain the OpenSSL libraries that are part of the toolchain now.
            val missingCore = CORE_PACKAGES.any { it !in recorded }
            if (broken.isNotEmpty() || missingCore) {
                val repair = (CORE_PACKAGES + broken).distinct()
                Log.i(LOG_TAG, "Reinstalling broken packages: $repair")
                installPackages(repair, "Could not repair the Linux toolchain")
            }
        } catch (e: Exception) {
            // Offline is not a reason to fail the maintenance of an otherwise ready runtime.
            Log.w(LOG_TAG, "Could not repair the package environment", e)
        }
        // Repair the parts that a reinstall of a package or an OpenCode update may have
        // replaced: the aliases, the relocated runtime, the login profile and the marker.
        GlibcRuntime.ensurePathAliases()
        val loader = findGlibcLoader()
        // The whole glibc runtime is relocated, not only the loader: libc.so.6 otherwise looks
        // for resolv.conf in the unreadable prefix of the Termux app and every host name
        // lookup of the server fails with "getaddrinfo".
        if (loader != null) GlibcRuntime.relocate(loader)
        ensureTerminalRuntime()
        // The package repair above installs ripgrep on an existing prefix; seed the cache
        // entry that OpenCode reads right after it, before the server is started.
        ensureRipgrepRuntime(context)
        ensurePackageEnvironment(context)
        refreshResolvConf(context)
        patchLoginShellPaths()
        installEntrypoints()
    }

    /**
     * True when the last full pass describes the current prefix. The package marker and the
     * directory times catch an install, an update, an interrupted extraction or a removed
     * file; the APK stamp catches an app update.
     */
    private fun isMaintenanceCurrent(): Boolean {
        if (readTrimmed(File(MAINTENANCE_STAMP_PATH)) != maintenanceStamp()) return false
        // The directory time does not change when only the content of a file changes, so
        // prove the packages with a few stats before skipping the repair scan.
        return !packagesNeedRepair()
    }

    private fun packagesNeedRepair(): Boolean {
        val prefix = File(PREFIX)
        if (OpenCodePackages.brokenPackages(prefix).isNotEmpty()) return true
        val recorded = OpenCodePackages.installed(prefix)
        return CORE_PACKAGES.any { it !in recorded }
    }

    /** Fingerprint of the prefix and the app build that the last full pass repaired. */
    private fun maintenanceStamp(): String {
        val packages = File(PREFIX, ".packages-installed")
        return buildString {
            append(MAINTENANCE_VERSION).append('|')
            append(BuildConfig.VERSION_CODE).append('|')
            append(apkStamp()).append('|')
            append(packages.length()).append(':').append(packages.lastModified()).append('|')
            // An install, update or removal changes the time of these directories.
            append(File(PREFIX, "bin").lastModified()).append('|')
            append(File(PREFIX, "lib").lastModified()).append('|')
            append(File(GLIBC_LIB_DIR).lastModified())
        }
    }

    private fun installPackages(packages: List<String>, errorPrefix: String) {
        try {
            OpenCodePackages.install(
                File(PREFIX),
                packages,
                object : OpenCodePackages.Progress {
                    override fun onStatus(message: String) = status(message)
                    override fun onPercent(percent: Int, detail: String) = setProgress(percent, detail)
                },
            )
        } catch (e: Exception) {
            Log.e(LOG_TAG, errorPrefix, e)
            throw InstallException("$errorPrefix: ${e.message}")
        }
    }

    /* -------------------------------------------------------------- download */

    private fun fetchLatestVersion(): String =
        OpenCodeRelease.latestVersion()
            ?: throw InstallException("Could not determine the OpenCode version (check the network).")

    private fun downloadTarball(arch: String, version: String): File {
        val tmpDir = File(TMP_DIR)
        if (!tmpDir.isDirectory && !tmpDir.mkdirs()) {
            throw InstallException("Could not create the temporary directory $TMP_DIR")
        }

        val release = OpenCodeRelease.resolve(arch)
        var primaryError: String? = null
        if (release != null) {
            val target = File(tmpDir, "cli-linux-$arch-${release.version}.tgz")
            setStage(
                OpenCodeInstallState.STAGE_DOWNLOAD,
                "Downloading OpenCode ${release.version}...",
            )
            try {
                downloadTarballTo(release.tarball, target, release.integrity)
                return target
            } catch (e: IOException) {
                primaryError = e.message
                Log.w(LOG_TAG, "Download of ${release.tarball} failed: ${e.message}")
                // The fallback below would build exactly the same URL again, which means a
                // second (and very likely equally broken) transfer. Only the other package
                // name is worth trying. The partial file is kept, the next run resumes it.
            }
        }

        // Last resort: build the URLs from the version of the update API.
        val fileName = "cli-linux-$arch-$version.tgz"
        var lastError: IOException? = null
        for (prefix in OpenCodeRelease.PACKAGE_PREFIXES) {
            // Never download the same file twice: the metadata already pointed at this
            // package and it failed (eg. wrong checksum or an interrupted transfer).
            if (release != null && release.name == prefix + arch) continue

            val url = "${OpenCodeRelease.NPM_REGISTRY_URL}/$prefix$arch/-/$fileName"
            // One file per package, so a partial file of one mirror can never be resumed
            // with the content of another one.
            val target = File(tmpDir, prefix.replace(Regex("[^A-Za-z0-9_.-]"), "_") + fileName)
            try {
                setStage(OpenCodeInstallState.STAGE_DOWNLOAD, "Downloading OpenCode $version...")
                downloadTarballTo(url, target, null)
                return target
            } catch (e: IOException) {
                lastError = e
                Log.w(LOG_TAG, "Download of $url failed: ${e.message}")
                deleteQuietly(target)
            }
        }

        val reason = lastError?.message ?: primaryError ?: "unknown error"
        throw InstallException("Could not download the OpenCode package: $reason")
    }

    /**
     * Download the tarball of OpenCode. A file that was downloaded before is continued where
     * it stopped, so that the progress is kept when the app is closed in the middle of the
     * download.
     */
    private fun downloadTarballTo(url: String, target: File, expectedIntegrity: String?) {
        // An empty value means that the registry did not publish a checksum.
        val integrity = expectedIntegrity?.trim()?.takeIf { it.isNotEmpty() }
        // The file may have been downloaded completely before the app was closed.
        if (integrity != null && target.isFile && verifyIntegrity(target, integrity)) return

        try {
            downloadFile(url, target, true, ::reportDownloadProgress)
        } catch (e: IOException) {
            // The partial file may be useless, download it again from the beginning.
            Log.w(LOG_TAG, "Could not continue the download of $url: ${e.message}")
            deleteQuietly(target)
            downloadFile(url, target, false, ::reportDownloadProgress)
        }

        if (integrity != null && !verifyIntegrity(target, integrity)) {
            deleteQuietly(target)
            downloadFile(url, target, false, ::reportDownloadProgress)
            if (!verifyIntegrity(target, integrity)) {
                throw IOException(
                    "The checksum of the downloaded file does not match the one of the npm registry.",
                )
            }
        }
    }

    /**
     * Verify a downloaded file against the Subresource Integrity value of the npm registry.
     *
     * npm stores the digest as `sha512-<base64>` (sometimes several space separated values).
     * The algorithm prefix must be removed before the comparison, otherwise the digest never
     * matches, the file is thrown away and the whole archive is downloaded again.
     */
    private fun verifyIntegrity(file: File, integrity: String): Boolean {
        for (entry in integrity.trim().split(Regex("\\s+"))) {
            val dash = entry.indexOf('-')
            if (dash <= 0) continue
            val expectedBase64 = entry.substring(dash + 1)
            val javaName = when (entry.substring(0, dash).lowercase(Locale.US)) {
                "sha512" -> "SHA-512"
                "sha384" -> "SHA-384"
                "sha256" -> "SHA-256"
                "sha1" -> "SHA-1"
                else -> continue
            }
            try {
                val digest = MessageDigest.getInstance(javaName)
                val buffer = ByteArray(64 * 1024)
                FileInputStream(file).use { input ->
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        digest.update(buffer, 0, read)
                    }
                }
                val actual = Base64.encodeToString(digest.digest(), Base64.NO_WRAP)
                if (actual == expectedBase64) return true
            } catch (e: Exception) {
                Log.e(LOG_TAG, "Could not verify the checksum of $file", e)
                return false
            }
        }
        return false
    }

    /** Download a file, resume a partial one and report the progress. */
    private fun downloadFile(
        url: String,
        target: File,
        resume: Boolean,
        listener: DownloadListener?,
    ): Long {
        var alreadyHave = if (resume && target.isFile) target.length() else 0L

        val connection = openConnection(url, alreadyHave)
        try {
            connection.connect()
            val contentLength = connection.contentLength.toLong()
            val total: Long
            val append: Boolean

            if (connection.responseCode == HttpURLConnection.HTTP_PARTIAL) {
                append = true
                total = alreadyHave + if (contentLength > 0) contentLength else 0L
            } else {
                // The server ignored the range request, the file is downloaded again.
                append = false
                alreadyHave = 0
                total = contentLength
            }

            val startedAt = SystemClock.uptimeMillis()
            var lastReportAt = startedAt
            var lastPercent = -1
            var read = alreadyHave

            connection.inputStream.use { input ->
                FileOutputStream(target, append).use { out ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        out.write(buffer, 0, count)
                        read += count

                        val percent = if (total > 0) (read * 100 / total).toInt() else 0
                        val now = SystemClock.uptimeMillis()
                        val step = percent >= lastPercent + 2 || percent == 100
                        if (percent != lastPercent && (step || now - lastReportAt >= 3000)) {
                            lastPercent = percent
                            lastReportAt = now
                            val elapsedMs = maxOf(1L, now - startedAt)
                            val rate = read / 1024.0 / 1024.0 / (elapsedMs / 1000.0)
                            val eta =
                                if (rate > 0.01) ((total - read) / (rate * 1024 * 1024)).toLong() else 0L
                            listener?.onDownloadProgress(
                                read,
                                total,
                                formatTransferDetail(read, total, rate, eta),
                            )
                        }
                    }
                    out.flush()
                }
            }

            return read - alreadyHave
        } finally {
            connection.disconnect()
        }
    }

    /** Forward the progress of the download to the state of the installation. */
    private fun reportDownloadProgress(bytesDone: Long, bytesTotal: Long, detail: String) {
        setBytes(bytesDone, bytesTotal, detail)
    }

    /**
     * Open a connection and follow redirects by hand: HttpURLConnection drops the Range header
     * on a redirect, which would restart a resumed download from the beginning.
     */
    private fun openConnection(url: String, rangeStart: Long = 0): HttpURLConnection {
        var current = url
        for (hop in 0 until 6) {
            val connection = URL(current).openConnection() as HttpURLConnection
            connection.instanceFollowRedirects = false
            connection.connectTimeout = HTTP_CONNECT_TIMEOUT_MS.toInt()
            connection.readTimeout = HTTP_READ_TIMEOUT_MS.toInt()
            connection.setRequestProperty("User-Agent", OpenCodeRelease.USER_AGENT)
            connection.setRequestProperty("Accept", "*/*")
            if (rangeStart > 0) connection.setRequestProperty("Range", "bytes=$rangeStart-")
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

    /* -------------------------------------------------------------- extraction & patching */

    private fun extractBinary(tarball: File): File {
        val tmpDir = File(TMP_DIR)
        val target = File(tmpDir, "package/bin/opencode")

        status("Extracting the OpenCode package...")
        deleteQuietly(File(tmpDir, "package"))

        val parent = target.parentFile
        if (parent != null && !parent.isDirectory && !parent.mkdirs()) {
            throw InstallException("Could not create the directory $parent")
        }

        // The package is a plain gzipped tar archive, so it is unpacked here. This avoids
        // depending on the Termux 'tar' package and its own dependencies at this early stage.
        var found = false
        try {
            BufferedInputStream(FileInputStream(tarball)).use { raw ->
                GzipCompressorInputStream(raw).use { gzip ->
                    TarArchiveInputStream(gzip).use { tar ->
                        while (true) {
                            val entry = tar.nextEntry ?: break
                            var name = entry.name
                            if (name.startsWith("./")) name = name.substring(2)
                            if (!name.endsWith("bin/opencode")) continue
                            if (entry.isDirectory || entry.isSymbolicLink || entry.isLink) {
                                throw InstallException(
                                    "The OpenCode package does not contain a regular binary.",
                                )
                            }
                            FileOutputStream(target).use { out ->
                                val buffer = ByteArray(64 * 1024)
                                while (true) {
                                    val read = tar.read(buffer)
                                    if (read < 0) break
                                    out.write(buffer, 0, read)
                                }
                                out.flush()
                            }
                            found = true
                            break
                        }
                    }
                }
            }
        } catch (e: InstallException) {
            deleteQuietly(target)
            throw e
        } catch (e: IOException) {
            deleteQuietly(target)
            throw InstallException("Extracting the tarball failed: ${e.message}")
        }

        if (!found || !target.isFile || target.length() == 0L) {
            deleteQuietly(target)
            throw InstallException("The downloaded package does not contain the expected binary.")
        }
        return target
    }

    /**
     * Install the downloaded OpenCode binary and verify that it runs in this environment.
     *
     * The binary is always started through the glibc loader of the prefix with
     * liboc-pathmap.so preloaded (when available), so it does not need its PT_INTERP patched
     * and an update or downgrade never depends on per-binary surgery.
     *
     * @return the installed binary, or null when the downloaded build does not run but an
     *     older version is already installed.
     */
    private fun installBinary(binary: File, version: String, loader: String): File? {
        val installDir = File(INSTALL_DIR)
        if (!installDir.isDirectory && !installDir.mkdirs()) {
            throw InstallException("Could not create the directory $INSTALL_DIR")
        }

        val target = File(installDir, "opencode-v$version")
        val staged = File(installDir, ".opencode-v$version.new")
        deleteQuietly(staged)

        // Move the file to the staging area of the same file system so that it can be replaced
        // atomically later on.
        if (!binary.renameTo(staged)) {
            if (!copyFile(binary, staged)) {
                deleteQuietly(staged)
                throw InstallException("Could not stage the OpenCode binary.")
            }
            deleteQuietly(binary)
        }

        try {
            Os.chmod(staged.absolutePath, OpenCodeFiles.MODE_755)
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Could not make the OpenCode binary executable", e)
        }

        setStage(OpenCodeInstallState.STAGE_PATCH, "Preparing the OpenCode runtime...")
        // The loader and libc are used at run time, so they must read the paths of this
        // sandbox (resolver, etc.). Aliases make the relocated strings resolvable.
        GlibcRuntime.ensurePathAliases()
        GlibcRuntime.relocate(loader)
        // Make sure the path-map helper is available for the verification and for runtime.
        installNativeTools()

        setStage(OpenCodeInstallState.STAGE_VERIFY, "Verifying the OpenCode binary...")
        val verify = runOpenCodeBinary(listOf(staged.absolutePath, "--version"), VERIFY_TIMEOUT_MS)
        if (!looksLikeAVersion(verify)) {
            deleteQuietly(staged)
            if (target.isFile || resolveLink(File(LINK_PATH)).isFile) {
                status("WARNING: the downloaded build does not run, keeping the installed one.")
                Log.w(LOG_TAG, "New OpenCode build failed verification: ${tail(verify.output, 400)}")
                return null
            }
            throw InstallException(
                "The downloaded OpenCode build does not run on this device: " +
                    tail(verify.output, 400),
            )
        }

        // Atomic replace of the installed binary.
        deleteQuietly(target)
        if (!staged.renameTo(target)) {
            if (!copyFile(staged, target)) {
                deleteQuietly(staged)
                throw InstallException("Could not install the OpenCode binary.")
            }
            deleteQuietly(staged)
        }

        try {
            Os.chmod(target.absolutePath, OpenCodeFiles.MODE_755)
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Could not make the OpenCode binary executable", e)
        }

        // Every build is ~130 MB, keep only the one that is linked.
        pruneOldBuilds(target)

        return target
    }

    /**
     * Run an OpenCode binary through the glibc loader with the path-map preload, the same way
     * the fixed launcher does. This keeps the binary usable without patching its PT_INTERP.
     */
    private fun runOpenCodeBinary(cmd: List<String>, timeoutMs: Long): CmdResult {
        if (cmd.isEmpty()) return CmdResult(-1, "", "empty command")
        val loader = nativeGlibcLoader(context) ?: findGlibcLoader()
            ?: return CmdResult(-1, "", "glibc loader is missing")
        val binary = cmd[0]
        val args = ArrayList<String>()
        args.add(loader)
        val pathmap = File(PATHMAP_PATH)
        if (pathmap.isFile) {
            args.add("--preload")
            args.add(pathmap.absolutePath)
        }
        args.add("--library-path")
        args.add(GLIBC_LIBRARY_PATH)
        args.addAll(cmd)

        // The loader must not pick up bionic libraries. OC_REAL_EXE is only meaningful with
        // the pathmap preload: without it nothing translates /proc/self/exe and the value
        // would leak into children as a lie.
        val prevLib = env.remove("LD_LIBRARY_PATH")
        val prevPreload = env.remove("LD_PRELOAD")
        val hadPathmap = pathmap.isFile
        val prevReal = env["OC_REAL_EXE"]
        if (hadPathmap) env["OC_REAL_EXE"] = binary else env.remove("OC_REAL_EXE")
        try {
            return run(args, timeoutMs, false)
        } finally {
            if (prevLib != null) env["LD_LIBRARY_PATH"] = prevLib else env.remove("LD_LIBRARY_PATH")
            if (prevPreload != null) env["LD_PRELOAD"] = prevPreload else env.remove("LD_PRELOAD")
            if (prevReal != null) env["OC_REAL_EXE"] = prevReal else env.remove("OC_REAL_EXE")
        }
    }

    /** Delete the binaries of earlier versions, they waste a lot of app storage. */
    private fun pruneOldBuilds(keep: File) {
        val files = File(INSTALL_DIR).listFiles() ?: return
        for (file in files) {
            val name = file.name
            if (!name.startsWith("opencode-v") && !name.startsWith(".opencode-v")) continue
            if (file.absolutePath == keep.absolutePath) continue
            deleteQuietly(file)
        }
    }

    /**
     * Move the compiled-in login paths of bash to the sandbox root. Without this a login shell
     * (OpenCode starts the terminal as `bash -l`) tries to read
     * `/data/data/com.termux/files/usr/etc/profile`, which belongs to another app and fails
     * with "Permission denied".
     */
    private fun patchLoginShellPaths() {
        val bash = File("$PREFIX/bin/bash")
        if (!bash.isFile) return
        val hits = patchFileStrings(
            bash,
            "$PREFIX_TERMUX/etc/profile", "$ETC_ALIAS_DIR/profile",
            "$PREFIX_TERMUX/etc/bash.bashrc", "$ETC_ALIAS_DIR/bash.bashrc",
            "$PREFIX_TERMUX/etc/hosts", "$ETC_ALIAS_DIR/hosts",
        )
        if (hits > 0) status("Moved the login profile of bash to the app prefix.")

        // The profile and the bashrc are plain text files from the bash package, they are not
        // touched by the ELF rewrite and still point at the real Termux app.
        rewriteTextPaths(File("$PREFIX/etc/bash.bashrc"))
        OpenCodeEnvironment.ensurePackageEnvironment(context)
    }

    /** Rewrite the com.termux paths of a text file to this app's prefix and home. */
    private fun rewriteTextPaths(file: File) {
        if (!file.isFile) return
        try {
            val text = readTextFile(file) ?: return
            val rewritten = text.replace(PREFIX_TERMUX, PREFIX).replace(HOME_TERMUX, HOME)
            if (rewritten != text) writeTextFile(file, rewritten)
        } catch (e: IOException) {
            Log.w(LOG_TAG, "Could not rewrite the paths of $file", e)
        }
    }



    private fun looksLikeAVersion(result: CmdResult): Boolean =
        result.exitCode == 0 && VERSION_OUTPUT_PATTERN.matches(result.output)

    private fun linkTo(target: File) {
        try {
            val linkDir = File(LINK_DIR)
            if (!linkDir.isDirectory && !linkDir.mkdirs()) {
                throw IOException("Could not create the directory $LINK_DIR")
            }
            deleteQuietly(File(LINK_PATH))
            Os.symlink(target.absolutePath, LINK_PATH)
        } catch (e: Exception) {
            throw InstallException("Could not create the opencode symlink: ${e.message}")
        }
    }

    /* -------------------------------------------------------------- entry points */

    /**
     * Install the terminal entry points.
     *
     * `$PREFIX/bin/opencode` is a fixed launcher that always runs the installed build through
     * the glibc loader with liboc-pathmap.so preloaded when available. The downloaded binary
     * itself stays unmodified, so updating or downgrading is only a matter of changing the
     * symlink in [LINK_DIR]; `$PREFIX/bin/pkg` points at the Kotlin/Native bridge. Files left
     * behind by older builds are replaced in place.
     */
    private fun installEntrypoints() {
        installNativeTools()
        val launcher = installLauncher()
        val bridge = installBridge()

        // Replace a stale symlink (older builds pointed bin/opencode at the versioned build).
        deleteIfSymlink(File(OPENCODE_BIN_PATH))
        if (launcher || File(LINK_PATH).exists() || File(LAUNCHER_PATH).isFile) {
            installLauncherScript(File(OPENCODE_BIN_PATH))
        } else if (!File(OPENCODE_BIN_PATH).isFile) {
            Log.w(LOG_TAG, "The opencode launcher is not available yet.")
        }

        if (bridge) {
            replaceSymlink(File(PKG_PATH), BRIDGE_PATH)
        } else {
            // Keep a regular file of an older build, it still works until the next successful
            // extraction. The same holds for a symlink whose bridge is still executable; only
            // a link that would already fail is removed.
            deleteIfBrokenSymlink(File(PKG_PATH))
        }
        // Older builds also shipped an `oc-install` entry point. The app updates from its own
        // settings now, so remove the stale symlink instead of leaving a command that starts
        // the activity with an intent the app no longer handles.
        deleteIfSymlink(File("$PREFIX/bin/oc-install"))
    }

    /**
     * Write a bionic shell launcher for `opencode`. It runs the installed build through the
     * APK's glibc loader with path-map preload, which is executable even when the shell has no
     * bionic exec shim. The extracted launcher in app data is only a last resort for a build
     * that has no APK loader at all. The managed binary is always resolved from [LINK_PATH] at
     * run time, so it survives updates and downgrades without per-binary patching.
     */
    private fun installLauncherScript(file: File) {
        val script = buildString {
            append("#!/system/bin/sh\n")
            append("# Managed by the OpenCode for Android app. Runs the installed OpenCode build\n")
            append("# through the APK glibc loader with path translation; safe to update/downgrade.\n")
            append("set -e\n")
            append("PREFIX=\"\${PREFIX:-").append(PREFIX).append("}\"\n")
            append("HOME_DIR=\"\${HOME:-").append(HOME).append("}\"\n")
            append("LINK=\"").append(LINK_PATH).append("\"\n")
            append("LOADER=\"").append(nativeGlibcLoader(context).orEmpty()).append("\"\n")
            // The APK native-lib path changes on app update, so the baked path can go
            // stale. Recover from the live env (set by the app/terminal) or from the
            // LD_PRELOAD exec-shim sibling before falling back to the app-data launcher.
            append("if [ -z \"\$LOADER\" ] || [ ! -x \"\$LOADER\" ]; then\n")
            append("  if [ -n \"\${OC_GLIBC_LOADER:-}\" ] && [ -x \"\$OC_GLIBC_LOADER\" ]; then LOADER=\"\$OC_GLIBC_LOADER\"; fi\n")
            append("fi\n")
            append("if [ -z \"\$LOADER\" ] || [ ! -x \"\$LOADER\" ]; then\n")
            append("  case \"\${LD_PRELOAD:-}\" in\n")
            append("    */liboc_exec.so)\n")
            append("      _oc_dir=\${LD_PRELOAD%/liboc_exec.so}\n")
            append("      if [ -x \"\$_oc_dir/liboc_ld.so\" ]; then LOADER=\"\$_oc_dir/liboc_ld.so\"; fi\n")
            append("      ;;\n")
            append("  esac\n")
            append("fi\n")
            // The extracted launcher lives in app data, so a shell without the bionic
            // exec shim gets EACCES from targetSdk 36. The APK loader is apk_data_file
            // and is always executable; use it first and keep the launcher only for an
            // app that has no APK loader at all.
            append("if [ -z \"\$LOADER\" ] || [ ! -x \"\$LOADER\" ]; then\n")
            append("  LAUNCHER=\"").append(LAUNCHER_PATH).append("\"\n")
            append("  if [ -x \"\$LAUNCHER\" ]; then exec \"\$LAUNCHER\" \"\$@\"; fi\n")
            append("  echo \"opencode: glibc loader not found; open the app to repair the runtime\" >&2\n")
            append("  exit 127\n")
            append("fi\n")
            append("REAL=\"\$(/system/bin/readlink -f \"\$LINK\" 2>/dev/null || true)\"\n")
            append("if [ -z \"\$REAL\" ] || [ ! -f \"\$REAL\" ]; then echo \"opencode: not installed (\$LINK missing). Open the app to install it.\" >&2; exit 127; fi\n")
            append("export OC_PREFIX=\"\${OC_PREFIX:-\$PREFIX}\"\n")
            append("export OC_USER_HOME=\"\${OC_USER_HOME:-\$HOME_DIR}\"\n")
            // OC_REAL_EXE is only meaningful together with the preload; without it nothing
            // translates /proc/self/exe and the value would be inherited as a lie.
            append("if [ -f \"\$PREFIX/lib/liboc-pathmap.so\" ]; then\n")
            append("  export OC_REAL_EXE=\"\$REAL\"\n")
            append("  exec \"\$LOADER\" --preload \"\$PREFIX/lib/liboc-pathmap.so\" --library-path \"\$PREFIX/lib:\$PREFIX/glibc/lib\" \"\$REAL\" \"\$@\"\n")
            append("else\n")
            append("  exec \"\$LOADER\" --library-path \"\$PREFIX/lib:\$PREFIX/glibc/lib\" \"\$REAL\" \"\$@\"\n")
            append("fi\n")
        }
        if (readTextFileQuietly(file) == script && file.canExecute()) return
        // If it is currently a symlink, replace it atomically with a regular script.
        deleteIfSymlink(file)
        writeTextFileQuietly(file, script)
        try {
            Os.chmod(file.absolutePath, OpenCodeFiles.MODE_755)
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Could not make $file executable", e)
        }
    }

    /**
     * Extract the fixed OpenCode launcher of the current ABI from the APK. It is a bionic
     * executable (not the downloaded glibc binary), so it keeps working across every
     * update/downgrade of OpenCode.
     */
    private fun installLauncher(): Boolean {
        val abi = when (getOpenCodeArch()) {
            "arm64" -> "arm64-v8a"
            "x64" -> "x86_64"
            else -> return false
        }
        val target = File(LAUNCHER_PATH)
        val marker = File(LAUNCHER_MARKER_PATH)
        val stamp = "$LAUNCHER_VERSION ${BuildConfig.VERSION_CODE} $abi ${apkStamp()}"
        if (readTrimmed(marker) == stamp && isExecutable(target)) return true

        val assets = context?.assets ?: return false
        val parent = target.parentFile
        if (parent != null && !parent.isDirectory && !parent.mkdirs()) {
            Log.w(LOG_TAG, "Could not create the directory $parent")
            return false
        }

        var temp: File? = null
        try {
            val created = File.createTempFile(target.name, ".tmp", parent)
            temp = created
            assets.open("native/$abi/oc-launcher").use { input ->
                created.outputStream().use { output -> input.copyTo(output) }
            }
            Os.chmod(created.absolutePath, OpenCodeFiles.MODE_700)

            if (!created.renameTo(target)) {
                deleteQuietly(target)
                if (!created.renameTo(target)) {
                    throw IOException("Could not replace $target")
                }
            }
            temp = null
            writeTextFileQuietly(marker, stamp + "\n")
            Log.i(LOG_TAG, "Installed the OpenCode launcher for $abi")
            return true
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Could not install the OpenCode launcher for $abi", e)
            return isExecutable(target)
        } finally {
            temp?.let { deleteQuietly(it) }
        }
    }

    /** Delete [file] when it is a symlink, so a stale entry point of an older build disappears. */
    private fun deleteIfSymlink(file: File) {
        try {
            if (OsConstants.S_ISLNK(Os.lstat(file.absolutePath).st_mode)) deleteQuietly(file)
        } catch (e: Exception) {
            // The file does not exist.
        }
    }

    /** Delete [file] when it is a symlink that no longer points at an executable. */
    private fun deleteIfBrokenSymlink(file: File) {
        try {
            if (!OsConstants.S_ISLNK(Os.lstat(file.absolutePath).st_mode)) return
            if (!isExecutable(file)) deleteQuietly(file)
        } catch (e: Exception) {
            // The file does not exist.
        }
    }

    /**
     * Extract the bridge of the current ABI from the APK. The marker contains the app version
     * and the stamp of the APK, so a new APK always replaces a bridge from an older build,
     * even when the version code did not change (debug builds).
     */
    private fun installBridge(): Boolean {
        val abi = when (getOpenCodeArch()) {
            "arm64" -> "arm64-v8a"
            "x64" -> "x86_64"
            else -> return false
        }
        val target = File(BRIDGE_PATH)
        val marker = File(BRIDGE_MARKER_PATH)
        val stamp = "$BRIDGE_VERSION ${BuildConfig.VERSION_CODE} $abi ${apkStamp()}"
        if (readTrimmed(marker) == stamp && isExecutable(target)) return true

        val assets = context?.assets ?: return false
        val parent = target.parentFile
        if (parent != null && !parent.isDirectory && !parent.mkdirs()) {
            Log.w(LOG_TAG, "Could not create the directory $parent")
            return false
        }

        var temp: File? = null
        try {
            val created = File.createTempFile(target.name, ".tmp", parent)
            temp = created
            assets.open("cli/$abi/oc-bridge").use { input ->
                created.outputStream().use { output -> input.copyTo(output) }
            }
            Os.chmod(created.absolutePath, OpenCodeFiles.MODE_700)

            if (!created.renameTo(target)) {
                deleteQuietly(target)
                if (!created.renameTo(target)) {
                    throw IOException("Could not replace $target")
                }
            }
            temp = null
            writeTextFileQuietly(marker, stamp + "\n")
            return true
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Could not install the CLI bridge for $abi", e)
            // Keep a bridge of an older build when the new one cannot be extracted; the next
            // maintenance pass retries and the entry points keep working until then.
            return isExecutable(target)
        } finally {
            temp?.let { deleteQuietly(it) }
        }
    }

    /**
     * Extract the native helpers of the current ABI: `liboc-pathmap.so`, which translates the
     * Termux roots for glibc programs, and `oc-gopatch`, which does the same for static Go
     * programs. Both are optional: an APK built without the native job keeps starting
     * downloaded programs unmodified, and a helper of an older APK stays in place.
     */
    private fun installNativeTools(): Boolean = NativeRuntime.installNativeTools(context)

    /** Stamp of the installed APK, it changes on every update even with the same version code. */
    private fun apkStamp(): String = NativeRuntime.apkStamp(context)

    /**
     * Replace [link] with a symlink to [target]. `rename` is atomic on the app file system, a
     * running `pkg` therefore keeps its old inode and the next invocation sees the new link.
     */
    private fun replaceSymlink(link: File, target: String) {
        val parent = link.parentFile
        if (parent != null && !parent.isDirectory && !parent.mkdirs()) {
            Log.w(LOG_TAG, "Could not create the directory $parent")
            return
        }
        try {
            // The link is already correct: replacing it would create a new inode on every
            // start for no reason.
            if (Os.readlink(link.absolutePath) == target) return
        } catch (e: Exception) {
            // Not a symlink yet (or it vanished), replace it below.
        }

        var temp: File? = null
        try {
            val created = File.createTempFile(".${link.name}", ".link", parent)
            temp = created
            // createTempFile creates a regular file; symlink() refuses to overwrite it.
            deleteQuietly(created)
            Os.symlink(target, created.absolutePath)

            if (!created.renameTo(link)) {
                deleteQuietly(link)
                if (!created.renameTo(link)) {
                    throw IOException("Could not replace $link")
                }
            }
            temp = null
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Could not create the symlink $link -> $target", e)
        } finally {
            temp?.let { deleteQuietly(it) }
        }
    }

    /* -------------------------------------------------------------- environment */

    /** Create the writable directories the runtime expects, they are not part of the packages. */
    private fun ensureRuntimeDirectories() {
        val dirs = listOf(
            File(HOME),
            File(PREFIX, "tmp"),
            File(INSTALL_DIR),
            File(HOME, ".opencode"),
            File(HOME, ".cache"),
            File(HOME, ".config"),
            File(HOME, ".local/share"),
            File(HOME, ".local/state"),
        )
        for (dir in dirs) {
            if (!dir.isDirectory && !dir.mkdirs()) {
                Log.w(LOG_TAG, "Could not create the directory $dir")
            }
        }
        // The trust store has to exist before the first download (the version lookup and the
        // OpenCode tarball use the platform TLS stack, but git/gh/curl do not).
        OpenCodeEnvironment.ensureCaBundle(context)
        try {
            Os.chmod(File(PREFIX, "tmp").absolutePath, OpenCodeFiles.MODE_700)
        } catch (e: Exception) {
            // Not fatal, the directory is already private to the app.
        }

        // The environment exports this password, so the terminal and the app always use the same
        // credentials for the OpenCode server.
        try {
            val passwordFile = File(SERVER_PASSWORD_PATH)
            writeTextFile(passwordFile, getServerPassword(context) + "\n")
            Os.chmod(passwordFile.absolutePath, OpenCodeFiles.MODE_600)
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Could not write the server password file", e)
        }
    }

    private fun ensureResolvConf() {
        refreshResolvConf(context)
    }

    /* -------------------------------------------------------------- process handling */

    private fun run(
        cmd: List<String>,
        timeoutMs: Long,
        stream: Boolean,
        listener: LineListener? = null,
    ): CmdResult {
        val output = StringBuilder()
        try {
            val builder = ProcessBuilder(cmd)
            val processEnv = builder.environment()
            processEnv.clear()
            processEnv.putAll(env)
            builder.directory(File(HOME))
            builder.redirectErrorStream(true)

            val process = builder.start()

            val reader = Thread({
                try {
                    BufferedReader(InputStreamReader(process.inputStream)).use { input ->
                        while (true) {
                            val line = input.readLine() ?: break
                            synchronized(output) {
                                if (output.length < MAX_OUTPUT_CHARS) {
                                    output.append(line).append('\n')
                                }
                            }
                            if (listener != null) {
                                try {
                                    listener.onLine(line)
                                } catch (e: Exception) {
                                    // The listener must never break the installation.
                                }
                            }
                            if (stream) Log.i(LOG_TAG, line)
                        }
                    }
                } catch (e: Exception) {
                    // The process was killed, ignore.
                }
            }, "opencode-cmd-reader")
            reader.isDaemon = true
            reader.start()

            val deadline = SystemClock.uptimeMillis() + timeoutMs
            var exitCode: Int? = null
            while (exitCode == null) {
                try {
                    exitCode = process.exitValue()
                } catch (e: IllegalThreadStateException) {
                    if (SystemClock.uptimeMillis() > deadline) {
                        process.destroy()
                        try {
                            process.waitFor()
                        } catch (interrupted: InterruptedException) {
                            Thread.currentThread().interrupt()
                        }
                        return CmdResult(-1, synchronized(output) { output.toString() }, "timeout")
                    }
                    try {
                        Thread.sleep(PROCESS_POLL_INTERVAL_MS)
                    } catch (interrupted: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return CmdResult(-1, synchronized(output) { output.toString() }, "interrupted")
                    }
                }
            }
            val text = synchronized(output) { output.toString() }
            lastOutput = text
            return CmdResult(exitCode ?: -1, text, null)
        } catch (e: Exception) {
            Log.e(LOG_TAG, "Failed to run $cmd", e)
            return CmdResult(-1, output.toString(), e.message)
        }
    }

    /* -------------------------------------------------------------- reporting */

    private fun status(message: String) {
        Log.i(LOG_TAG, message)
        if (logOnly) return

        synchronized(sLock) {
            sState.message = message
            sState.updatedAt = SystemClock.uptimeMillis()
            sState.addStep(message)
        }

        publish()
    }

    /** Set the stage of the installation and the message that describes it. */
    private fun setStage(stage: String, message: String) {
        if (logOnly) return

        Log.i(LOG_TAG, message)

        synchronized(sLock) {
            sState.stage = stage
            sState.stagePercent = 0
            sState.overallPercent = 0
            sState.message = message
            sState.detail = ""
            sState.error = ""
            sState.bytesDone = 0
            sState.bytesTotal = 0
            sState.running = true
            sState.done = false
            sState.failed = false
            sState.updatedAt = SystemClock.uptimeMillis()
            sState.recomputeOverallPercent()
            sState.addStep(message)
        }

        publish()
    }

    /** Set the percentage of the current stage. */
    private fun setProgress(stagePercent: Int, detail: String) {
        if (logOnly) return

        synchronized(sLock) {
            sState.stagePercent = stagePercent.coerceIn(0, 100)
            if (detail.isNotEmpty()) sState.detail = detail
            sState.updatedAt = SystemClock.uptimeMillis()
            sState.recomputeOverallPercent()
        }

        publish()
    }

    /** Set the number of bytes that were downloaded and the total size. */
    private fun setBytes(bytesDone: Long, bytesTotal: Long, detail: String) {
        if (logOnly) return

        synchronized(sLock) {
            sState.bytesDone = bytesDone
            sState.bytesTotal = bytesTotal
            if (bytesTotal > 0) {
                sState.stagePercent = (bytesDone * 100 / bytesTotal).coerceIn(0, 100).toInt()
            }
            if (detail.isNotEmpty()) sState.detail = detail
            sState.updatedAt = SystemClock.uptimeMillis()
            sState.recomputeOverallPercent()
        }

        publish()
    }

    /** The installation finished successfully. */
    private fun setStageDone() {
        if (logOnly) return

        synchronized(sLock) {
            sState.stage = OpenCodeInstallState.STAGE_DONE
            sState.stagePercent = 100
            sState.overallPercent = 100
            sState.message = "OpenCode is ready."
            sState.detail = "Version ${getInstalledVersion()} is installed."
            sState.running = false
            sState.done = true
            sState.failed = false
            sState.updatedAt = SystemClock.uptimeMillis()
            sState.addStep(sState.message)
        }

        publish()
    }

    private fun notificationManager(): NotificationManager? {
        val ctx = context ?: return null
        return ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
    }

    private fun ensureNotificationChannel(manager: NotificationManager) {
        val channel = NotificationChannel(
            NOTIFICATION_CHANNEL_ID,
            NOTIFICATION_CHANNEL_NAME,
            NotificationManager.IMPORTANCE_LOW,
        )
        manager.createNotificationChannel(channel)
    }

    private fun showProgressNotification(message: String) {
        if (logOnly) return
        val ctx = context ?: return
        val manager = notificationManager() ?: return
        ensureNotificationChannel(manager)

        val contentIntent = PendingIntent.getActivity(
            ctx,
            0,
            Intent(ctx, OpenCodeWebActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val notification = Notification.Builder(ctx, NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_service_notification)
            .setOngoing(true)
            .setContentTitle("OpenCode")
            .setContentText(message)
            .setContentIntent(contentIntent)
            .setProgress(100, synchronized(sLock) { sState.overallProgress() }, false)
            .build()
        synchronized(sLock) { manager.notify(NOTIFICATION_ID, notification) }
    }

    private fun notifyFinished(title: String, text: String) {
        // Maintenance runs silently on every start; it must never post a result notification.
        if (logOnly) return
        val ctx = context ?: return
        val manager = notificationManager() ?: return
        ensureNotificationChannel(manager)

        val contentIntent = PendingIntent.getActivity(
            ctx,
            0,
            Intent(ctx, OpenCodeWebActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val notification = Notification.Builder(ctx, NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_service_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(contentIntent)
            .setAutoCancel(true)
            .build()
        manager.notify(NOTIFICATION_ID, notification)
    }

    private fun publish() {
        publishState()

        val message = synchronized(sLock) { sState.message }
        showProgressNotification(message)
    }

    private fun handleFailure(message: String?, failure: Throwable?) {
        Log.e(LOG_TAG, "The OpenCode installation failed: $message", failure)

        notifyFinished("OpenCode: installation failed", tail(message ?: "", MAX_DETAIL_CHARS))

        if (logOnly) return

        synchronized(sLock) {
            sState.stage = OpenCodeInstallState.STAGE_FAILED
            sState.error = message ?: "Unknown error"
            sState.running = false
            sState.done = false
            sState.failed = true
            sState.updatedAt = SystemClock.uptimeMillis()
            sState.addStep("FAILED: ${sState.error}")
        }

        publish()
    }

    /* -------------------------------------------------------------- lifecycle */

    private fun releaseWaiters() {
        val waiters: List<() -> Unit>
        synchronized(sLock) {
            waiters = ArrayList(sInstallWaiters)
            sInstallWaiters.clear()
            sInstaller = null
        }
        for (waiter in waiters) runOnUiThread(context, waiter)
    }
}
