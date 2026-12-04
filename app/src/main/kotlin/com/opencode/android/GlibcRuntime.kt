package com.opencode.android

import android.system.Os
import android.util.Log
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets

/**
 * The glibc runtime of the prefix: path aliases and the one-to-one rewrite of the compiled-in
 * Termux prefix.
 *
 * The Termux packages contain `/data/data/com.termux/files/usr/...` in their rodata. The app
 * replaces that string with [OpenCodeBootstrap.DATA_DIR], which has exactly the same length, so no
 * ELF offset moves. Relocating only the loader is not enough: libc.so.6 keeps the resolver paths
 * (`.../glibc/etc/resolv.conf`, `.../glibc/lib/gconv/...`) compiled in, and those files belong to
 * the Termux app and are unreadable here.
 *
 * This object owns the marker and the generation counter. [OpenCodeBootstrap] keeps the public
 * facade so the service and the installer do not depend on the file layout of the runtime.
 */
internal object GlibcRuntime {

    private const val TAG = "OpenCodeBootstrap"

    /** Entries of the sandbox root that belong to Android, they must never become an alias. */
    private val SANDBOX_RESERVED_ENTRIES = setOf(
        "cache", "code_cache", "databases", "files", "no_backup", "shared_prefs",
    )

    private const val RELOCATED_MARKER = OpenCodeBootstrap.OC_HOME + "/.glibc-relocated"

    /** Files larger than this are static archives or development objects, never mapped. */
    private const val MAX_RELOCATED_FILE_SIZE = 8L * 1024 * 1024

    /** Incremented whenever the shared objects of the glibc runtime are rewritten. */
    @Volatile
    private var patchGeneration = 0

    fun findLoader(): String? {
        val files = File(OpenCodeBootstrap.GLIBC_LIB_DIR).listFiles() ?: return null
        for (file in files) {
            val name = file.name
            if (name.startsWith("ld-linux") && name.contains(".so.") && file.canExecute()) {
                return file.absolutePath
            }
        }
        return null
    }

    /**
     * Make sure that the glibc runtime of the prefix is relocated to this sandbox. Called
     * synchronously by the service before the server is spawned, so a server can never start with
     * a libc that looks for its resolver configuration in the unreadable Termux prefix.
     *
     * @return true when this call rewrote the runtime, ie. a server that is still running uses the
     *     old copy and has to be replaced
     */
    fun ensureRelocated(): Boolean {
        ensurePathAliases()
        val loader = findLoader() ?: return false
        val generation = patchGeneration
        relocate(loader)
        return patchGeneration != generation
    }

    /**
     * Create the same-length aliases the relocated binaries look for. The directory part of every
     * compiled-in path lands at the sandbox root: `…/files/usr/bin/bash` becomes
     * `<dataDir>/bin/bash`. [OpenCodeBootstrap.DATA_DIR] is exactly as long as the Termux prefix,
     * so a single alias for the prefix is impossible; every top level directory needs its own.
     */
    fun ensurePathAliases() {
        val prefix = File(OpenCodeBootstrap.PREFIX)
        val dirs = prefix.listFiles()
        if (dirs == null) {
            // Keep the two aliases the loader needs even when the listing fails.
            linkAlias(File(OpenCodeBootstrap.GLIBC_ALIAS_DIR), File(prefix, "glibc"))
            linkAlias(File(OpenCodeBootstrap.ETC_ALIAS_DIR), File(prefix, "etc"))
            return
        }
        for (dir in dirs) {
            if (!dir.isDirectory) continue
            val name = dir.name
            if (name in SANDBOX_RESERVED_ENTRIES || name.startsWith("app_")) continue
            linkAlias(File(OpenCodeBootstrap.DATA_DIR, name), dir)
        }
    }

    private fun linkAlias(link: File, target: File) {
        if (!target.exists()) return
        try {
            Os.lstat(link.absolutePath)
            return // Already there, do not touch what the user may have made.
        } catch (e: Exception) {
            // Does not exist yet.
        }
        try {
            Os.symlink(target.absolutePath, link.absolutePath)
            Log.i(TAG, "Created the path alias $link -> $target")
        } catch (e: Exception) {
            Log.w(TAG, "Could not create the path alias $link", e)
        }
    }

