package com.opencode.android

import android.content.Context
import android.util.Log

/**
 * Owns the local server credential and the active session identity.
 *
 * The UI and service use this to know which session is open and which password belongs to the
 * current server generation. All network calls are blocking; callers use them from a worker thread.
 */
class SessionGateway(
    private val context: Context,
    initialPassword: String,
    private val port: Int = RuntimeContract.DEFAULT_PORT,
) {
    @Volatile
    var password: String = initialPassword
        private set

    @Volatile
    private var session: SessionRef = SessionRef(
        generation = RuntimeStateHolder.state.generation,
        id = currentId(),
    )

    /** The session identity shared by the notification and the reconnect path. */
    fun current(): SessionRef = session

    /**
     * Record a session reported by the UI. Persistence and notification listeners belong to
     * [OpenCodeSessionTracker]; the gateway only keeps the identity in sync.
     */
    fun remember(id: String?) {
        val normalized = id?.trim()?.takeIf { it.startsWith("ses_") }
        if (normalized == null && session.id == null) return
        session = session.copy(id = normalized)
        OpenCodeSessionTracker.attach(context)
        OpenCodeSessionTracker.setActiveSession(normalized)
    }

    /** Rebind the current chat to a new server generation. */
    fun onGenerationChanged(generation: Int): SessionRef {
        session = session.onGenerationChanged(generation)
        return session
    }

    /** Refresh the stored server password (it can change when the app is reinstalled). */
    fun refreshPassword(value: String) {
        if (value.isNotEmpty()) password = value
    }

    /**
     * Re-read the password that the installer wrote to shared preferences.
     */
    fun reloadPassword(): String {
        refreshPassword(OpenCodeBootstrap.getServerPassword(context))
        return password
    }

    /** Health check: server must answer with the credential we will use. */
    fun healthy(secret: String = password): Boolean =
        LoopbackHttp.healthy(port, secret, HEALTH_TIMEOUT_MS)

    /** Verify an arbitrary candidate token. */
    fun verify(secret: String): Boolean = healthy(secret)

    private fun currentId(): String? =
        OpenCodeSessionTracker.activeSessionId ?: OpenCodeSettings.lastSessionId(context)

    companion object {
        private const val TAG = "OpenCodeGateway"
        /** Loopback only: the runtime never listens on another interface. */
        const val HOST = "127.0.0.1"
        private const val HEALTH_TIMEOUT_MS = 1500
    }
}
