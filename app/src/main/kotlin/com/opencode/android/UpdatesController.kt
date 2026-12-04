package com.opencode.android

import android.app.Activity
import android.os.Handler
import android.util.Log
import android.view.View
import android.widget.Button
import android.widget.TextView
import java.util.concurrent.Executor

/**
 * The update rows of the settings panel.
 *
 * It owns the "check in flight" flag and the rendering of the installed/available version; the
 * download and install itself stays in [OpenCodeBootstrap]. Keeping this here means the activity
 * no longer carries update state next to the WebView, session and install wiring.
 */
internal class UpdatesController(
    private val activity: Activity,
    private val handler: Handler,
    private val background: Executor,
    private val isDestroyed: () -> Boolean,
    private val current: TextView,
    private val status: TextView,
    private val checkButton: Button,
    private val updateButton: Button,
) {

    private var checking = false

    private companion object {
        private const val TAG = "OpenCodeWebActivity"
    }

    /** Paint the current version and clear the result of a previous check. */
    fun render() {
        current.text = activity.getString(
            R.string.opencode_updates_current,
            OpenCodeBootstrap.getInstalledVersion().ifEmpty { "-" },
        )
        updateButton.visibility = View.GONE
        status.text = ""
    }

    fun check() {
        if (checking) return
        checking = true
        checkButton.isEnabled = false
        updateButton.visibility = View.GONE
        status.text = activity.getString(R.string.opencode_updates_checking)
        val installed = OpenCodeBootstrap.getInstalledVersion()
        background.execute {
            val latest = OpenCodeApi.latestVersion()
            handler.post {
                if (isDestroyed()) return@post
                checking = false
                checkButton.isEnabled = true
                current.text = activity.getString(
                    R.string.opencode_updates_current,
                    installed.ifEmpty { "-" },
                )
                when {
                    latest == null ->
                        status.text = activity.getString(R.string.opencode_updates_failed)
                    latest == installed ->
                        status.text = activity.getString(R.string.opencode_updates_uptodate)
                    else -> {
                        status.text = activity.getString(R.string.opencode_updates_available, latest)
                        updateButton.visibility = View.VISIBLE
                    }
                }
            }
        }
    }

    fun startUpdate() {
        updateButton.visibility = View.GONE
        status.text = activity.getString(R.string.opencode_updates_installing)
        try {
            OpenCodeBootstrap.requestUpdate(activity)
        } catch (e: Exception) {
            Log.w(TAG, "Could not start the update", e)
            status.text = activity.getString(R.string.opencode_updates_failed)
        }
    }
}