    /**
     * Rewrite the compiled-in Termux prefix of the glibc loader to the sandbox root. The bytes are
     * replaced one to one, so the size and every offset of the ELF stay identical. Without this the
     * loader would look for libc in `/data/data/com.termux/...`, a directory this app cannot read,
     * and neither the server nor a terminal program could start.
     *
     * @return true when the relocated loader is present and usable.
     */
    private fun relocateLoader(loaderPath: String?): Boolean {
        if (loaderPath == null) return false
        val oldPrefix = OpenCodeBootstrap.PREFIX_TERMUX.toByteArray(StandardCharsets.US_ASCII)
        val newPrefix = OpenCodeBootstrap.DATA_DIR.toByteArray(StandardCharsets.US_ASCII)
        if (newPrefix.size > oldPrefix.size) {
            // The build enforces equal lengths (see app/build.gradle.kts); a longer sandbox path
            // would have to move every offset of the binary, so it is refused instead.
            Log.e(
                TAG,
                "Cannot relocate the glibc loader: ${OpenCodeBootstrap.DATA_DIR} is longer than " +
                    OpenCodeBootstrap.PREFIX_TERMUX,
            )
            return false
        }

        val loader = File(loaderPath)
        if (!loader.isFile) return false
        return try {
            val data = OpenCodeFiles.readAllBytes(loader)
            val hits = replaceBytes(data, oldPrefix, newPrefix)
            if (hits == 0) return true // Already relocated (or nothing to rewrite).

            val temp = File(loader.absolutePath + ".reloc")
            OpenCodeFiles.writeAllBytes(temp, data)
            try {
                Os.chmod(temp.absolutePath, OpenCodeFiles.MODE_755)
            } catch (e: Exception) {
                Log.w(TAG, "Could not make the relocated loader executable", e)
            }
            if (!temp.renameTo(loader)) {
                OpenCodeFiles.writeAllBytes(loader, data)
                try {
                    Os.chmod(loader.absolutePath, OpenCodeFiles.MODE_755)
                } catch (e: Exception) {
                    // Not fatal.
                }
                OpenCodeFiles.deleteQuietly(temp)
            }
            Log.i(TAG, "Relocated $hits path(s) of the glibc loader to ${OpenCodeBootstrap.DATA_DIR}")
            true
        } catch (e: Exception) {
            Log.w(TAG, "Could not relocate the glibc loader $loaderPath", e)
            false
        }
    }

    /**
     * Rewrite the compiled-in Termux prefix of the glibc runtime itself (libc.so.6 and the other
     * shared objects), not only of the loader.
     *
     * @return true when the loader was relocated too, ie. the runtime is complete.
     */
    fun relocate(loaderPath: String?): Boolean {
        val libDir = File(OpenCodeBootstrap.GLIBC_LIB_DIR)
        val libc = File(libDir, "libc.so.6")
        val marker = File(RELOCATED_MARKER)

        // The stamp covers the loader as well as the shared objects. A matching marker therefore
        // proves that both are already relocated, so the loader does not have to be read (and
        // scanned for the Termux prefix) on every start.
        val current = if (libc.isFile) stamp(libc, libDir, loaderPath) else null
        val stored = OpenCodeFiles.readTrimmed(marker)
        if (current != null && current == stored) {
            return loaderPath != null && File(loaderPath).isFile
        }
        // Markers of older builds did not include the loader. They were still written only after
        // the loader and every object had been rewritten, so upgrade them in place instead of
        // scanning the whole glibc runtime again on the first start after an app update.
        if (current != null) {
            val legacy = "${OpenCodeBootstrap.DATA_DIR}|${libc.length()}|${libc.lastModified()}|" +
                libDir.lastModified()
            if (stored == legacy) {
                OpenCodeFiles.writeTextQuietly(marker, current + "\n")
                return loaderPath != null && File(loaderPath).isFile
            }
        }

        val loaderOk = loaderPath != null && relocateLoader(loaderPath)
        if (!libc.isFile) return loaderOk

        // A package update replaces libc.so.6 and invalidates the marker, everything else is a
        // no-op then (files without the prefix are not rewritten). The directory time is part of
        // the stamp too: an update that only replaces another object of the runtime would
        // otherwise leave that object with the paths of the Termux app.
        val files = libDir.listFiles()
        var patchedFiles = 0
        var patchedPaths = 0
        if (files != null) {
            for (file in files) {
                // Only runtime objects are mapped into the process, and only those can carry paths
                // that are read while OpenCode runs. Static archives and the huge development
                // objects are skipped, they are never loaded.
                if (!file.isFile || file.length() > MAX_RELOCATED_FILE_SIZE) continue
                if (!file.name.contains(".so") && !file.name.startsWith("ld-")) continue
                try {
                    // Do not replace a symlink such as libc.so -> libc.so.6 with a copy of its
                    // target, the linker scripts and the aliases of the packages must survive.
                    if (file.canonicalPath != file.absolutePath) continue
                } catch (e: IOException) {
                    continue
                }
                val hits = patchFileStrings(
                    file,
                    OpenCodeBootstrap.PREFIX_TERMUX,
                    OpenCodeBootstrap.DATA_DIR,
                )
                if (hits > 0) {
                    patchedFiles++
                    patchedPaths += hits
                }
            }
        }
        Log.i(
            TAG,
            "Relocated $patchedPaths path(s) of $patchedFiles glibc runtime file(s) to " +
                OpenCodeBootstrap.DATA_DIR,
        )
        if (patchedFiles > 0) patchGeneration++
        // Stamped after the rewrite: replacing an object updates the time of the directory, and the
        // marker must describe the runtime as it is now, not as it was before.
        OpenCodeFiles.writeTextQuietly(marker, stamp(libc, libDir, loaderPath) + "\n")
        return loaderOk
    }

