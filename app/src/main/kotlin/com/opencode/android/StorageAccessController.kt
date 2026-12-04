package com.opencode.android

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings

/**
 * The "All files access" flow of the settings panel.
 *
 * targetSdk 36 makes READ/WRITE_EXTERNAL_STORAGE useless for raw file browsing on Android 11+:
 * WRITE is ignored and READ only covers media. The special "All files access" screen has to be
 * opened first, otherwise the permission dialog loops without ever granting access to
 * /storage/emulated/0 or an SD card. The legacy runtime permission is delegated back to the
 * activity because its launcher is registered there.
 */
internal class StorageAccessController(
    private val activity: Activity,
    private val hasAllFilesAccess: () -> Boolean,
    private val hasLegacyPermission: () -> Boolean,
    private val launchLegacyPermission: () -> Unit,
    private val onFailure: (String) -> Unit,
) {

    fun request() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (hasAllFilesAccess()) return
            val packageUri = Uri.parse("package:${activity.packageName}")
            try {
                activity.startActivity(
                    Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, packageUri),
                )
            } catch (e: Exception) {
                try {
                    activity.startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                } catch (e2: Exception) {
                    onFailure(activity.getString(R.string.opencode_storage_permission_failed))
                }
            }
            return
        }
        if (!hasLegacyPermission()) {
            launchLegacyPermission()
        }
    }

    /** The manifest permissions of the legacy path, kept here so the caller stays declarative. */
    companion object {
        val LEGACY_PERMISSIONS: Array<String> = arrayOf(
            Manifest.permission.READ_EXTERNAL_STORAGE,
            Manifest.permission.WRITE_EXTERNAL_STORAGE,
        )
    }
}
