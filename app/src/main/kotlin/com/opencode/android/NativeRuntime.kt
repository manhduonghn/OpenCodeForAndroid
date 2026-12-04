package com.opencode.android

import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import android.util.Log
import java.io.BufferedReader
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.util.Locale

/**
 * The helpers that live in `nativeLibraryDir` and the process plumbing around them.
 *
 * targetSdk 36 still allows `execve()` of `apk_data_file`, so the bionic shim, the relocated
 * loader, the Go patcher, the PTY daemon and the ripgrep wrapper are packaged in the APK and read
 * from there. This object owns their discovery, extraction and the wrapper decisions for a command
 * that Java starts directly. It does not own the glibc rewrite: that is [GlibcRuntime].
 *
 * [OpenCodeBootstrap] keeps the public facade because callers outside the bootstrap only need a
 * path, never the asset or extraction rules.
 */
internal object NativeRuntime {

    private const val LOG_TAG = "OpenCodeBootstrap"

    private const val HOME = OpenCodeBootstrap.HOME
    private const val PREFIX = OpenCodeBootstrap.PREFIX
    private const val OC_HOME = OpenCodeBootstrap.OC_HOME
    private const val DATA_DIR = OpenCodeBootstrap.DATA_DIR
    private const val TMP_DIR = OpenCodeBootstrap.TMP_DIR
    private const val GLIBC_LIBRARY_PATH = OpenCodeBootstrap.GLIBC_LIBRARY_PATH
    private const val PATHMAP_PATH = OpenCodeBootstrap.PATHMAP_PATH
    private const val GOPATCH_PATH = OpenCodeBootstrap.GOPATCH_PATH
    private const val OCRUN_PATH = OpenCodeBootstrap.OCRUN_PATH
    private const val NATIVE_TOOLS_MARKER_PATH = OpenCodeBootstrap.NATIVE_TOOLS_MARKER_PATH
    private const val PTY_BIN_PATH = OpenCodeBootstrap.PTY_BIN_PATH
    private const val PTY_SOCKET_DIR = OpenCodeBootstrap.PTY_SOCKET_DIR
    private const val PTY_MARKER_PATH = OpenCodeBootstrap.PTY_MARKER_PATH
    private const val RIPGREP_CACHE_PATH = OpenCodeBootstrap.RIPGREP_CACHE_PATH
    private const val PROCESS_POLL_INTERVAL_MS = OpenCodeBootstrap.PROCESS_POLL_INTERVAL_MS
    private const val MAX_OUTPUT_CHARS = OpenCodeBootstrap.MAX_OUTPUT_CHARS

    /** Timeout for `opencode-pty --version`, also the sanity check of the helper. */
    private const val PTY_VERIFY_TIMEOUT_MS = 20_000L

    /** Timeout for `rg --version` through the cache wrapper. */
    private const val RIPGREP_VERIFY_TIMEOUT_MS = 10_000L

    /** @return the npm architecture of the OpenCode build for this device, or null. */
    fun arch(): String? {
        val abi = Build.SUPPORTED_ABIS.firstOrNull()?.lowercase(Locale.US) ?: return null
        return when {
            abi.startsWith("arm64") -> "arm64"
            abi == "x86_64" || abi == "amd64" -> "x64"
            else -> null
        }
    }

    /* -------------------------------------------------------------- APK native libraries */

    private const val NATIVE_EXEC_LIB = "liboc_exec.so"
    private const val NATIVE_GLIBC_LOADER_LIB = "liboc_ld.so"
    private const val NATIVE_GOPATCH_LIB = "liboc_gopatch.so"
    private const val NATIVE_PTY_LIB = "liboc_pty.so"
    private const val NATIVE_OCRUN_LIB = "liboc_ocrun.so"
    private const val NATIVE_RIPGREP_LIB = "liboc_rg.so"