    /**
     * Fingerprint of the glibc runtime: sandbox path, libc.so.6, the directory that holds it and
     * the loader whose interpreter path is rewritten too.
     */
    private fun stamp(libc: File, libDir: File, loaderPath: String?): String {
        val loader = loaderPath?.let { File(it) }
        return "${OpenCodeBootstrap.DATA_DIR}|${libc.length()}|${libc.lastModified()}|" +
            "${libDir.lastModified()}|${loader?.length() ?: 0}|${loader?.lastModified() ?: 0}"
    }

    /**
     * Replace strings inside the C strings of a binary in place. Used for the login shell paths of
     * bash, which are compiled against the com.termux prefix and are unreadable from this app.
     */
    fun patchFileStrings(file: File?, vararg replacements: String): Int {
        if (file == null || !file.isFile) return 0
        return try {
            val data = OpenCodeFiles.readAllBytes(file)
            var total = 0
            var i = 0
            while (i + 1 < replacements.size) {
                val oldBytes = replacements[i].toByteArray(StandardCharsets.US_ASCII)
                val newBytes = replacements[i + 1].toByteArray(StandardCharsets.US_ASCII)
                if (newBytes.size > oldBytes.size) {
                    Log.w(TAG, "Cannot rewrite ${replacements[i]}: the replacement is longer")
                } else {
                    total += ElfStrings.replace(data, oldBytes, newBytes)
                }
                i += 2
            }
            if (total == 0) return 0

            val temp = File(file.absolutePath + ".reloc")
            OpenCodeFiles.writeAllBytes(temp, data)
            try {
                Os.chmod(temp.absolutePath, OpenCodeFiles.MODE_755)
            } catch (e: Exception) {
                Log.w(TAG, "Could not make $temp executable", e)
            }
            if (!temp.renameTo(file)) {
                OpenCodeFiles.writeAllBytes(file, data)
                try {
                    Os.chmod(file.absolutePath, OpenCodeFiles.MODE_755)
                } catch (e: Exception) {
                    // Not fatal.
                }
                OpenCodeFiles.deleteQuietly(temp)
            }
            Log.i(TAG, "Patched $total path(s) of $file")
            total
        } catch (e: Exception) {
            Log.w(TAG, "Could not patch the strings of $file", e)
            0
        }
    }

    private fun replaceBytes(data: ByteArray, oldBytes: ByteArray, newBytes: ByteArray): Int =
        ElfStrings.replace(data, oldBytes, newBytes)

    /** @return the file the symlink points to. */
    fun resolveLink(link: File): File {
        return try {
            val target = Os.readlink(link.absolutePath)
            val file = File(target)
            if (file.isAbsolute) file else File(link.parentFile, target)
        } catch (e: Exception) {
            link
        }
    }

    /** @return true when the file exists and can be executed by the app. */
    fun isExecutable(file: File?): Boolean = file != null && file.exists() && file.canExecute()
}
