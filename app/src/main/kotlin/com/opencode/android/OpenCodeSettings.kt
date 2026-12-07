package com.opencode.android

import android.content.Context
import java.io.File
import org.json.JSONArray
import org.json.JSONObject

/** Minimum delay between two battery-exemption prompts. */
internal const val BATTERY_PROMPT_COOLDOWN_MS = 24L * 60 * 60 * 1000

/**
 * Pure cooldown decision, separated from [Context] so it can be unit tested without Android.
 * An install that never got a timestamp (older versions) is treated as due immediately.
 */
internal fun shouldOfferBatteryPrompt(shown: Boolean, lastMs: Long, nowMs: Long): Boolean =
    !shown || lastMs <= 0L || nowMs - lastMs >= BATTERY_PROMPT_COOLDOWN_MS

/** A session is unread when it changed after the last read watermark and is not open now. */
internal fun sessionUnread(updated: Long, readAt: Long, open: Boolean): Boolean =
    !open && updated > 0L && updated > readAt

/**
 * Preferences of the settings screen.
 *
 * Every value lives in [AppPreferences], the one versioned store. The getters keep the same key
 * names the older Java implementation used, so the one-time migration preserves the choice of the
 * wake lock and the last Files directory.
 */
object OpenCodeSettings {

    private const val KEY_SERVER_PASSWORD = "server_password"
    private const val KEY_WAKE_LOCK = "wake_lock"
    private const val KEY_BOOT_START = "boot_start"
    private const val KEY_WATCHDOG = "watchdog"
    private const val KEY_USER_STOPPED = "user_stopped"
    private const val KEY_AUTO_UPDATE = "auto_update_check"
    private const val KEY_LAST_FILES = "files_last_dir"
    private const val KEY_GIT_AUTO_COMMIT = "git_auto_commit"
    private const val KEY_LAST_SESSION = "last_session_id"
    private const val KEY_BATTERY_PROMPT_SHOWN = "battery_prompt_shown"
    private const val KEY_BATTERY_PROMPT_LAST = "battery_prompt_last_ms"
    private const val KEY_REPO_PATHS = "repo_local_paths"
    private const val KEY_LAST_CLONE_DIR = "clone_last_dir"
    private const val KEY_WORKSPACE_DIR = "workspace_dir"
    private const val KEY_EDITOR_FONT_SIZE = "editor_font_size"
    private const val KEY_TERMINAL_FONT_SIZE = "terminal_font_size"
    private const val KEY_EDITOR_WORD_WRAP = "editor_word_wrap"
    private const val KEY_EDITOR_RECENT = "editor_recent_files"
    private const val KEY_EDITOR_LANGUAGES = "editor_language_overrides"
    private const val KEY_CHAT_DRAFT_PREFIX = "chat_draft_"
    private const val KEY_CHAT_READ_PREFIX = "chat_read_"
    private const val KEY_AUTO_APPROVE_PERMISSIONS = "auto_approve_permissions"

    private fun prefs(context: Context) = AppPreferences.store(context)

    /**
     * The password the local server and the WebView share. Null means the caller must generate
     * and persist one; [OpenCodeBootstrap.getServerPassword] is the only place that does.
     */
    fun serverPassword(context: Context?): String? =
        context?.let { prefs(it).getString(KEY_SERVER_PASSWORD, null) }

    fun setServerPassword(context: Context, password: String) {
        prefs(context).edit().putString(KEY_SERVER_PASSWORD, password).apply()
    }