    /** @return `applicationInfo.nativeLibraryDir`, where files stay executable with targetSdk 36. */
    fun nativeLibraryDir(context: Context? = OpenCodeBootstrap.appContext): String? = try {
        (context ?: OpenCodeBootstrap.appContext)?.applicationInfo?.nativeLibraryDir
            ?.takeIf { it.isNotEmpty() && File(it).isDirectory }
    } catch (e: Exception) {
        null
    }

    private fun nativeFile(name: String, context: Context? = OpenCodeBootstrap.appContext): File? =
        nativeLibraryDir(context)?.let { File(it, name).takeIf { file -> file.isFile } }

    /** Bionic W^X exec shim, always loaded from the APK and never from the writable prefix. */
    fun execShim(context: Context? = OpenCodeBootstrap.appContext): String? =
        nativeFile(NATIVE_EXEC_LIB, context)?.absolutePath

    /** Relocated glibc loader packaged in the APK (the prefix copy is no longer executable). */
    fun nativeGlibcLoader(context: Context? = OpenCodeBootstrap.appContext): String? =
        nativeFile(NATIVE_GLIBC_LOADER_LIB, context)?.takeIf { it.canExecute() }?.absolutePath

    /** Static Go patcher packaged in the APK; ET_EXEC cannot go through Android's linker. */
    fun nativeGopatch(context: Context? = OpenCodeBootstrap.appContext): String? =
        nativeFile(NATIVE_GOPATCH_LIB, context)?.takeIf { it.canExecute() }?.absolutePath

    /** Bionic PIE in the APK that exports the shim and calls [nativeGopatch]. */
    fun nativeOcRun(context: Context? = OpenCodeBootstrap.appContext): String? =
        nativeFile(NATIVE_OCRUN_LIB, context)?.takeIf { it.canExecute() }?.absolutePath

    /** Bionic terminal daemon packaged in the APK (spawned directly by the glibc server). */
    fun nativePty(context: Context? = OpenCodeBootstrap.appContext): String? =
        nativeFile(NATIVE_PTY_LIB, context)?.takeIf { it.canExecute() }?.absolutePath

    /** Bionic PIE in the APK that starts the prefix ripgrep through the system linker. */
    fun nativeRipgrep(context: Context? = OpenCodeBootstrap.appContext): String? =
        nativeFile(NATIVE_RIPGREP_LIB, context)?.takeIf { it.canExecute() }?.absolutePath

    /**
     * Wrap a command that Java starts directly (ProcessBuilder inherits zygote's missing shim).
     * A dynamic bionic ELF in app data is loaded by the system linker; a glibc ELF is loaded by
     * the relocated loader from nativeLibraryDir. Static ET_EXEC files cannot use either and
     * must be called through the APK's `oc-run` wrapper.
     */
    fun wrapExecutable(command: Array<String>): Array<String> {
        val executable = command.firstOrNull()?.takeIf { it.startsWith("/") } ?: return command
        val file = File(executable)
        if (!file.isFile || !file.absolutePath.startsWith(DATA_DIR)) return command
        val rest = command.drop(1)
        return when (inspectExecutable(file)) {
            ExecKind.BIONIC -> (listOf(SYSTEM_LINKER, executable) + rest).toTypedArray()
            ExecKind.GLIBC -> {
                val loader = nativeGlibcLoader() ?: return command
                val args = ArrayList<String>()
                args.add(loader)
                args.add("--library-path")
                args.add(GLIBC_LIBRARY_PATH)
                val pathmap = File(PATHMAP_PATH)
                if (pathmap.isFile) {
                    args.add("--preload")
                    args.add(pathmap.absolutePath)
                }
                args.add(executable)
                args.addAll(rest)
                args.toTypedArray()
            }
            // A static ET_EXEC or a shebang script in app data cannot be exec'd at all.
            // The APK's oc-run wrapper calls the patcher and exports the shim for children.
            ExecKind.STATIC, ExecKind.NONE ->
                nativeOcRun()?.let { (listOf(it, executable) + rest).toTypedArray() } ?: command
        }
    }

