package com.opencode.android

/**
 * Transcript state kept in [OpenCodeUiState] while the activity is recreated.
 *
 * A day/night switch recreates [OpenCodeWebActivity] because its palette comes from the
 * resources. Without this store the fresh [ChatScreen] would open empty and spend a network
 * round trip painting the conversation again, which looked like a reload. The fields hold only
 * plain model data (no Views), so they are safe to outlive the old screen: [ChatScreen] writes
 * them in [ChatScreen.pause] / [ChatScreen.release] and reads them back in its constructor.
 */
class ChatRetainedState {

    /** False until a real screen wrote the store, so a freshly opened chat is not repainted. */
    var saved = false

    var session: ChatSession? = null
    var sessions: List<ChatSession> = emptyList()

    var latestRows: List<ChatRow> = emptyList()
    var olderRows: List<ChatRow> = emptyList()
    var olderCursor: String? = null

    var pendingPermissions: List<PermissionRequest> = emptyList()
    var pendingForms: List<FormRequest> = emptyList()
    var pendingInputs: List<PendingInput> = emptyList()
    var familyIds: Set<String> = emptySet()

    /** Parent transcripts visited from a subagent chat, so Back keeps the same history. */
    var sessionStack: List<String> = emptyList()

    /** Unsent composer text and the session it belongs to; it may differ from [session]. */
    var composerSessionId: String? = null
    var composerText: String = ""

    var stickToBottom: Boolean = true
    var anchorKey: String? = null
    var anchorOffset: Int = 0

    /** Expanded reasoning/tool rows, so reopening the screen does not collapse them. */
    var expansion: Set<String> = emptySet()

    var connected: Boolean = false
    var everConnected: Boolean = false
    var optimisticRunning: Boolean = false
    var sentAt: Long = 0L

    /** True only when a blank transcript was waiting for its first read; rows never need it. */
    var loading: Boolean = false
}
