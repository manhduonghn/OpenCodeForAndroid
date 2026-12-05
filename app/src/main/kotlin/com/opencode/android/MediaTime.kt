package com.opencode.android

import java.util.Locale

/**
 * Format a media position/duration for the viewer. Unknown or invalid values read `0:00`, the
 * same way a freshly opened audio file starts. Hours appear only when the clip has any.
 */
internal fun formatMediaTime(milliseconds: Int): String {
    if (milliseconds <= 0) return "0:00"
    val total = milliseconds / 1000
    val hours = total / 3600
    val minutes = (total % 3600) / 60
    val seconds = total % 60
    return if (hours > 0) {
        String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
    } else {
        String.format(Locale.US, "%d:%02d", minutes, seconds)
    }
}