    private enum class ExecKind { NONE, BIONIC, GLIBC, STATIC }

    private const val SYSTEM_LINKER = "/system/bin/linker64"

    private fun u16(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)

    private fun u64(bytes: ByteArray, offset: Int): Long {
        var value = 0L
        for (i in 0 until 8) value = value or ((bytes[offset + i].toLong() and 0xFF) shl (8 * i))
        return value
    }

    private fun inspectExecutable(file: File): ExecKind {
        try {
            java.nio.channels.FileChannel.open(
                file.toPath(),
                java.nio.file.StandardOpenOption.READ,
            ).use { channel ->
                val header = ByteArray(64)
                if (!readFully(channel, header, 0)) return ExecKind.NONE
                if (header[0] != 0x7f.toByte() || header[1] != 'E'.code.toByte() ||
                    header[2] != 'L'.code.toByte() || header[3] != 'F'.code.toByte() ||
                    header[4] != 2.toByte()
                ) return ExecKind.NONE

                val eType = u16(header, 16)
                val phoff = u64(header, 32)
                val phentsize = u16(header, 54)
                val phnum = u16(header, 56)
                if (phoff > 0 && phentsize >= 56 && phnum > 0 && phnum < 1024) {
                    val entry = ByteArray(phentsize)
                    for (i in 0 until phnum) {
                        if (!readFully(channel, entry, phoff + i.toLong() * phentsize)) {
                            return ExecKind.NONE
                        }
                        if (u32(entry, 0) != 3L) continue // PT_INTERP
                        val offset = u64(entry, 8)
                        val size = u64(entry, 32)
                        if (size <= 0 || size > 512) break
                        val interp = ByteArray(size.toInt())
                        if (!readFully(channel, interp, offset)) break
                        val text = String(interp, Charsets.UTF_8)
                        return if (text.contains("ld-linux") || text.contains("glibc")) {
                            ExecKind.GLIBC
                        } else {
                            ExecKind.BIONIC
                        }
                    }
                }
                return if (eType == 3) ExecKind.BIONIC else ExecKind.STATIC // ET_DYN vs ET_EXEC
            }
        } catch (e: Exception) {
            return ExecKind.NONE
        }
    }

    private fun readFully(
        channel: java.nio.channels.FileChannel,
        bytes: ByteArray,
        position: Long,
    ): Boolean {
        val buffer = java.nio.ByteBuffer.wrap(bytes)
        var offset = position
        while (buffer.hasRemaining()) {
            val read = channel.read(buffer, offset)
            if (read <= 0) return false
            offset += read.toLong()
        }
        return true
    }

    private fun u32(bytes: ByteArray, offset: Int): Long =
        (bytes[offset].toLong() and 0xFF) or
            ((bytes[offset + 1].toLong() and 0xFF) shl 8) or
            ((bytes[offset + 2].toLong() and 0xFF) shl 16) or
            ((bytes[offset + 3].toLong() and 0xFF) shl 24)

    /* -------------------------------------------------------------- native helpers */

    /** Replace [target] with the asset [name], atomically and with the given mode. */
    private fun extractAsset(assets: android.content.res.AssetManager, name: String, target: File, mode: Int) {
        val parent = target.parentFile ?: throw IOException("No parent directory for $target")
        if (!parent.isDirectory && !parent.mkdirs()) throw IOException("Could not create $parent")
        val temp = File.createTempFile(".${target.name}", ".tmp", parent)
        try {
            assets.open(name).use { input ->
                temp.outputStream().use { output -> input.copyTo(output) }
            }
            Os.chmod(temp.absolutePath, mode)
            if (!temp.renameTo(target)) {
                OpenCodeFiles.deleteQuietly(target)
                if (!temp.renameTo(target)) throw IOException("Could not replace $target")
            }
        } finally {
            OpenCodeFiles.deleteQuietly(temp)
        }
    }

