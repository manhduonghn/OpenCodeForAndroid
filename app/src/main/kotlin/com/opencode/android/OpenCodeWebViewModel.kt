package com.opencode.android

import androidx.lifecycle.ViewModel

/**
 * Retained UI state of [OpenCodeWebActivity] across configuration changes.
 *
 * The chat is native, so this no longer owns a WebView, a document-start script or a pairing
 * cookie. It only keeps the flags and the destination that must survive a rotation: whether the
 * chat was opened, which server generation it belongs to, and the session the notification (or a
 * previous instance) asked to open.
 */
class OpenCodeWebViewModel : ViewModel() {

    /** True once the native chat was opened successfully. */
    @Volatile
    var webReady = false

    /** True while the chat is showing the reconnect screen after a transport failure. */
    @Volatile
    var transportDown = false

    /** True once the chat knows the server route it is showing. */
    @Volatile
    var routeReported = false

    /** True once the native chat of this activity was opened, it survives a rotation. */
    var pageLoaded = false

    /**
     * True while the terminal panel is open. Keeping it here means a day/night switch, which
     * recreates the activity, reopens the same terminal instead of dropping the user back into
     * the chat, and the new palette is picked up by the fresh [TerminalScreen].
     */
    var terminalVisible = false

    /**
     * Session that has to be opened after the server is ready. It lives here, not in the
     * activity, so a rotation during boot does not lose the session the user picked.
     */
    var pendingSessionId: String? = null

    /** True when a launcher shortcut asked for a fresh session once the server is ready. */
    var pendingNewSession = false

    /** Text handed over by an Android share target, consumed when the chat opens. */
    var pendingShareText: String? = null

    /**
     * [OpenCodeService.serverGeneration] of the server the chat is connected to. When the server
     * is replaced while the app is in the background (watchdog, restart, another app start), the
     * password is reloaded and the chat reconnects to the new generation.
     */
    var pairedServerGeneration = 0
}
