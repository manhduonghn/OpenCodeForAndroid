package com.opencode.android

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.widget.Button
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/**
 * Battery optimization and the keep-alive explanation of the settings panel.
 *
 * The activity used to keep the "is this app exempt?" check, the two intent fallbacks and the
 * help dialog next to the WebView code. They are one topic, so they live in one small controller.
 */
internal class BatteryController(
    private val activity: Activity,
    private val button: Button,
    private val onSnack: (String) -> Unit,
) {

    fun render() {
        button.text = activity.getString(
            if (isIgnoring()) R.string.opencode_battery_optimization_ok
            else R.string.opencode_battery_optimization,
        )
    }

    fun isIgnoring(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
        val manager = activity.getSystemService(PowerManager::class.java) ?: return false
        return manager.isIgnoringBatteryOptimizations(activity.packageName)
    }

    /** Open the system dialog, falling back to the settings list when the OEM blocks it. */
    fun requestIgnore() {
        if (isIgnoring()) {
            render()
            return
        }
        val packageUri = Uri.parse("package:${activity.packageName}")
        val direct = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, packageUri)
        try {
            activity.startActivity(direct)
        } catch (e: Exception) {
            try {
                activity.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (e2: Exception) {
                onSnack(activity.getString(R.string.opencode_storage_permission_failed))
            }
        }
    }

    /** Explain the OEM settings and the phantom process killer that a foreground service cannot beat. */
    fun showKeepAliveHelp() {
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.opencode_keepalive_help_title)
            .setMessage(R.string.opencode_keepalive_help_message)
            .setPositiveButton(R.string.opencode_ok, null)
            .setNeutralButton(R.string.opencode_battery_optimization) { _, _ ->
                requestIgnore()
            }
            .show()
    }
}