    /**
     * Install `oc-run`, the entry point for programs that were downloaded later. It uses the
     * patcher when this APK shipped one and starts the command unchanged otherwise.
     */
    private fun installOcRun(context: Context? = OpenCodeBootstrap.appContext) {
        val file = File(OCRUN_PATH)
        // targetSdk 36 cannot exec a script that lives in app data. The APK ships a tiny
        // bionic PIE in nativeLibraryDir: it exports the shim and calls the static Go
        // patcher, both siblings in the same (executable) directory.
        val native = nativeOcRun(context)
        if (native != null) {
            replaceManagedSymlink(file, native)
            if (file.canExecute()) return
        }

        val gopatch = nativeGopatch(context) ?: "$PREFIX/libexec/oc-gopatch"
        val script = buildString {
            append("#!/system/bin/sh\n")
            append("# Managed by the OpenCode for Android app.\n")
            append("# Start a downloaded program with the private prefix of this app.\n")
            append("prefix=\"\${PREFIX:-").append(PREFIX).append("}\"\n")
            append("helper=\"").append(gopatch).append("\"\n")
            append("if [ -x \"\$helper\" ]; then\n")
            append("  OC_PREFIX=\"\$prefix\" OC_USER_HOME=\"\${OC_USER_HOME:-").append(HOME).append("}\"")
            append(" exec \"\$helper\" run -- \"\$@\"\n")
            append("fi\n")
            append("helper=\"\$prefix/libexec/oc-gopatch\"\n")
            append("if [ -x \"\$helper\" ]; then\n")
            append("  OC_PREFIX=\"\$prefix\" OC_USER_HOME=\"\${OC_USER_HOME:-").append(HOME).append("}\"")
            append(" exec \"\$helper\" run -- \"\$@\"\n")
            append("fi\n")
            append("exec \"\$@\"\n")
        }
        deleteIfManagedSymlink(file)
        if (OpenCodeFiles.readTextQuietly(file) == script && file.canExecute()) return
        OpenCodeFiles.writeTextQuietly(file, script)
        try {
            Os.chmod(file.absolutePath, OpenCodeFiles.MODE_700)
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Could not make $OCRUN_PATH executable", e)
        }
    }

    /** Replace a managed symlink atomically, leaving an already correct link untouched. */
    private fun replaceManagedSymlink(link: File, target: String) {
        try {
            if (Os.readlink(link.absolutePath) == target) return
        } catch (e: Exception) {
            // Not a symlink yet.
        }
        OpenCodeFiles.deleteQuietly(link)
        val parent = link.parentFile ?: return
        if (!parent.isDirectory && !parent.mkdirs()) return
        val temporary = File(parent, ".${link.name}.new")
        OpenCodeFiles.deleteQuietly(temporary)
        try {
            Os.symlink(target, temporary.absolutePath)
            if (!temporary.renameTo(link)) OpenCodeFiles.deleteQuietly(temporary)
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Could not link $link to $target", e)
            OpenCodeFiles.deleteQuietly(temporary)
        }
    }

    private fun deleteIfManagedSymlink(file: File) {
        try {
            if (OsConstants.S_ISLNK(Os.lstat(file.absolutePath).st_mode)) OpenCodeFiles.deleteQuietly(file)
        } catch (e: Exception) {
            // Nothing there.
        }
    }

    /** Stamp of the installed APK, it changes on every update even with the same version code. */
    fun apkStamp(context: Context?): String {
        val apk = try {
            (context ?: OpenCodeBootstrap.appContext)?.applicationInfo?.sourceDir?.let { File(it) }
        } catch (e: Exception) {
            null
        }
        return if (apk != null && apk.isFile) "${apk.length()}-${apk.lastModified()}" else ""
    }

