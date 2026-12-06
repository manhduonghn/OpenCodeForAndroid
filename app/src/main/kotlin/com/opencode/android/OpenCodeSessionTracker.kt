package com.opencode.android

import android.content.Context
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The chat session that is currently open in the app.
 *
 * The server's global event stream does not expose which session the user is viewing.
 * The chat UI reports the active session here so the foreground service can name the right
 * session in notifications. The value lives in the app process.
 */
object OpenCodeSessionTracker {

    fun interface Listener {
        fun onActiveSessionChanged(id: String?)
    }

    @Volatile
    var activeSessionId: String? = null
        private set

    /** Title of the session the last time the UI or the service saw it. */
    @Volatile
    var activeSessionTitle: String = ""
        private set

    /**
     * True while the native chat transcript is actually on screen and the activity is resumed.
     * The service uses it to suppress a result notification for the chat the user is already
     * watching. It lives in the app process next to [activeSessionId].
     */
    @Volatile
    var chatVisible: Boolean = false
        private set

    /** Record whether the chat transcript is visible; called by [ChatScreen]'s lifecycle. */
    fun setChatVisible(visible: Boolean) {
        chatVisible = visible
    }

    private val listeners = CopyOnWriteArrayList<Listener>()

    /** Application context used to persist the last session, set by [attach]. */
    @Volatile
    private var appContext: Context? = null

    /**
     * Connect the tracker to preferences so the active session survives process death.
     */
    fun attach(context: Context) {
        appContext = context.applicationContext
    }

    /**
     * Record the session of the current screen. A null or empty id means that no chat session is
     * open.
     */
    fun setActiveSession(id: String?, title: String? = null) {
        val normalized = id?.trim()?.takeIf { it.isNotEmpty() && it.startsWith("ses_") }
        val changed = normalized != activeSessionId
        activeSessionId = normalized
        if (normalized != null) {
            val cleanTitle = title?.trim()?.takeIf { it.isNotEmpty() }
            if (cleanTitle != null) activeSessionTitle = cleanTitle
            val ctx = appContext
            if (ctx != null) OpenCodeSettings.setLastSessionId(ctx, normalized)
        } else if (changed) {
            activeSessionTitle = ""
        }
        if (changed) {
            listeners.forEach { listener ->
                try {
                    listener.onActiveSessionChanged(normalized)
                } catch (e: Exception) {
                    // A listener must never break session tracking.
                }
            }
        }
    }

    fun addListener(listener: Listener) {
        listeners.add(listener)
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }
}
