package com.opencode.android

import android.system.Os
import android.system.OsConstants
import android.util.Log
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException

/** File helpers that the installer, the services and the state files share. */
object OpenCodeFiles {

    private const val TAG = "OpenCodeFiles"

    /** Permission bits, Kotlin has no octal literals. */
    const val MODE_600 = 384 // 0600
    const val MODE_644 = 420 // 0644
    const val MODE_700 = 448 // 0700
    const val MODE_755 = 493 // 0755

    /**
     * Write [content] through a sibling temporary file and rename it over [file], so a reader
     * never sees a half written file.
     *
     * [mode] sets the permissions of the temporary file before the rename and of the final file
     * afterwards; pass a negative value to keep the default permissions. The temporary file is
     * removed when the write or the rename fails.
     */
    @Throws(IOException::class)
    fun writeTextAtomically(file: File, content: String, mode: Int = -1) {
        val directory = file.parentFile
        if (directory != null && !directory.isDirectory && !directory.mkdirs()) {
            throw IOException("Could not create the directory $directory")
        }
        val temporary = File(directory, "${file.name}.tmp")
        try {
            FileOutputStream(temporary).use { stream ->
                stream.write(content.toByteArray(Charsets.UTF_8))
                stream.flush()
            }
            if (mode >= 0) Os.chmod(temporary.absolutePath, mode)
            if (!temporary.renameTo(file)) {
                // rename(2) replaces the destination atomically; the fallback keeps FAT-style
                // storages working, where rename refuses to overwrite an existing file.
                if (!file.delete() || !temporary.renameTo(file)) {
                    throw IOException("Could not replace $file")
                }
            }
            if (mode >= 0) Os.chmod(file.absolutePath, mode)
        } catch (e: Exception) {
            temporary.delete()
            throw e
        }
    }

    /** Write [content] directly, creating the parent directory first. */
    @Throws(IOException::class)
    fun writeText(file: File, content: String) {
        val parent = file.parentFile
        if (parent != null && !parent.isDirectory && !parent.mkdirs()) {
            throw IOException("Could not create the directory $parent")
        }
        FileOutputStream(file).use { it.write(content.toByteArray(Charsets.UTF_8)) }
    }

    fun writeTextQuietly(file: File, content: String) {
        try {
            writeText(file, content)
        } catch (e: IOException) {
            Log.w(TAG, "Could not write $file", e)
        }
    }

    /**
     * Write [content] only when the file does not have it yet. The maintenance pass runs on every
     * start, so rewriting unchanged shell files would touch the prefix and wake up watchers for
     * nothing.
     */
    fun writeTextIfChanged(file: File, content: String) {
        if (file.isFile && readTextQuietly(file) == content) return
        writeTextQuietly(file, content)
    }

    /** @return the content of the file, or null when it does not exist. */
    fun readText(file: File): String? {
        if (!file.isFile) return null
        val builder = StringBuilder()
        file.bufferedReader().use { reader ->
            while (true) {
                val line = reader.readLine() ?: break
                builder.append(line).append('\n')
            }
        }
        return builder.toString()
    }

    fun readTextQuietly(file: File): String = try {
        readText(file) ?: ""
    } catch (e: IOException) {
        ""
    }

    fun readTrimmed(file: File): String = readTextQuietly(file).trim()

    fun copy(source: File, target: File): Boolean {
        return try {
            FileInputStream(source).use { input ->
                FileOutputStream(target).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                    }
                }
            }
            true
        } catch (e: IOException) {
            Log.w(TAG, "Could not copy $source to $target", e)
            false
        }
    }

    /**
     * Delete a file, directory or dangling symlink. Symlinks are removed themselves and their
     * target is never touched, which `File.exists()` alone cannot distinguish.
     */
    fun deleteQuietly(file: File?) {
        if (file == null) return
        try {
            val isLink = try {
                OsConstants.S_ISLNK(Os.lstat(file.absolutePath).st_mode)
            } catch (e: Exception) {
                false
            }
            if (!isLink) {
                if (!file.exists()) return
                if (file.isDirectory) file.listFiles()?.forEach { deleteQuietly(it) }
            }
            if (!file.delete()) Log.w(TAG, "Could not delete $file")
        } catch (e: Exception) {
            Log.w(TAG, "Could not delete $file", e)
        }
    }

    @Throws(IOException::class)
    fun readAllBytes(file: File): ByteArray {
        val length = file.length()
        if (length <= 0 || length > Int.MAX_VALUE) {
            throw IOException("Unexpected size $length of $file")
        }
        val data = ByteArray(length.toInt())
        FileInputStream(file).use { input ->
            var offset = 0
            while (offset < data.size) {
                val read = input.read(data, offset, data.size - offset)
                if (read < 0) break
                offset += read
            }
            if (offset != data.size) throw IOException("Could not read all of $file")
        }
        return data
    }

    @Throws(IOException::class)
    fun writeAllBytes(file: File, data: ByteArray) {
        FileOutputStream(file).use { it.write(data) }
    }
}