    /**
     * Extract the native helpers of the current ABI: `liboc-pathmap.so`, which translates the
     * Termux roots for glibc programs, and `oc-gopatch`, which does the same for static Go
     * programs. Both are optional: an APK built without the native job keeps starting downloaded
     * programs unmodified, and a helper of an older APK stays in place.
     */
    fun installNativeTools(context: Context? = OpenCodeBootstrap.appContext): Boolean {
        installOcRun(context)
        val abi = when (arch()) {
            "arm64" -> "arm64-v8a"
            "x64" -> "x86_64"
            else -> return false
        }
        val gopatch = File(GOPATCH_PATH)
        val pathmap = File(PATHMAP_PATH)
        val nativeGopatch = nativeGopatch(context)
        val installed = (nativeGopatch != null || GlibcRuntime.isExecutable(gopatch)) && pathmap.isFile
        val stamp = "2 ${BuildConfig.VERSION_CODE} $abi ${apkStamp(context)}"
        val state = if (installed) "ok" else "absent"
        val marker = File(NATIVE_TOOLS_MARKER_PATH)
        if (OpenCodeFiles.readTrimmed(marker) == "$stamp $state") return installed

        val assets = (context ?: OpenCodeBootstrap.appContext)?.assets
        try {
            if (assets == null) throw IOException("No app assets")
            // The APK copy is preferred: a static ET_EXEC in app data cannot be executed
            // any more with targetSdk 36, even through the W^X linker trampoline.
            if (nativeGopatch == null) {
                extractAsset(assets, "native/$abi/oc-gopatch", gopatch, OpenCodeFiles.MODE_700)
            }
            extractAsset(assets, "native/$abi/liboc-pathmap.so", pathmap, OpenCodeFiles.MODE_600)
        } catch (e: Exception) {
            Log.i(LOG_TAG, "This APK has no native helpers for $abi; oc-run starts programs unpatched", e)
        }
        val nowInstalled = (nativeGopatch(context) != null || GlibcRuntime.isExecutable(gopatch)) && pathmap.isFile
        OpenCodeFiles.writeTextQuietly(marker, "$stamp ${if (nowInstalled) "ok" else "absent"}\n")
        return nowInstalled
    }

    /* -------------------------------------------------------------- terminal helper */

    private val sPtyLock = Any()

    /** The prepared terminal helper, without doing any work, or null when it is missing. */
    fun terminalRuntimePath(context: Context? = OpenCodeBootstrap.appContext): String? {
        nativePty(context)?.let { return it }
        val binary = File(PTY_BIN_PATH)
        return if (binary.isFile && binary.canExecute()) binary.absolutePath else null
    }

    /**
     * Make sure the app's pure-C `opencode-pty` helper exists and can be spawned.
     *
     * The helper is packaged in nativeLibraryDir (apk_data_file, executable with targetSdk 36)
     * and comes from an older APK asset only as a fallback. It speaks the same protocol as the
     * CLI's embedded helper, so the OpenCode server can keep using `OPENCODE_PTY_BIN` unchanged.
     * Unlike the carved glibc binary it does not depend on the installed CLI version.
     *
     * @return the absolute path of the helper, or null when it could not be prepared.
     */
    fun ensureTerminalRuntime(context: Context? = OpenCodeBootstrap.appContext): String? =
        synchronized(sPtyLock) { prepareTerminalRuntime(context) }

