package com.opencode.android

import android.content.Context
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.security.SecureRandom

/**
 * Decides when the runtime needs install/repair/maintenance and owns the server password.
 *
 * This is the orchestration layer above [OpenCodeInstaller] (which performs the work) and
 * [InstallStateStore] (which owns mutable install state). [OpenCodeBootstrap] delegates here to
 * keep its public API stable while the core stays split by responsibility.
 */
internal object InstallCoordinator {
    private const val TAG = RuntimeConfig.LOG_TAG

    @Volatile
    private var serverPasswordCache: String? = null

    @JvmOverloads
    fun setupIfNeeded(context: Context?, onReady: (() -> Unit)? = null) {
        if (context == null) return
        InstallStateStore.appContext = context.applicationContext

        if (!InstallStateStore.isInstallRunning()) {
            val problems = runtimeProblems()
            if (problems.isEmpty()) {
                InstallStateStore.clearFinishedState()
                maintainInBackground(context)
                InstallStateStore.runOnUiThread(context, onReady)
                return
            }
            if (problems.all { isEntryPointProblem(it) }) {
                Log.i(TAG, "Only the CLI entry points need to be refreshed: $problems")
                InstallStateStore.clearFinishedState()
                maintainInBackground(context)
                InstallStateStore.runOnUiThread(context, onReady)
                return
            }
        }

        val installer: OpenCodeInstaller
        synchronized(InstallStateStore.lock) {
            val running = InstallStateStore.installer
            if (running != null) {
                Log.i(TAG, "An installation is already running, queueing the request.")
                if (onReady != null) InstallStateStore.installWaiters.add(onReady)
                return
            }
            installer = OpenCodeInstaller(context, false)
            InstallStateStore.installer = installer
            if (onReady != null) InstallStateStore.installWaiters.add(onReady)
        }
        installer.start()
    }

    fun requestUpdate(context: Context?) {
        if (context == null) return
        InstallStateStore.appContext = context.applicationContext
        if (!isPrefixReady()) {
            Log.w(TAG, "The Linux toolchain prefix is not ready yet, cannot update OpenCode.")
            return
        }
        val installer: OpenCodeInstaller
        synchronized(InstallStateStore.lock) {
            if (InstallStateStore.installer != null) {
                Log.i(TAG, "An installation is already running, ignoring the update request.")
                return
            }
            if (InstallStateStore.maintenanceRunning) {
                InstallStateStore.updatePending = true
                Log.i(TAG, "Maintenance is running, queueing the update request.")
                return
            }
            installer = OpenCodeInstaller(context, true)
            InstallStateStore.installer = installer
        }
        installer.start()
    }

    fun checkRuntime(context: Context?) {
        if (context == null) return
        InstallStateStore.appContext = context.applicationContext
        if (!isPrefixReady()) return
        val problems = runtimeProblems()
        if (problems.isEmpty()) {
            InstallStateStore.clearFinishedState()
            maintainInBackground(context)
        } else {
            Log.i(TAG, "The OpenCode runtime is incomplete: ${problems.joinToString(", ")}")
            setupIfNeeded(context, null)
        }
    }

    fun maintainInBackground(context: Context) {
        synchronized(InstallStateStore.lock) {
            if (InstallStateStore.installer != null || InstallStateStore.maintenanceRunning) return
            InstallStateStore.maintenanceRunning = true
        }
        Thread({
            try {
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
                OpenCodeInstaller(context, false).apply {
                    logOnly = true
                    doMaintenance()
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to maintain the OpenCode runtime", e)
            } finally {
                val updateQueued = synchronized(InstallStateStore.lock) {
                    InstallStateStore.maintenanceRunning = false
                    val queued = InstallStateStore.updatePending
                    InstallStateStore.updatePending = false
                    queued
                }
                if (updateQueued) requestUpdate(context)
            }
        }, "opencode-maintenance").start()
    }

    fun restoreState() = InstallStateStore.restoreState(runtimeProblems().isEmpty())

    fun getServerPassword(context: Context?): String = synchronized(this) {
        serverPasswordCache?.let { return it }
        var password: String? = context?.let {
            try { OpenCodeSettings.serverPassword(it) } catch (e: Exception) {
                Log.w(TAG, "Could not read the server password", e); null
            }
        }
        if (password == null || password.length < 16) {
            val random = ByteArray(24)
            SecureRandom().nextBytes(random)
            password = buildString(random.size * 2) {
                for (b in random) append(String.format(java.util.Locale.US, "%02x", b.toInt() and 0xFF))
            }
            if (context != null) {
                try { OpenCodeSettings.setServerPassword(context, password) } catch (e: Exception) {
                    Log.w(TAG, "Could not store the server password", e)
                }
            }
        }
        val result = password ?: ""
        serverPasswordCache = result
        result
    }

    fun runtimeProblems(): List<String> {
        val problems = ArrayList<String>()
        if (!isPrefixReady()) problems.add("the Linux toolchain (${RuntimePaths.PREFIX}/bin/bash)")
        if (!File("${RuntimePaths.PREFIX}/bin/sh").exists()) problems.add("the shell link (${RuntimePaths.PREFIX}/bin/sh)")
        if (!File(RuntimePaths.READY_MARKER_PATH).isFile) problems.add("the installed version marker (${RuntimePaths.READY_MARKER_PATH})")
        if (!File(RuntimePaths.LINK_PATH).exists()) problems.add("the opencode symlink (${RuntimePaths.LINK_PATH})")
        if (!GlibcRuntime.isExecutable(File(RuntimePaths.OPENCODE_BIN_PATH))) problems.add("the opencode command (${RuntimePaths.OPENCODE_BIN_PATH})")
        if (!GlibcRuntime.isExecutable(File(RuntimePaths.BRIDGE_PATH))) problems.add("the CLI bridge (${RuntimePaths.BRIDGE_PATH})")
        if (!File(RuntimePaths.PKG_PATH).exists()) problems.add("the pkg symlink (${RuntimePaths.PKG_PATH})")
        if (GlibcRuntime.findLoader() == null) problems.add("the glibc loader (${RuntimePaths.GLIBC_LIB_DIR}/ld-linux-*.so.*)")
        return problems
    }

    private fun isEntryPointProblem(problem: String): Boolean =
        problem == "the opencode command (${RuntimePaths.OPENCODE_BIN_PATH})" ||
            problem == "the opencode symlink (${RuntimePaths.LINK_PATH})" ||
            problem == "the CLI bridge (${RuntimePaths.BRIDGE_PATH})" ||
            problem == "the pkg symlink (${RuntimePaths.PKG_PATH})"

    fun isRuntimeComplete(): Boolean = runtimeProblems().isEmpty()
    fun isPrefixReady(): Boolean {
        val bash = File("${RuntimePaths.PREFIX}/bin/bash")
        return bash.isFile && bash.canExecute()
    }
}
