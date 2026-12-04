package com.opencode.android

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Single owner of install/update/maintenance state.
 *
 * The installer, the bootstrap facade and the UI all observe the same snapshot through this
 * object. Keeping the mutable state here (instead of inside [OpenCodeBootstrap]) lets the
 * workflow code depend on one small coordinator without importing the whole bootstrap facade.
 */
internal object InstallStateStore {
    private const val TAG = RuntimeConfig.LOG_TAG

    val lock = Any()

    /** The installer that is currently running, null when nothing is being installed. */
    @Volatile
    var installer: OpenCodeInstaller? = null

    /** True while the silent maintenance of the runtime runs in the background. */
    @Volatile
    var maintenanceRunning: Boolean = false

    /** An update request that arrived while maintenance held the runtime. */
    @Volatile
    var updatePending: Boolean = false

    /** The listeners that want to know about the progress of the installation. */
    val listeners = CopyOnWriteArrayList<OpenCodeBootstrap.InstallListener>()

    /** The callbacks that are waiting for the installation to finish. */
    val installWaiters = ArrayList<() -> Unit>()

    /** The state of the installation, it is mirrored on the disk. */
    var state: OpenCodeInstallState = OpenCodeInstallState()

    /** Last application context, used for best-effort native helper extraction. */
    @Volatile
    var appContext: Context? = null

    /** The handler of the UI thread, used to notify the listeners. */
    val mainHandler = Handler(Looper.getMainLooper())

    fun snapshot(): OpenCodeInstallState = synchronized(lock) { copyOf(state) }

    fun isInstallRunning(): Boolean = synchronized(lock) { installer != null }

    fun addListener(listener: OpenCodeBootstrap.InstallListener?) {
        if (listener != null) listeners.add(listener)
    }

    fun removeListener(listener: OpenCodeBootstrap.InstallListener?) {
        if (listener != null) listeners.remove(listener)
    }

    fun clearFinishedState() {
        synchronized(lock) {
            if (installer != null) return
            state = OpenCodeInstallState()
        }
        OpenCodeInstallState.clear()
    }

    fun restoreState(runtimeComplete: Boolean) {
        synchronized(lock) {
            if (installer != null) return
            val saved = OpenCodeInstallState.load()
            if (!saved.running && (saved.done || saved.failed) && runtimeComplete) {
                OpenCodeInstallState.clear()
                return
            }
            if (saved.running) {
                saved.running = false
                saved.detail = "The app was closed, the installation was interrupted."
                saved.addStep("The previous installation was interrupted, it is resumed automatically.")
            }
            state = saved
        }
    }

    /** Save the state on the disk and notify the listeners about it. */
    fun publishState() {
        val snapshot: OpenCodeInstallState
        synchronized(lock) {
            state.updatedAt = SystemClock.uptimeMillis()
            snapshot = copyOf(state)
        }
        OpenCodeInstallState.save(snapshot)
        for (listener in listeners) {
            mainHandler.post {
                try {
                    listener.onOpenCodeInstallStateChanged(snapshot)
                } catch (e: Exception) {
                    Log.e(TAG, "An install listener failed", e)
                }
            }
        }
    }

    fun runOnUiThread(context: Context?, runnable: (() -> Unit)?) {
        if (runnable == null) return
        if (context == null) {
            runnable()
            return
        }
        mainHandler.post { runnable() }
    }

    fun copyOf(source: OpenCodeInstallState): OpenCodeInstallState = OpenCodeInstallState().apply {
        stage = source.stage
        stagePercent = source.stagePercent
        overallPercent = source.overallPercent
        message = source.message
        detail = source.detail
        error = source.error
        bytesDone = source.bytesDone
        bytesTotal = source.bytesTotal
        running = source.running
        done = source.done
        failed = source.failed
        updatedAt = source.updatedAt
        steps.addAll(source.steps)
    }
}