    private fun prepareTerminalRuntime(context: Context? = OpenCodeBootstrap.appContext): String? {
        // The daemon creates its unix socket below this directory and dies with EACCES when it is
        // missing. It cannot live in $PREFIX/tmp either: `pkg install` empties it.
        val socketDir = File(PTY_SOCKET_DIR)
        if (!socketDir.isDirectory && !socketDir.mkdirs()) {
            Log.w(LOG_TAG, "Could not create the terminal socket directory $socketDir")
        }

        val target = File(PTY_BIN_PATH)
        val abi = when (arch()) {
            "arm64" -> "arm64-v8a"
            "x64" -> "x86_64"
            else -> {
                Log.w(LOG_TAG, "Cannot prepare the terminal helper for an unknown ABI")
                OpenCodeFiles.deleteQuietly(target)
                return null
            }
        }
        val installed = terminalRuntimePath(context)
        val stamp = "3 ${BuildConfig.VERSION_CODE} $abi ${apkStamp(context)}"
        if (installed != null && OpenCodeFiles.readTrimmed(File(PTY_MARKER_PATH)) == stamp) return installed

        // The server spawns this daemon itself. A copy in nativeLibraryDir is executable even
        // with targetSdk 36; the daemon re-execs itself once with LD_PRELOAD=liboc_exec.so so
        // the shells it starts can run prefix programs through the W^X shim.
        val native = nativePty(context)
        if (native != null) {
            OpenCodeFiles.writeTextQuietly(File(PTY_MARKER_PATH), "$stamp\n")
            return native
        }

        val assets = (context ?: OpenCodeBootstrap.appContext)?.assets
        if (assets == null) {
            Log.w(LOG_TAG, "Cannot prepare the terminal helper: no app assets")
            OpenCodeFiles.deleteQuietly(target)
            return null
        }

        val staged = File("$OC_HOME/bin/.opencode-pty.new")
        OpenCodeFiles.deleteQuietly(staged)
        val started = SystemClock.uptimeMillis()
        try {
            extractAsset(assets, "native/$abi/opencode-pty", staged, OpenCodeFiles.MODE_700)
            val verify = runCommand(listOf(staged.absolutePath, "--version"), PTY_VERIFY_TIMEOUT_MS)
            if (verify.first != 0 || !verify.second.contains("opencode-pty")) {
                Log.w(LOG_TAG, "The opencode-pty helper does not start: ${verify.second.takeLast(300)}")
                OpenCodeFiles.deleteQuietly(target)
                return null
            }
            if (!staged.renameTo(target)) {
                OpenCodeFiles.deleteQuietly(target)
                if (!staged.renameTo(target)) {
                    Log.w(LOG_TAG, "Could not install $PTY_BIN_PATH")
                    return null
                }
            }
            OpenCodeFiles.writeTextQuietly(File(PTY_MARKER_PATH), "$stamp\n")
            Log.i(LOG_TAG, "Prepared the C opencode-pty helper in ${SystemClock.uptimeMillis() - started} ms")
            return target.absolutePath
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Could not install the C opencode-pty helper", e)
            OpenCodeFiles.deleteQuietly(target)
            return null
        } finally {
            OpenCodeFiles.deleteQuietly(staged)
        }
    }