    /** Whether the foreground service keeps a PARTIAL_WAKE_LOCK while it runs. */
    fun wakeLockEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_WAKE_LOCK, true)

    fun setWakeLockEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_WAKE_LOCK, enabled).apply()
    }

    /**
     * Whether the server is started right after the device boots (or after an app update).
     *
     * Off by default: an app that starts a foreground service on every boot is surprising for
     * users who only open OpenCode now and then.
     */
    fun bootStartEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_BOOT_START, false)

    fun setBootStartEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_BOOT_START, enabled).apply()
    }

    /**
     * Whether the periodic [android.app.job.JobScheduler] watchdog keeps the server alive.
     * It runs every 15 minutes and only starts the service again when the port is closed.
     */
    fun watchdogEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_WATCHDOG, true)

    fun setWatchdogEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_WATCHDOG, enabled).apply()
    }

    /**
     * True after the user pressed **Stop** in the notification. The watchdog must not override an
     * explicit stop; opening the app (or pressing Restart) clears the flag again.
     */
    fun stoppedByUser(context: Context): Boolean = prefs(context).getBoolean(KEY_USER_STOPPED, false)

    fun setStoppedByUser(context: Context, stopped: Boolean) {
        prefs(context).edit().putBoolean(KEY_USER_STOPPED, stopped).apply()
    }

    fun autoUpdateCheck(context: Context): Boolean = prefs(context).getBoolean(KEY_AUTO_UPDATE, true)

    fun setAutoUpdateCheck(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_AUTO_UPDATE, enabled).apply()
    }

    /** The folder the Files screen reopens on, unless it was removed or became unreadable. */
    fun lastFilesDir(context: Context): String? =
        prefs(context).getString(KEY_LAST_FILES, null)?.takeIf { it.isNotEmpty() }

    fun setLastFilesDir(context: Context, path: String) {
        prefs(context).edit().putString(KEY_LAST_FILES, path).apply()
    }

    /** Commit manual edits locally after returning to Files; pushing stays a separate action. */
    fun gitAutoCommit(context: Context): Boolean =
        prefs(context).getBoolean(KEY_GIT_AUTO_COMMIT, false)

    fun setGitAutoCommit(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_GIT_AUTO_COMMIT, enabled).apply()
    }

    /**
     * The chat session that was open when the app was last used. It is kept across a process
     * death so opening the app again continues that chat, like the TUI does; opening the files
     * screen does not clear it.
     */
    fun lastSessionId(context: Context): String? =
        prefs(context).getString(KEY_LAST_SESSION, null)
            ?.trim()
            ?.takeIf { it.startsWith("ses_") }

    fun setLastSessionId(context: Context, id: String) {
        val normalized = id.trim()
        if (!normalized.startsWith("ses_")) return
        prefs(context).edit().putString(KEY_LAST_SESSION, normalized).apply()
    }

    /**
     * When enabled, search and read-only tool permission prompts (websearch/webfetch/read/...) are
     * answered with "once" automatically so the agent can look things up without interrupting the
     * user. Writes and shell commands keep asking.
     */
    fun autoApprovePermissions(context: Context): Boolean =
        prefs(context).getBoolean(KEY_AUTO_APPROVE_PERMISSIONS, false)

    fun setAutoApprovePermissions(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_AUTO_APPROVE_PERMISSIONS, enabled).apply()
    }

    /** The unsent composer text of one session, empty when it has no draft. */
    fun chatDraft(context: Context, sessionID: String?): String {
        val id = sessionID?.trim().orEmpty()
        if (!id.startsWith("ses_")) return ""
        return prefs(context).getString(KEY_CHAT_DRAFT_PREFIX + id, "").orEmpty()
    }

    fun setChatDraft(context: Context, sessionID: String?, text: String) {
        val id = sessionID?.trim().orEmpty()
        if (!id.startsWith("ses_")) return
        val editor = prefs(context).edit()
        if (text.isBlank()) {
            editor.remove(KEY_CHAT_DRAFT_PREFIX + id)
        } else {
            editor.putString(KEY_CHAT_DRAFT_PREFIX + id, text)
        }
        editor.apply()
    }

    /** The newest `time.updated` of a session the user has already opened, 0 when never read. */
    fun chatReadAt(context: Context, sessionID: String?): Long {
        val id = sessionID?.trim().orEmpty()
        if (!id.startsWith("ses_")) return 0L
        return prefs(context).getLong(KEY_CHAT_READ_PREFIX + id, 0L)
    }

    /** Advance the read watermark. A stale refresh must not move it backwards. */
    fun markChatRead(context: Context, sessionID: String?, updated: Long) {
        val id = sessionID?.trim().orEmpty()
        if (!id.startsWith("ses_") || updated <= 0L) return
        if (updated <= chatReadAt(context, id)) return
        prefs(context).edit().putLong(KEY_CHAT_READ_PREFIX + id, updated).apply()
    }

    /** True once the battery exemption was offered. Kept for older installs and the UI. */
    fun batteryPromptShown(context: Context): Boolean =
        prefs(context).getBoolean(KEY_BATTERY_PROMPT_SHOWN, false)

    fun setBatteryPromptShown(context: Context, shown: Boolean) {
        prefs(context).edit().putBoolean(KEY_BATTERY_PROMPT_SHOWN, shown).apply()
    }

    /**
     * Whether the battery prompt should be shown again. The old code asked exactly once, so a user
     * who tapped "later" on a fresh install was never asked again even though the ROM kept killing
     * the server in the background. Keep asking with a cooldown until the exemption is granted.
     */
    fun batteryPromptDue(context: Context, nowMs: Long = System.currentTimeMillis()): Boolean {
        val p = prefs(context)
        return shouldOfferBatteryPrompt(
            shown = p.getBoolean(KEY_BATTERY_PROMPT_SHOWN, false),
            lastMs = p.getLong(KEY_BATTERY_PROMPT_LAST, 0L),
            nowMs = nowMs,
        )
    }

    fun markBatteryPromptShown(context: Context, nowMs: Long = System.currentTimeMillis()) {
        prefs(context).edit()
            .putBoolean(KEY_BATTERY_PROMPT_SHOWN, true)
            .putLong(KEY_BATTERY_PROMPT_LAST, nowMs)
            .apply()
    }

    /**
     * Local checkout of a GitHub repository, keyed by `owner/repo`.
     *
     * The mapping is stored as JSON so cloning the same repository again is detected, and the
     * repository detail can offer "Open folder" and "Git changes" without scanning the device.
     */
    fun repoPath(context: Context, repo: String): String? {
        val raw = prefs(context).getString(KEY_REPO_PATHS, null) ?: return null
        return VersionedJson.decodeObject(raw).optString(repo, "").takeIf { it.isNotEmpty() }
    }

    fun setRepoPath(context: Context, repo: String, path: String) {
        if (repo.isEmpty() || path.isEmpty()) return
        val json = readRepoPaths(context)
        try {
            json.put(repo, path)
            prefs(context).edit().putString(KEY_REPO_PATHS, VersionedJson.encodeObject(json)).apply()
        } catch (e: Exception) {
            // A broken preference must not break the screen.
        }
    }

    fun removeRepoPath(context: Context, repo: String) {
        val json = readRepoPaths(context)
        if (!json.has(repo)) return
        json.remove(repo)
        prefs(context).edit().putString(KEY_REPO_PATHS, VersionedJson.encodeObject(json)).apply()
    }

    private fun readRepoPaths(context: Context): JSONObject =
        VersionedJson.decodeObject(prefs(context).getString(KEY_REPO_PATHS, null))

    /** The folder the previous clone dialog used, falling back to the app HOME. */
    fun lastCloneDir(context: Context): String? =
        prefs(context).getString(KEY_LAST_CLONE_DIR, null)?.takeIf { it.isNotEmpty() }

    fun setLastCloneDir(context: Context, path: String) {
        prefs(context).edit().putString(KEY_LAST_CLONE_DIR, path).apply()
    }

    /**
     * Starting folder of the native terminal. The server process always runs in
     * [RuntimePaths.HOME]; only the terminal follows the folder the user opened from Files. The
     * last browsed folder is a fallback for installs that never opened a chat, and a stale or
     * unreadable path falls back to the app home instead of breaking the launch.
     */
    fun workspaceDir(context: Context): String {
        val prefs = prefs(context)
        val candidates = listOfNotNull(
            prefs.getString(KEY_WORKSPACE_DIR, null),
            lastFilesDir(context),
        )
        return candidates.firstNotNullOfOrNull { path ->
            File(path).takeIf { it.isDirectory && it.canRead() }?.absolutePath
        } ?: RuntimePaths.HOME
    }

    /**
     * Remember the folder the native terminal should start in. The server itself always runs in
     * [RuntimePaths.HOME], and each session carries its own location for the shell and file tools.
     *
     * @return true when the stored path changed. A caller must not restart the running server for
     * this alone.
     */
    fun setWorkspaceDir(context: Context, path: String): Boolean {
        val directory = File(path)
        if (!directory.isDirectory || !directory.canRead()) return false
        val normalized = directory.absolutePath
        if (prefs(context).getString(KEY_WORKSPACE_DIR, null) == normalized) return false
        // The native terminal may be launched right after a project is opened; commit so it
        // cannot observe the old folder.
        prefs(context).edit().putString(KEY_WORKSPACE_DIR, normalized).commit()
        return true
    }

    /* ------------------------------------------------------------------ editor */

    fun editorFontSize(context: Context): Int =
        prefs(context).getInt(KEY_EDITOR_FONT_SIZE, 14).coerceIn(8, 32)

    fun setEditorFontSize(context: Context, size: Int) {
        prefs(context).edit().putInt(KEY_EDITOR_FONT_SIZE, size.coerceIn(8, 32)).apply()
    }

    /** Text size of the native terminal, changed with a pinch or the reset menu action. */
    fun terminalFontSize(context: Context): Float =
        prefs(context).getFloat(KEY_TERMINAL_FONT_SIZE, 13f).coerceIn(7f, 30f)

    fun setTerminalFontSize(context: Context, size: Float) {
        prefs(context).edit().putFloat(KEY_TERMINAL_FONT_SIZE, size.coerceIn(7f, 30f)).apply()
    }

    fun editorWordWrap(context: Context): Boolean =
        prefs(context).getBoolean(KEY_EDITOR_WORD_WRAP, false)

    fun setEditorWordWrap(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_EDITOR_WORD_WRAP, enabled).apply()
    }

    /** Paths of the files opened most recently, newest first, at most 20 entries. */
    fun editorRecentFiles(context: Context): List<String> {
        val raw = prefs(context).getString(KEY_EDITOR_RECENT, null) ?: return emptyList()
        val array = VersionedJson.decodeArray(raw)
        return buildList {
            for (index in 0 until array.length()) {
                val path = array.optString(index, "")
                if (path.isNotEmpty()) add(path)
            }
        }
    }

    fun addEditorRecentFile(context: Context, path: String) {
        if (path.isEmpty()) return
        val recent = editorRecentFiles(context).toMutableList()
        recent.remove(path)
        recent.add(0, path)
        while (recent.size > 20) recent.removeAt(recent.size - 1)
        val array = JSONArray()
        for (item in recent) array.put(item)
        prefs(context).edit()
            .putString(KEY_EDITOR_RECENT, VersionedJson.encodeArray(array))
            .apply()
    }

    fun clearEditorRecentFiles(context: Context) {
        prefs(context).edit().remove(KEY_EDITOR_RECENT).apply()
    }

    fun editorLanguageOverride(context: Context, path: String): String? {
        val raw = prefs(context).getString(KEY_EDITOR_LANGUAGES, null) ?: return null
        return VersionedJson.decodeObject(raw).optString(path, "").takeIf { it.isNotEmpty() }
    }

    fun setEditorLanguageOverride(context: Context, path: String, languageId: String?) {
        if (path.isEmpty()) return
        val json = VersionedJson.decodeObject(
            prefs(context).getString(KEY_EDITOR_LANGUAGES, null),
        )
        try {
            if (languageId.isNullOrEmpty()) json.remove(path) else json.put(path, languageId)
            prefs(context).edit()
                .putString(KEY_EDITOR_LANGUAGES, VersionedJson.encodeObject(json))
                .apply()
        } catch (e: Exception) {
            // A broken preference must not break the editor.
        }
    }
}