    /**
     * Make sure the built-in `grep` and `glob` tools of OpenCode can run.
     *
     * OpenCode resolves ripgrep in this order: `rg` from `PATH`, then its cached download in
     * `~/.cache/opencode/bin/rg`, then a fresh download. The cached file is a glibc build whose
     * interpreter does not exist on Android, so the tool fails with "ripgrep execution failed".
     * The prefix now ships the bionic `ripgrep` package, but OpenCode may still pick the broken
     * cache entry (and it rewrites the entry after a cache wipe), so the app puts a wrapper at
     * that path on every maintenance pass.
     *
     * The wrapper sets `LD_LIBRARY_PATH` itself: the Termux ripgrep needs `libpcre2-8.so` from
     * the prefix and must also work when OpenCode starts it without the environment of the
     * terminal.
     */
    fun ensureRipgrepRuntime(context: Context? = OpenCodeBootstrap.appContext) {
        val binary = File("$PREFIX/bin/rg")
        if (!GlibcRuntime.isExecutable(binary)) {
            Log.w(LOG_TAG, "Cannot prepare the ripgrep cache: $binary is not executable")
            return
        }

        val target = File(RIPGREP_CACHE_PATH)
        // OpenCode (a glibc process) execs this cache entry itself; with targetSdk 36 a
        // script below app data is denied, so point it at the APK's executable wrapper.
        val native = nativeRipgrep(context)
        if (native != null) {
            replaceManagedSymlink(target, native)
            if (target.canExecute()) return
        }
        val wrapper = buildString {
            append("#!/system/bin/sh\n")
            append("# Generated by OpenCode for Android. OpenCode downloads a glibc ripgrep that\n")
            append("# Android cannot execute; use the bionic ripgrep of the app prefix instead.\n")
            append("LD_LIBRARY_PATH=\"").append(PREFIX)
            append("/lib\${LD_LIBRARY_PATH:+:\$LD_LIBRARY_PATH}\"\n")
            append("export LD_LIBRARY_PATH\n")
            append("exec \"").append(binary.absolutePath).append("\" \"\$@\"\n")
        }

        if (target.isFile && target.canExecute() && OpenCodeFiles.readTextQuietly(target) == wrapper) return

        try {
            OpenCodeFiles.writeTextAtomically(target, wrapper)
            Os.chmod(target.absolutePath, OpenCodeFiles.MODE_755)
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Could not install the ripgrep wrapper at $target", e)
            return
        }

        val verify = runCommand(listOf(target.absolutePath, "--version"), RIPGREP_VERIFY_TIMEOUT_MS)
        if (verify.first != 0 || !verify.second.contains("ripgrep")) {
            Log.w(LOG_TAG, "The ripgrep wrapper does not start: ${verify.second.takeLast(300)}")
        } else {
            Log.i(LOG_TAG, "Prepared the ripgrep cache at $target")
        }
    }


    /**
     * Run a short command with a timeout and return its exit code and combined output.
     *
     * The environment comes from the same contract as the terminal, minus the loader variables:
     * these helpers are bionic (or carry their own wrapper), so they must not inherit the prefix's
     * `LD_LIBRARY_PATH`. Only TMPDIR differs: helper staging stays below [TMP_DIR].
     */
    private fun runCommand(cmd: List<String>, timeoutMs: Long): Pair<Int, String> {
        val output = StringBuilder()
        var process: Process? = null
        try {
            val builder = ProcessBuilder(*wrapExecutable(cmd.toTypedArray()))
            builder.directory(File(HOME))
            builder.redirectErrorStream(true)
            val commandEnv = RuntimeEnv.build(OpenCodeBootstrap.commandInputs()).bootstrapEnvironment(
                mapOf("TMPDIR" to TMP_DIR),
            )
            builder.environment().apply {
                clear()
                putAll(commandEnv)
            }
            val started = builder.start()
            process = started
            val reader = Thread({
                try {
                    BufferedReader(InputStreamReader(started.inputStream)).use { input ->
                        while (true) {
                            val line = input.readLine() ?: break
                            synchronized(output) {
                                if (output.length < MAX_OUTPUT_CHARS) output.append(line).append('\n')
                            }
                        }
                    }
                } catch (e: Exception) {
                    // The process was killed, ignore.
                }
            }, "opencode-pty-command")
            reader.isDaemon = true
            reader.start()

            val deadline = SystemClock.uptimeMillis() + timeoutMs
            while (true) {
                try {
                    val exit = started.exitValue()
                    return Pair(exit, synchronized(output) { output.toString() })
                } catch (e: IllegalThreadStateException) {
                    if (SystemClock.uptimeMillis() > deadline) {
                        started.destroy()
                        return Pair(-1, synchronized(output) { output.toString() })
                    }
                    try {
                        Thread.sleep(PROCESS_POLL_INTERVAL_MS)
                    } catch (interrupted: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return Pair(-1, synchronized(output) { output.toString() })
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Could not run $cmd", e)
            return Pair(-1, synchronized(output) { output.toString() })
        } finally {
            process?.let { if (it.isAlive) it.destroy() }
        }
    }


    /** Entries of the sandbox root that belong to Android, they must never become an alias. */

}
