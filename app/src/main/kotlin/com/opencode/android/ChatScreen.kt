package com.opencode.android

import android.app.Activity
import android.app.Dialog
import android.Manifest
import android.animation.ObjectAnimator
import android.content.ClipData
import android.content.DialogInterface
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.provider.OpenableColumns
import android.speech.RecognizerIntent
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.widget.AppCompatImageButton
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.widget.ImageViewCompat
import androidx.recyclerview.widget.DefaultItemAnimator
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.WeakHashMap
import java.util.concurrent.Executors

/**
 * Native OpenCode chat.
 *
 * A session drawer, a live transcript, rich tool cards, pending permissions/forms and a composer,
 * all built from ordinary Android Views and backed by the local OpenCode server.
 *
 * All HTTP work happens on [executor]; the SSE subscription calls back from its own thread and is
 * bounced to the main thread. A transcript replay is deliberately coarse: an event schedules one
 * debounced read of the current session, so a missed delta frame never corrupts the screen.
 */
class ChatScreen(
    private val activity: Activity,
    private val container: ViewGroup,
    private val retained: ChatRetainedState,
    private val listener: Listener,
) {

    interface Listener {
        fun onSessionChanged(id: String, directory: String)
        fun onOpenPath(path: String)
        fun onShowSnack(message: String)
        /** Open the native file browser above the chat. */
        fun onOpenFiles()
        /** Open the changed-files destination for the current workspace. */
        fun onOpenChangedFiles()
        /** Open the GitHub destination. */
        fun onOpenGitHub()
        /** Open the native terminal above the chat. */
        fun onOpenTerminal()
        /** Open the settings destination. */
        fun onOpenSettings()
        /** Start or stop the local OpenCode server. */
        fun onSetServerRunning(running: Boolean)
    }

    private val handler = android.os.Handler(android.os.Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor()

    private val root = FrameLayout(activity)
    private val column = LinearLayout(activity)
    private val titleView = TextView(activity)
    private val subtitleView = TextView(activity)
    private val statusBanner = TextView(activity)
    private val transcript = RecyclerView(activity)
    private val emptyView = LinearLayout(activity)
    private val emptyTitle = TextView(activity)
    private val emptyHint = TextView(activity)
    private val emptyProgress = ProgressBar(activity)
    private val composer = EditText(activity)
    private val requestDock = LinearLayout(activity)
    private val suggestionsPanel = LinearLayout(activity)
    private val sendButton = MaterialButton(activity)
    private val stopButton = MaterialButton(activity)
    private val modelChip = ComposerChip(
        activity,
        R.drawable.ic_model,
        "Mô hình",
        ChatUi.primary(activity),
        ChatUi.withAlpha(ChatUi.primary(activity), 0x1F),
    )
    private val agentChip = ComposerChip(
        activity,
        R.drawable.ic_agent,
        "Tác nhân",
        ChatUi.secondary(activity),
        ChatUi.withAlpha(ChatUi.secondary(activity), 0x1F),
    )
    private val navButton = AppCompatImageButton(activity)
    private val newChatButton = AppCompatImageButton(activity)
    private val overflowButton = AppCompatImageButton(activity)
    /** Parents to return to when a child (subagent) transcript was opened in place. */
    private val sessionStack = ArrayDeque<String>()
    private val attachmentsScroll = HorizontalScrollView(activity)
    private val attachmentsRow = LinearLayout(activity)
    private val jumpButton = MaterialButton(activity)
    private val shellPill = ShellActivityPill(activity) { openShellOutput() }
    private var shellSheet: ShellOutputSheet? = null
    private val pendingAttachments = ArrayList<PendingAttachment>()
    private val attachmentLauncher = (activity as? androidx.activity.ComponentActivity)?.let { component ->
        component.activityResultRegistry.register(
            "opencode-chat-attachments",
            component,
            ActivityResultContracts.GetMultipleContents(),
        ) { uris -> addAttachments(uris) }
    }
    private val micButton = AppCompatImageButton(activity)
    private val dictationBar = LinearLayout(activity)
    private val dictationWave = DictationWaveView(activity)
    private val dictationLabel = TextView(activity)
    private val dictationDone = MaterialButton(activity)
    private var micPulse: ObjectAnimator? = null
    private var dictation: DictationSession? = null
    private var dictating = false
    private var dictationToken = 0
    /** The inline recognizer was unavailable and the system voice-input activity took over. */
    private var dictationFallback = false
    private val micPermissionLauncher =
        (activity as? androidx.activity.ComponentActivity)?.let { component ->
            component.activityResultRegistry.register(
                "opencode-chat-mic",
                component,
                ActivityResultContracts.RequestPermission(),
            ) { granted ->
                if (granted) {
                    startDictation()
                } else {
                    listener.onShowSnack("Cần quyền micro để nhập bằng giọng nói.")
                }
            }
        }
    /** Fallback path when the inline recognizer is missing: the system voice-input activity. */
    private val speechIntentLauncher =
        (activity as? androidx.activity.ComponentActivity)?.let { component ->
            component.activityResultRegistry.register(
                "opencode-chat-speech",
                component,
                ActivityResultContracts.StartActivityForResult(),
            ) { result ->
                if (result.resultCode != Activity.RESULT_OK) return@register
                val spoken = result.data
                    ?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
                    ?.firstOrNull()
                    ?.trim()
                    .orEmpty()
                if (spoken.isEmpty()) return@register
                val merged = dictationText(composer.text?.toString().orEmpty(), spoken)
                composer.setText(merged)
                composer.setSelection(merged.length)
                updateSendState()
            }
        }

    private val drawerScrim = View(activity)
    private val drawer = LinearLayout(activity)
    private val drawerSearch = EditText(activity)
    private val drawerStatus = TextView(activity)
    private val drawerServerDot = View(activity)
    private val drawerServerLabel = TextView(activity)
    private val drawerServerSwitch = MaterialSwitch(activity)
    private val drawerList = RecyclerView(activity)
    private val drawerEmpty = TextView(activity)
    private val sessionAdapter = SessionListAdapter(activity) { picked ->
        closeDrawer()
        openSession(picked.id)
    }
    private var drawerOpen = false
    private var drawerQuery = ""
    private var drawerLoading = false

    /** Optimistic drawer switch position while start/stop propagates through the supervisor. */
    private var pendingServerToggle: Boolean? = null

    /** Permission ids already answered by the auto-approve setting, so a slow server is asked once. */
    private val autoApprovedPermissions = HashSet<String>()

    /** Tool actions the auto-approve setting may answer without showing a prompt. */
    private val autoApproveActions = setOf(
        "webfetch", "web_fetch", "websearch", "web_search", "google_search", "search_web",
        "http", "curl", "fetch", "webopen", "open_url",
        "read", "view", "cat", "read_file", "list", "ls", "dir", "list_files",
        "glob", "find", "grep", "ripgrep", "codesearch", "search_code", "search",
    )

    private val adapter = ChatAdapter(activity, object : ChatAdapter.Listener {
        override fun onPermission(request: PermissionRequest, decision: String) =
            replyPermission(request, decision)

        override fun onForm(request: FormRequest) = showForm(request)

        override fun onFormAnswer(request: FormRequest, answer: JSONObject) =
            submitForm(request, answer)

        override fun onDismissForm(request: FormRequest) = dismissForm(request)

        override fun onOpenPath(path: String) = openPath(path)
        override fun onOpenSession(id: String) = openChildSession(id)

        override fun onCopied(message: String) = listener.onShowSnack(message)

        override fun onRetry() = resendLastPrompt()
    })

    private var client: ChatClient? = null
    private var port = 0
    private var secret = ""
    private var stream: ChatEventStream? = null
    private var released = false
    private var paused = false

    private var session: ChatSession? = null
    private var sessions: List<ChatSession> = emptyList()
    private var latestRows: List<ChatRow> = emptyList()
    private var olderRows: List<ChatRow> = emptyList()
    private var olderCursor: String? = null
    private var pendingPermissions: List<PermissionRequest> = emptyList()
    private var pendingForms: List<FormRequest> = emptyList()
    /** Form ids whose reply/dismiss is in flight, so a second tap cannot post twice. */
    private val respondingForms = HashSet<String>()
    /** Prompts the server admitted while the run was live, still waiting in the inbox. */
    private var pendingInputs: List<PendingInput> = emptyList()
    /** The open session plus its subagents; their requests belong in this transcript too. */
    private var familyIds: Set<String> = emptySet()
    /** Session whose unsent composer text is currently in [composer]. */
    private var composerSessionId: String? = null
    /** Slash commands cached for [commandDirectory]; they are directory-sensitive. */
    private var commandDirectory: String? = null
    private var commandCatalog: List<ChatClient.CommandOption> = emptyList()
    private var loadingCommands = false
    /** Subagents and skills cached for [mentionDirectory]; file results are query-sensitive. */
    private var mentionDirectory: String? = null
    private var agentCatalog: List<ChatClient.AgentOption> = emptyList()
    private var skillCatalog: List<ChatClient.SkillOption> = emptyList()
    private var loadingMentionCatalog = false
    /**
     * Models and primary agents for the open session's directory. The composer chips use the
     * catalog to show the server's proper names instead of the raw ids stored on the session.
     */
    private var composerCatalogDirectory: String? = null
    private var composerCatalogLoading: String? = null
    private var composerModels: List<ChatClient.ModelOption> = emptyList()
    private var composerDefaultModel: ChatClient.ModelOption? = null
    private var composerAgents: List<ChatClient.AgentOption> = emptyList()
    /** `@` file suggestions keyed by directory + query, so typing back over a prefix is instant. */
    private val fileSuggestionCache = HashMap<String, List<ChatClient.FileOption>>()
    private var suggestionRequest = 0
    /** Chosen `@path` tokens that should be sent as structured file mentions. */
    private val fileMentions = LinkedHashMap<String, ChatClient.FileOption>()
    /** Chosen `@agent` / `@skill` tokens, sent as their own structured mention arrays. */
    private val agentMentions = LinkedHashMap<String, ChatClient.AgentOption>()
    private val skillMentions = LinkedHashMap<String, ChatClient.SkillOption>()
    private var chosenCommand: String? = null
    /** Text from an Android share target, applied to the composer of the session it creates. */
    private var pendingComposerText: String? = null

    private data class Suggestion(
        val title: String,
        val subtitle: String?,
        val replace: String,
        val file: ChatClient.FileOption? = null,
        val command: String? = null,
        val agent: ChatClient.AgentOption? = null,
        val skill: ChatClient.SkillOption? = null,
    )

    private var connected = false
    private var everConnected = false
    private var loading = false
    private var refreshing = false
    private var loadingEarlier = false
    private var optimisticRunning = false
    private var sentAt = 0L
    private var requestToken = 0
    private var stickToBottom = true
    private var programmaticScroll = false
    /** Token so a scroll queued for an older transcript row cannot win over a newer one. */
    private var bottomScrollToken = 0
    private var headerRendered = false
    private var renderedSessionId: String? = null
    private var sendReady = true
    private var screenAwake = false
    /** Last visibility target of the floating jump button, so scroll events don't restart its fade. */
    private var jumpVisible = false
    /** Whether the status banner is currently shown; it animates on its own, without the chat. */
    private var bannerVisible = false
    /** Content signature of the pending-request dock; an unchanged render keeps its views. */
    private var requestDockSignature: String? = null
    /**
     * The visibility each control was last faded towards.
     *
     * Rendering runs several times a second while a reply streams. Restarting an un-changed fade on
     * every pass kept the stop button (180 ms fade) permanently half transparent, which read as a
     * blinking control. Only a genuine target change starts a new animation.
     */
    private val fadeTargets = WeakHashMap<View, Boolean>()

    private var refreshPending = false
    private val refreshRunnable = Runnable {
        refreshPending = false
        refreshInternal()
    }

    /**
     * Tool rows projected from the live event stream, keyed by their transcript key. REST remains
     * the durable transcript; this overlay only wins while its event is ahead of the last read.
     */
    private val liveTools = LinkedHashMap<String, ToolCallData>()

    /** One capture follower per running shell tool, so output keeps arriving between events. */
    private val shellFollowers = HashMap<String, ShellFollower>()

    /** Shells whose capture already ended, so a stale `running` metadata can't restart them. */
    private val finishedShells = HashSet<String>()
    private var liveRenderPending = false
    private val liveRenderRunnable = Runnable {
        liveRenderPending = false
        render()
    }

    private val sessionListRunnable = Runnable {
        // An event for another session only needs the drawer's cached list to stay warm; it must
        // never switch the transcript away from the session the user is reading.
        val active = client ?: return@Runnable
        background {
            val list = runCatching { active.sessions() }.getOrDefault(emptyList())
            post {
                if (released) return@post
                sessions = list
                // Keep the open drawer's running/unread markers current; a closed drawer only
                // holds the cached list until openDrawer() refreshes it.
                if (drawerOpen) updateDrawerSessions()
            }
        }
    }

    /** Repaint the drawer's server badge whenever the supervisor changes phase. */
    private val runtimeListener: (RuntimeState) -> Unit = {
        post {
            if (released) return@post
            updateServerStatus()
        }
    }

    init {
        buildUi()
        container.addView(
            root,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        root.visibility = View.GONE
        restoreRetainedState()
        RuntimeStateHolder.addListener(runtimeListener)
    }

    // ------------------------------------------------------------------ public API

    /** Attach to a server and open [targetSession], the last session, or a fresh transcript. */
    fun show(serverPort: Int, serverSecret: String, targetSession: String? = null) {
        if (released) return
        root.visibility = View.VISIBLE
        reportChatVisible()
        val validSecret = serverSecret.ifBlank { secret }
        if (client == null || port != serverPort || secret != validSecret) {
            // A replaced server has a new port/password: the old subscription would keep talking
            // to the previous process, so drop it before the new client subscribes.
            stopStream()
            clearLiveTools()
            port = serverPort
            secret = validSecret
            client = ChatClient(serverPort, validSecret)
        }
        // The stream may have been stopped by hide()/pause(): show() is the moment the chat is
        // back on screen, so make sure the live events are subscribed again.
        startStream()
        if (targetSession != null && targetSession != session?.id) {
            openSession(targetSession)
        } else if (session == null) {
            loading = true
            render()
            loadSessions(targetSession)
        } else {
            scheduleRefresh(0)
        }
    }

    fun hide() {
        closeDrawer()
        root.visibility = View.GONE
        reportChatVisible()
        cancelDictation()
        updateScreenAwake(false)
        stopStream()
        stopShellFollowers()
        dismissShellSheet()
    }

    fun pause() {
        paused = true
        saveDraft()
        saveRetainedState()
        reportChatVisible()
        cancelDictation()
        updateScreenAwake(false)
        stopStream()
        stopShellFollowers()
        dismissShellSheet()
    }

    fun resume() {
        paused = false
        reportChatVisible()
        if (root.visibility == View.VISIBLE) {
            startStream()
            if (session == null) loadSessions(null) else scheduleRefresh(0)
        }
    }

    fun reload() {
        val current = session?.id
        if (current == null) loadSessions(null) else loadSessions(current)
    }

    fun openSession(id: String, keepStack: Boolean = false) {
        val clean = id.trim()
        if (!clean.startsWith("ses_")) return
        val active = client ?: return
        if (!keepStack) sessionStack.clear()
        dismissShellSheet()
        // A notification tap can open a session while the chat is hidden behind another screen;
        // make sure the transcript is the visible layer and its live events are subscribed.
        root.visibility = View.VISIBLE
        reportChatVisible()
        startStream()
        if (clean == session?.id && latestRows.isNotEmpty()) {
            scheduleRefresh(0)
            return
        }
        saveDraft()
        cancelDictation()
        requestToken++
        val token = requestToken
        clearLiveTools()
        // Any scroll queued for the previous transcript must not land on this one.
        bottomScrollToken++
        familyIds = setOf(clean)
        loading = true
        render()
        background {
            val info = active.session(clean)
            val page = active.messages(clean)
            val permissions = runCatching { active.permissions(info.directory) }.getOrDefault(emptyList())
            val forms = runCatching { active.forms(info.directory) }.getOrDefault(emptyList())
            val inbox = runCatching { active.pendingInputs(clean) }.getOrDefault(emptyList())
            val runningNow = runCatching { clean in active.activeSessionIds() }
                .getOrDefault(info.running)
            val family = sessionFamily(active, clean, permissions, forms)
            val visiblePermissions =
                filterAutoApprovedPermissions(active, permissions.filter { it.sessionID in family })
            post {
                if (released || token != requestToken) return@post
                // Events for the session being left may have arrived while this page loaded.
                clearLiveTools()
                session = info.copy(active = runningNow)
                reportChatVisible()
                OpenCodeSettings.markChatRead(activity, info.id, info.updated)
                latestRows = page.rows
                olderRows = emptyList()
                olderCursor = page.nextCursor
                familyIds = family
                restoreDraft(clean)
                pendingPermissions = visiblePermissions
                pendingForms = forms.filter { it.sessionID in family || it.sessionID == "global" }
                pendingInputs = inbox
                loading = false
                connected = true
                everConnected = true
                optimisticRunning = runningNow
                syncShellFollowers()
                listener.onSessionChanged(info.id, info.directory)
                render(scroll = true)
                // A slow poll is the fallback when the SSE stream misses frames: keep the
                // transcript moving until the run settles.
                if (runningNow) scheduleRefresh(1_500)
            }
        }
    }

    /** Opens a subagent transcript in place, remembering the parent for the header back button. */
    private fun openChildSession(id: String) {
        val current = session?.id
        if (current == null || current == id) return
        if (sessionStack.lastOrNull() != current) sessionStack.addLast(current)
        openSession(id, keepStack = true)
    }

    private fun goBackSession() {
        val previous = sessionStack.removeLastOrNull() ?: return
        openSession(previous, keepStack = true)
    }

    fun currentSessionId(): String? = session?.id

    /**
     * Publish the visibility of the transcript to [OpenCodeSessionTracker] so the foreground
     * service can suppress a result notification for the chat the user is looking at, and clear
     * the notification of a session that just became visible.
     */
    private fun reportChatVisible() {
        val visible = !released && !paused && root.visibility == View.VISIBLE
        OpenCodeSessionTracker.setChatVisible(visible)
        if (visible) session?.id?.let {
            ChatNotificationCenter.dismiss(activity, it)
            ChatNotificationCenter.dismissAttentionForSession(activity, it)
        }
    }

    /**
     * Handles the chat's own back stack before the activity leaves the app.
     *
     * The drawer and a child-subagent transcript are both screens layered over the chat, so back
     * has to dismiss them in that order instead of closing the activity behind an open panel.
     */
    fun onBackPressed(): Boolean {
        if (root.visibility != View.VISIBLE) return false
        if (drawerOpen) {
            closeDrawer()
            return true
        }
        if (sessionStack.isNotEmpty()) {
            goBackSession()
            return true
        }
        return false
    }

    /** Starts a fresh session on request from a launcher shortcut. */
    fun newSession() {
        if (client == null) return
        createNewSession()
    }

    /** Starts a fresh session seeded with text handed over by an Android share target. */
    fun shareText(text: String) {
        val clean = text.trim()
        if (clean.isEmpty() || client == null) return
        pendingComposerText = clean
        createNewSession()
    }

    fun release() {
        if (released) return
        saveDraft()
        saveRetainedState()
        cancelDictation()
        released = true
        RuntimeStateHolder.removeListener(runtimeListener)
        reportChatVisible()
        updateScreenAwake(false)
        handler.removeCallbacksAndMessages(null)
        stopStream()
        clearLiveTools()
        dismissShellSheet()
        attachmentLauncher?.unregister()
        micPermissionLauncher?.unregister()
        speechIntentLauncher?.unregister()
        executor.shutdownNow()
        if (root.parent === container) container.removeView(root)
    }

    // ------------------------------------------------------------------ retained transcript

    /**
     * Paint the transcript the previous activity instance left behind.
     *
     * The ViewModel outlives a configuration change, so a day/night switch can show the same
     * rows, expanded cards and scroll position immediately. [show] still schedules a refresh in
     * the background; the restored copy only removes the empty/downloading flash.
     */
    private fun restoreRetainedState() {
        if (!retained.saved) return
        session = retained.session
        sessions = retained.sessions
        latestRows = retained.latestRows
        olderRows = retained.olderRows
        olderCursor = retained.olderCursor
        pendingPermissions = retained.pendingPermissions
        pendingForms = retained.pendingForms
        pendingInputs = retained.pendingInputs
        familyIds = retained.familyIds
        sessionStack.clear()
        sessionStack.addAll(retained.sessionStack)
        connected = retained.connected
        everConnected = retained.everConnected
        optimisticRunning = retained.optimisticRunning
        sentAt = retained.sentAt
        stickToBottom = retained.stickToBottom
        // A transcript that was already on screen must not flash the loading banner again. Only
        // keep the spinner when the old screen had nothing to show yet.
        loading = retained.loading && latestRows.isEmpty() && olderRows.isEmpty()
        composerSessionId = retained.composerSessionId
        composer.setText(retained.composerText)
        composer.setSelection(retained.composerText.length)
        adapter.restoreExpansion(retained.expansion)
        updateSendState()

        // The activity owns a fresh gateway after recreation. Re-register the restored session so
        // notifications, the workspace directory and the open chat keep pointing at the same id.
        session?.let { listener.onSessionChanged(it.id, it.directory) }

        if (session == null && latestRows.isEmpty() && olderRows.isEmpty()) return
        render(scroll = retained.stickToBottom)
        if (!retained.stickToBottom) restoreScrollAnchor(retained)
    }

    /**
     * Copy the live transcript into the ViewModel before the activity instance goes away.
     *
     * It runs from [pause] and [release], when the adapter still has its rows and the list still
     * knows which row is on screen. The next [ChatScreen] can then restore the exact position.
     */
    private fun saveRetainedState() {
        retained.saved = true
        retained.session = session
        retained.sessions = sessions
        retained.latestRows = latestRows
        retained.olderRows = olderRows
        retained.olderCursor = olderCursor
        retained.pendingPermissions = pendingPermissions
        retained.pendingForms = pendingForms
        retained.pendingInputs = pendingInputs
        retained.familyIds = familyIds
        retained.sessionStack = sessionStack.toList()
        retained.composerSessionId = composerSessionId
        retained.composerText = composer.text?.toString().orEmpty()
        retained.stickToBottom = stickToBottom
        retained.expansion = adapter.expansionState()
        retained.connected = connected
        retained.everConnected = everConnected
        retained.optimisticRunning = optimisticRunning
        retained.sentAt = sentAt
        retained.loading = loading

        val manager = transcript.layoutManager as? LinearLayoutManager
        val first = manager?.findFirstVisibleItemPosition() ?: -1
        if (first >= 0 && first < adapter.itemCount) {
            val row = manager?.findViewByPosition(first)
            retained.anchorKey = adapter.rowKeyAt(first)
            // Keep the same pixel offset inside the row, not just the position: a long assistant
            // bubble would otherwise jump to its top when the transcript is painted again.
            retained.anchorOffset = if (row != null) row.top - transcript.paddingTop else 0
        } else {
            retained.anchorKey = null
            retained.anchorOffset = 0
        }
    }

    /** Position the first visible row of the saved transcript at its old offset. */
    private fun restoreScrollAnchor(state: ChatRetainedState) {
        val key = state.anchorKey ?: return
        val position = adapter.positionOfKey(key)
        if (position < 0) return
        runAfterLayout(transcript) {
            if (released) return@runAfterLayout
            (transcript.layoutManager as? LinearLayoutManager)
                ?.scrollToPositionWithOffset(position, state.anchorOffset)
        }
    }

    // ------------------------------------------------------------------ UI construction

    private fun buildUi() {
        val surface = MaterialColors.getColor(
            activity,
            com.google.android.material.R.attr.colorSurface,
            ContextCompat.getColor(activity, R.color.oc_surface),
        )
        root.setBackgroundColor(surface)
        column.orientation = LinearLayout.VERTICAL
        column.setBackgroundColor(surface)
        column.addView(buildTopBar())

        statusBanner.visibility = View.GONE
        statusBanner.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12f)
        statusBanner.setTextColor(ContextCompat.getColor(activity, R.color.oc_warning))
        statusBanner.setBackgroundColor(ContextCompat.getColor(activity, R.color.oc_warning_container))
        statusBanner.setPadding(dp(16), dp(6), dp(16), dp(6))
        column.addView(statusBanner)

        val transcriptFrame = FrameLayout(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
        }
        transcript.setBackgroundColor(Color.TRANSPARENT)
        transcript.layoutManager = LinearLayoutManager(activity).apply { stackFromEnd = false }
        transcript.adapter = adapter
        // The transcript frame is always the full viewport, so adapter changes never alter the
        // RecyclerView's own size. Keeping a few extra holders also avoids rebuilding a paragraph
        // when the reader scrolls one row out and back while a reply streams.
        transcript.setHasFixedSize(true)
        transcript.setItemViewCacheSize(6)
        // New rows fade in. Change animations stay off: a streaming delta rebinds a row every few
        // hundred milliseconds, and a cross-fade there would make the transcript flicker.
        transcript.itemAnimator = DefaultItemAnimator().apply {
            supportsChangeAnimations = false
            addDuration = 220L
            removeDuration = 140L
            moveDuration = 220L
        }
        transcript.setPadding(dp(12), dp(6), dp(12), dp(12))
        transcript.clipToPadding = false
        transcript.overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
        transcript.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                val manager = recyclerView.layoutManager as? LinearLayoutManager ?: return
                if (adapter.itemCount == 0) return
                val last = manager.findLastCompletelyVisibleItemPosition()
                val nearBottom = last >= adapter.itemCount - 2 ||
                    !recyclerView.canScrollVertically(1)
                // A streaming reply grows while it is being laid out. That layout also dispatches
                // onScrolled even though the reader never moved, so only a real gesture (drag or
                // fling) may turn following off: otherwise a long answer would stop at the first
                // line and leave every later update below the fold.
                val gesture = !programmaticScroll &&
                    (recyclerView.scrollState == RecyclerView.SCROLL_STATE_DRAGGING ||
                        recyclerView.scrollState == RecyclerView.SCROLL_STATE_SETTLING)
                if (gesture) {
                    stickToBottom = nearBottom
                } else if (programmaticScroll && nearBottom &&
                    recyclerView.scrollState != RecyclerView.SCROLL_STATE_SETTLING
                ) {
                    stickToBottom = true
                    programmaticScroll = false
                }
                updateJumpButton()
                // Endless history: while the finger moves up, fetch the next page before the top
                // row is reached. The transcript fills itself in instead of showing a load button.
                if (dy < 0 && olderCursor != null && !loadingEarlier &&
                    manager.findFirstVisibleItemPosition() <= EARLIER_PREFETCH_ROWS
                ) {
                    loadEarlier()
                }
            }

            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                when (newState) {
                    RecyclerView.SCROLL_STATE_DRAGGING -> {
                        programmaticScroll = false
                        updateJumpButton()
                    }
                    RecyclerView.SCROLL_STATE_IDLE -> {
                        programmaticScroll = false
                        if (!recyclerView.canScrollVertically(1)) {
                            stickToBottom = true
                        }
                        updateJumpButton()
                    }
                }
            }
        })
        transcriptFrame.addView(
            transcript,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        buildEmptyView()
        transcriptFrame.addView(
            emptyView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER,
            ),
        )
        jumpButton.apply {
            icon = ContextCompat.getDrawable(activity, R.drawable.ic_arrow_down)
            iconTint = ColorStateList.valueOf(ChatUi.onSecondaryContainer(activity))
            backgroundTintList = ColorStateList.valueOf(ChatUi.secondaryContainer(activity))
            text = ""
            isAllCaps = false
            minWidth = 0
            minimumWidth = 0
            minimumHeight = 0
            minHeight = 0
            insetTop = 0
            insetBottom = 0
            iconPadding = 0
            iconSize = dp(22)
            iconGravity = MaterialButton.ICON_GRAVITY_TEXT_START
            cornerRadius = dp(22)
            elevation = dp(6).toFloat()
            stateListAnimator = null
            visibility = View.GONE
            contentDescription = "Xuống tin nhắn mới nhất"
            setOnClickListener { scrollToBottom(smooth = true) }
        }
        transcriptFrame.addView(
            jumpButton,
            FrameLayout.LayoutParams(dp(44), dp(44), Gravity.BOTTOM or Gravity.END).apply {
                rightMargin = dp(16)
                bottomMargin = dp(14)
            },
        )
        // Running shells get a floating capsule over the transcript: their row can be grouped or
        // scrolled away, and the command still needs a visible stop.
        transcriptFrame.addView(
            shellPill,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.START,
            ).apply {
                bottomMargin = dp(14)
                leftMargin = dp(16)
            },
        )
        column.addView(transcriptFrame)
        column.addView(buildComposer())
        root.addView(
            column,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        buildDrawer()

        composer.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) =
                updateSendState()

            override fun afterTextChanged(s: android.text.Editable?) {
                chosenCommand = chosenCommand?.takeIf { name ->
                    val text = s?.toString().orEmpty()
                    text == "/$name" || text.startsWith("/$name ")
                }
                updateAutocomplete()
            }
        })
        updateSendState()
        render()
    }

    private fun buildTopBar(): View {
        val bar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), dp(8), dp(6), dp(4))
        }
        navButton.apply {
            styleIconButton(this, R.drawable.ic_menu, "Mở danh sách phiên")
            setOnClickListener {
                if (sessionStack.isEmpty()) openDrawer() else goBackSession()
            }
        }
        bar.addView(navButton)

        val titleBlock = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(2), dp(8), dp(2))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { openDrawer() }
        }
        titleView.apply {
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 16f)
            setTextColor(ChatUi.onSurface(activity))
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        subtitleView.apply {
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 11f)
            setTextColor(ChatUi.onSurfaceVariant(activity))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(1), 0, 0)
        }
        titleBlock.addView(titleView)
        titleBlock.addView(subtitleView)
        bar.addView(titleBlock)

        newChatButton.apply {
            styleIconButton(this, R.drawable.ic_note_add, "Cuộc trò chuyện mới")
            setOnClickListener { createNewSession() }
        }
        overflowButton.apply {
            styleIconButton(this, R.drawable.ic_more_vert, "Tuỳ chọn phiên")
            setOnClickListener { showSessionMenu(it) }
        }
        bar.addView(newChatButton)
        bar.addView(overflowButton)
        return bar
    }

    private fun buildEmptyView() {
        emptyView.orientation = LinearLayout.VERTICAL
        emptyView.gravity = Gravity.CENTER
        emptyView.setPadding(dp(28), dp(24), dp(28), dp(24))

        val mark = android.widget.ImageView(activity).apply {
            setImageResource(R.drawable.ic_opencode_mark)
            ImageViewCompat.setImageTintList(this, ColorStateList.valueOf(ChatUi.primary(activity)))
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(44)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
            }
        }
        emptyTitle.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 22f)
        emptyTitle.setTextColor(ChatUi.onSurface(activity))
        emptyTitle.gravity = Gravity.CENTER
        emptyTitle.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        emptyTitle.text = "OpenCode"
        emptyHint.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 13f)
        emptyHint.setTextColor(ChatUi.onSurfaceVariant(activity))
        emptyHint.gravity = Gravity.CENTER
        emptyHint.setPadding(dp(8), dp(6), dp(8), 0)
        emptyHint.text = "Hỏi, lập trình và chạy lệnh trong cùng một cuộc trò chuyện."
        emptyProgress.indeterminateDrawable?.setTint(ChatUi.primary(activity))
        emptyProgress.visibility = View.GONE

        emptyView.addView(mark)
        emptyView.addView(
            emptyTitle,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(10) },
        )
        emptyView.addView(emptyHint)
        emptyView.addView(
            emptyProgress,
            LinearLayout.LayoutParams(dp(28), dp(28)).apply { topMargin = dp(12) },
        )
        listOf(
            "Giải thích dự án này",
            "Tìm lỗi trong mã hiện tại",
            "Viết kiểm thử cho thay đổi gần nhất",
        ).forEach { prompt ->
            emptyView.addView(
                ChatUi.button(activity, prompt).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { topMargin = dp(8) }
                    setOnClickListener {
                        composer.setText(prompt)
                        composer.setSelection(prompt.length)
                        composer.requestFocus()
                    }
                },
            )
        }
    }

    private fun buildComposer(): View {
        val wrap = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(4), dp(8), dp(8))
        }
        requestDock.orientation = LinearLayout.VERTICAL
        requestDock.visibility = View.GONE
        wrap.addView(requestDock)
        suggestionsPanel.orientation = LinearLayout.VERTICAL
        suggestionsPanel.visibility = View.GONE
        wrap.addView(suggestionsPanel)
        val card = ChatUi.card(activity)
        // The upstream dock is a compact rounded rectangle, not a capsule: the corners stay calm
        // around a field that changes height, and the control row reads as one toolbar.
        card.setRadius(dp(12).toFloat())
        card.setCardBackgroundColor(ChatUi.surfaceContainerHigh(activity))
        card.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        )
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(6), dp(6), dp(6), dp(6))
        }

        // Model and agent are icon-only so the whole composer fits on one phone row with the
        // dictation, attach, stop and send buttons. Tapping the icon opens its picker.
        modelChip.apply {
            setValue("Mặc định")
            setAvailable(false)
            setOnClickListener { showModelDialog() }
        }
        agentChip.apply {
            setValue("Mặc định")
            setAvailable(false)
            setOnClickListener { showAgentDialog() }
        }

        composer.apply {
            hint = "Nhắn OpenCode…"
            setTextColor(ChatUi.onSurface(activity))
            setHintTextColor(ChatUi.onSurfaceVariant(activity))
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 15f)
            background = null
            // The field stays a normal multi-line input: it grows only as the text wraps, within
            // the card, and never takes over the toolbar below.
            setPadding(dp(2), dp(8), dp(2), dp(8))
            minLines = 1
            maxLines = 6
            isVerticalScrollBarEnabled = false
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or
                InputType.TYPE_TEXT_FLAG_MULTI_LINE
            overScrollMode = View.OVER_SCROLL_NEVER
            setOnFocusChangeListener { _, hasFocus -> if (hasFocus) scrollToBottom() }
        }
        attachmentsScroll.isHorizontalScrollBarEnabled = false
        attachmentsScroll.visibility = View.GONE
        attachmentsScroll.overScrollMode = View.OVER_SCROLL_NEVER
        attachmentsRow.orientation = LinearLayout.HORIZONTAL
        attachmentsScroll.addView(
            attachmentsRow,
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        content.addView(attachmentsScroll)
        content.addView(composer)

        dictationBar.apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setPadding(dp(2), 0, 0, dp(4))
        }
        dictationWave.layoutParams = LinearLayout.LayoutParams(dp(46), dp(24))
        dictationLabel.apply {
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(ChatUi.primary(activity))
            text = "Đang nghe…"
            setPadding(dp(8), 0, dp(8), 0)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        dictationDone.apply {
            text = "Xong"
            ChatUi.applyPill(activity, this)
            setOnClickListener {
                if (!dictating) return@setOnClickListener
                stopDictation()
            }
        }
        dictationBar.addView(dictationWave)
        dictationBar.addView(dictationLabel)
        dictationBar.addView(dictationDone)
        content.addView(dictationBar)

        val actions = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            // The row gap from the field upstream: 12 dp from the last line to the controls.
            setPadding(0, dp(6), 0, 0)
        }
        stopButton.apply {
            text = null
            isAllCaps = false
            setIconResource(R.drawable.ic_stop)
            iconGravity = MaterialButton.ICON_GRAVITY_TEXT_START
            iconPadding = 0
            iconSize = dp(20)
            iconTint = ColorStateList.valueOf(ChatUi.onSecondaryContainer(activity))
            backgroundTintList = ColorStateList.valueOf(ChatUi.secondaryContainer(activity))
            contentDescription = "Dừng"
            // The upstream dock's filled controls are rounded squares, not circles.
            cornerRadius = dp(10)
            minWidth = 0
            minimumWidth = 0
            minHeight = 0
            minimumHeight = 0
            setInsetTop(0)
            setInsetBottom(0)
            setInsetLeft(0)
            setInsetRight(0)
            setPadding(dp(12), 0, dp(12), 0)
            setOnClickListener { stopRunning() }
        }
        sendButton.apply {
            text = null
            isAllCaps = false
            setIconResource(R.drawable.ic_send)
            iconGravity = MaterialButton.ICON_GRAVITY_TEXT_START
            iconPadding = 0
            iconSize = dp(20)
            iconTint = ColorStateList(
                arrayOf(
                    intArrayOf(-android.R.attr.state_enabled),
                    intArrayOf(),
                ),
                intArrayOf(
                    ChatUi.withAlpha(ChatUi.onSurfaceVariant(activity), 0xB3),
                    ChatUi.onPrimary(activity),
                ),
            )
            backgroundTintList = ColorStateList(
                arrayOf(
                    intArrayOf(-android.R.attr.state_enabled),
                    intArrayOf(),
                ),
                intArrayOf(
                    ChatUi.withAlpha(ChatUi.onSurface(activity), 0x1A),
                    ChatUi.primary(activity),
                ),
            )
            contentDescription = "Gửi tin nhắn"
            cornerRadius = dp(10)
            minWidth = 0
            minimumWidth = 0
            minHeight = 0
            minimumHeight = 0
            setInsetTop(0)
            setInsetBottom(0)
            setInsetLeft(0)
            setInsetRight(0)
            setPadding(dp(12), 0, dp(12), 0)
            setOnClickListener { if (isRunning()) chooseDelivery() else send() }
        }
        micButton.apply {
            styleIconButton(this, R.drawable.ic_mic, "Nhập bằng giọng nói")
            setOnClickListener { toggleDictation() }
        }
        // One toolbar, leading to trailing as the upstream composer: attach, the two context
        // pickers, then the action cluster with Send on the far edge.
        val attachButton = iconButton(R.drawable.ic_file, "Đính kèm tệp") {
            val launcher = attachmentLauncher
            if (launcher == null) {
                listener.onShowSnack("Thiết bị không hỗ trợ chọn tệp.")
            } else {
                launcher.launch("*/*")
            }
        }
        actions.addView(
            attachButton,
            LinearLayout.LayoutParams(dp(44), dp(44)).apply {
                gravity = Gravity.CENTER_VERTICAL
            },
        )
        actions.addView(
            modelChip,
            LinearLayout.LayoutParams(dp(44), dp(44)).apply {
                gravity = Gravity.CENTER_VERTICAL
                marginStart = dp(4)
            },
        )
        actions.addView(
            agentChip,
            LinearLayout.LayoutParams(dp(44), dp(44)).apply {
                gravity = Gravity.CENTER_VERTICAL
                marginStart = dp(4)
            },
        )
        actions.addView(
            View(activity),
            LinearLayout.LayoutParams(0, 1).apply { weight = 1f },
        )
        actions.addView(
            micButton,
            LinearLayout.LayoutParams(dp(44), dp(44)).apply {
                gravity = Gravity.CENTER_VERTICAL
            },
        )
        actions.addView(
            stopButton,
            LinearLayout.LayoutParams(dp(44), dp(44)).apply {
                gravity = Gravity.CENTER_VERTICAL
                marginStart = dp(4)
            },
        )
        actions.addView(
            sendButton,
            LinearLayout.LayoutParams(dp(44), dp(44)).apply {
                gravity = Gravity.CENTER_VERTICAL
                marginStart = dp(4)
            },
        )
        content.addView(actions)
        card.addView(content)
        wrap.addView(card)
        return wrap
    }

    private fun iconButton(icon: Int, description: String, onClick: (View) -> Unit): View =
        AppCompatImageButton(activity).apply {
            styleIconButton(this, icon, description)
            setOnClickListener { view -> onClick(view) }
        }

    private fun styleIconButton(button: AppCompatImageButton, icon: Int, description: String) {
        button.setImageResource(icon)
        button.background = ContextCompat.getDrawable(activity, R.drawable.bg_icon_button)
        ImageViewCompat.setImageTintList(
            button,
            ColorStateList.valueOf(ChatUi.onSurfaceVariant(activity)),
        )
        button.contentDescription = description
        button.setPadding(dp(10), dp(10), dp(10), dp(10))
        button.layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
    }

    // ------------------------------------------------------------------ navigation

    /**
     * The conversation drawer replaces the old session dialog.
     *
     * A dialog over a live transcript is a dead end: it hides the chat, cannot show running/unread
     * state at a glance and has nowhere to put the app's tools. The drawer keeps the conversation
     * visible behind a scrim, lists every session, and puts Files/Terminal/Settings one tap from
     * the composer.
     */
    private fun buildDrawer() {
        drawerScrim.apply {
            setBackgroundColor(0x66000000)
            visibility = View.GONE
            alpha = 0f
            setOnClickListener { closeDrawer() }
        }
        root.addView(
            drawerScrim,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )

        drawer.apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ChatUi.surfaceContainerLow(activity))
            elevation = dp(16).toFloat()
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(drawerWidth(), ViewGroup.LayoutParams.MATCH_PARENT, Gravity.START)
        }

        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(18), dp(16), dp(8), dp(4))
        }
        val mark = android.widget.ImageView(activity).apply {
            setImageResource(R.drawable.ic_opencode_mark)
            ImageViewCompat.setImageTintList(this, ColorStateList.valueOf(ChatUi.primary(activity)))
        }
        header.addView(mark, LinearLayout.LayoutParams(dp(30), dp(30)))
        val heading = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), 0, 0, 0)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        heading.addView(
            ChatUi.text(activity, "OpenCode", 18f, ChatUi.onSurface(activity)).apply {
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            },
        )
        heading.addView(
            ChatUi.text(activity, "Phiên trò chuyện & công cụ", 11f, ChatUi.onSurfaceVariant(activity)),
        )
        header.addView(heading)
        header.addView(iconButton(R.drawable.ic_close, "Đóng danh sách phiên") { closeDrawer() })
        drawer.addView(header)

        val serverRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20), dp(2), dp(12), dp(10))
        }
        drawerServerDot.apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(ChatUi.outline(activity))
            }
            layoutParams = LinearLayout.LayoutParams(dp(10), dp(10)).apply {
                marginEnd = dp(10)
            }
        }
        serverRow.addView(drawerServerDot)
        drawerServerLabel.apply {
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(ChatUi.onSurfaceVariant(activity))
            text = "Máy chủ đang khởi động…"
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        serverRow.addView(drawerServerLabel)
        drawerServerSwitch.apply {
            text = ""
            contentDescription = activity.getString(R.string.opencode_server_toggle)
            isChecked = false
        }
        serverRow.addView(drawerServerSwitch)
        drawer.addView(serverRow)

        drawerStatus.apply {
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 11f)
            setTextColor(ChatUi.onSurfaceVariant(activity))
            setPadding(dp(20), 0, dp(20), dp(8))
            text = "Đang kết nối…"
        }
        drawer.addView(drawerStatus)

        drawerSearch.apply {
            hint = "Tìm cuộc trò chuyện"
            setSingleLine()
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(ChatUi.onSurface(activity))
            setHintTextColor(ChatUi.onSurfaceVariant(activity))
            background = ContextCompat.getDrawable(activity, R.drawable.bg_input)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_search, 0, 0, 0)
            setCompoundDrawablePadding(dp(8))
            androidx.core.widget.TextViewCompat.setCompoundDrawableTintList(
                this,
                ColorStateList.valueOf(ChatUi.onSurfaceVariant(activity)),
            )
        }
        drawer.addView(
            drawerSearch,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                leftMargin = dp(16)
                rightMargin = dp(16)
                bottomMargin = dp(6)
            },
        )
        drawerSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                drawerQuery = s?.toString().orEmpty()
                updateDrawerSessions()
            }

            override fun afterTextChanged(s: Editable?) = Unit
        })



        val listFrame = FrameLayout(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
        }
        drawerList.apply {
            layoutManager = LinearLayoutManager(activity)
            adapter = sessionAdapter
            clipToPadding = false
            setPadding(0, 0, 0, dp(8))
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
        }
        listFrame.addView(
            drawerList,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        drawerEmpty.apply {
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(ChatUi.onSurfaceVariant(activity))
            gravity = Gravity.CENTER
            setPadding(dp(24), dp(24), dp(24), dp(24))
            text = "Chưa có cuộc trò chuyện"
        }
        listFrame.addView(
            drawerEmpty,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER,
            ),
        )
        drawer.addView(listFrame)

        drawer.addView(drawerDivider())
        drawer.addView(
            drawerActionRow(
                R.drawable.ic_folder_open,
                activity.getString(R.string.opencode_nav_files),
                activity.getString(R.string.opencode_nav_files_desc),
            ) {
                closeDrawer()
                listener.onOpenFiles()
            },
        )
        drawer.addView(
            drawerActionRow(
                R.drawable.ic_git_repo,
                activity.getString(R.string.opencode_nav_changes),
                activity.getString(R.string.opencode_nav_changes_desc),
            ) {
                closeDrawer()
                listener.onOpenChangedFiles()
            },
        )
        drawer.addView(
            drawerActionRow(
                R.drawable.ic_github,
                activity.getString(R.string.opencode_nav_github),
                activity.getString(R.string.opencode_nav_github_desc),
            ) {
                closeDrawer()
                listener.onOpenGitHub()
            },
        )
        drawer.addView(
            drawerActionRow(
                R.drawable.ic_terminal,
                activity.getString(R.string.opencode_nav_terminal),
                activity.getString(R.string.opencode_nav_terminal_desc),
            ) {
                closeDrawer()
                listener.onOpenTerminal()
            },
        )
        drawer.addView(
            drawerActionRow(
                R.drawable.ic_settings,
                activity.getString(R.string.opencode_nav_settings),
                activity.getString(R.string.opencode_nav_settings_desc),
            ) {
                closeDrawer()
                listener.onOpenSettings()
            },
        )
        root.addView(drawer)
    }

    private fun drawerWidth(): Int {
        val screen = activity.resources.displayMetrics.widthPixels
        return minOf(dp(340), (screen * 0.9f).toInt())
    }

    /**
     * A drawer or a sheet opened while the composer has focus would otherwise sit behind the
     * keyboard: the drawer's own search field takes focus only when tapped, and the sheet's lower
     * rows must be reachable without a manual back press.
     */
    private fun hideKeyboard() {
        val manager = activity.getSystemService(android.content.Context.INPUT_METHOD_SERVICE)
            as? android.view.inputmethod.InputMethodManager
            ?: return
        manager.hideSoftInputFromWindow(root.windowToken, 0)
    }

    private fun openDrawer() {
        if (drawerOpen) return
        hideKeyboard()
        drawerOpen = true
        val width = drawerWidth()
        drawer.layoutParams = FrameLayout.LayoutParams(
            width,
            ViewGroup.LayoutParams.MATCH_PARENT,
            Gravity.START,
        )
        drawer.translationX = -width.toFloat()
        drawerScrim.visibility = View.VISIBLE
        drawerScrim.alpha = 0f
        drawer.visibility = View.VISIBLE
        drawerScrim.animate().alpha(1f).setDuration(200L).start()
        drawer.animate()
            .translationX(0f)
            .setDuration(240L)
            .setInterpolator(DecelerateInterpolator())
            .start()
        refreshDrawerSessions()
    }

    private fun closeDrawer() {
        if (!drawerOpen) return
        drawerOpen = false
        drawer.animate().cancel()
        drawer.animate()
            .translationX(-drawerWidth().toFloat())
            .setDuration(180L)
            .setInterpolator(DecelerateInterpolator())
            .withEndAction {
                if (!drawerOpen) drawer.visibility = View.GONE
            }
            .start()
        drawerScrim.animate().cancel()
        drawerScrim.animate()
            .alpha(0f)
            .setDuration(160L)
            .withEndAction {
                if (!drawerOpen) drawerScrim.visibility = View.GONE
            }
            .start()
    }

    private fun refreshDrawerSessions() {
        val active = client
        if (active == null) {
            drawerLoading = false
            updateDrawerSessions()
            return
        }
        drawerLoading = true
        drawerStatus.text = "Đang tải cuộc trò chuyện…"
        updateDrawerSessions()
        background {
            val result = runCatching { active.sessions() }
            post {
                if (released) return@post
                drawerLoading = false
                // A stopped server must not wipe the cached list the drawer is still showing.
                if (result.isSuccess) sessions = result.getOrDefault(emptyList())
                updateDrawerSessions()
            }
        }
    }

    private fun updateDrawerSessions() {
        val needle = drawerQuery.trim().lowercase(Locale.getDefault())
        val filtered = if (needle.isEmpty()) {
            sessions
        } else {
            sessions.filter { item ->
                item.displayTitle.lowercase(Locale.getDefault()).contains(needle) ||
                    item.directory.lowercase(Locale.getDefault()).contains(needle)
            }
        }
        sessionAdapter.submit(filtered, session?.id)
        drawerEmpty.visibility =
            if (filtered.isEmpty() && !drawerLoading) View.VISIBLE else View.GONE
        drawerEmpty.text = when {
            drawerLoading -> "Đang tải cuộc trò chuyện…"
            sessions.isEmpty() -> "Chưa có cuộc trò chuyện nào"
            else -> "Không tìm thấy cuộc trò chuyện phù hợp"
        }
        val open = session
        drawerStatus.text = when {
            drawerLoading -> "Đang tải cuộc trò chuyện…"
            open == null && sessions.isEmpty() -> "Chưa có cuộc trò chuyện"
            open == null -> "${sessions.size} cuộc trò chuyện"
            isRunning() -> "● Đang chạy · ${open.displayTitle}"
            else -> "${sessions.size} cuộc trò chuyện · sẵn sàng"
        }
        updateServerStatus()
    }

    /** Reflect the local server state in the drawer header and toggle. */
    private fun updateServerStatus() {
        val state = RuntimeStateHolder.state
        val actualRunning = state.phase == RuntimePhase.HEALTHY ||
            state.phase == RuntimePhase.STARTING ||
            state.phase == RuntimePhase.DEGRADED ||
            state.phase == RuntimePhase.RESTARTING
        // Keep the switch where the user put it until the supervisor reports the new phase.
        val pending = pendingServerToggle
        if (pending != null && pending == actualRunning) pendingServerToggle = null
        val shownRunning = pendingServerToggle ?: actualRunning
        val label = when (state.phase) {
            RuntimePhase.HEALTHY -> activity.getString(R.string.opencode_server_status_running)
            RuntimePhase.STARTING, RuntimePhase.RESTARTING, RuntimePhase.PREPARING ->
                activity.getString(R.string.opencode_server_status_starting)
            RuntimePhase.DEGRADED -> activity.getString(R.string.opencode_server_status_degraded)
            RuntimePhase.STOPPED, RuntimePhase.ABSENT ->
                activity.getString(R.string.opencode_server_status_stopped)
        }
        val dotColor = when (state.phase) {
            RuntimePhase.HEALTHY -> ChatUi.primary(activity)
            RuntimePhase.STARTING, RuntimePhase.RESTARTING, RuntimePhase.PREPARING -> ChatUi.warning(activity)
            RuntimePhase.DEGRADED -> ChatUi.error(activity)
            RuntimePhase.STOPPED, RuntimePhase.ABSENT -> ChatUi.outline(activity)
        }
        drawerServerLabel.text = label
        drawerServerLabel.setTextColor(
            if (shownRunning) ChatUi.onSurface(activity) else ChatUi.onSurfaceVariant(activity),
        )
        (drawerServerDot.background as? GradientDrawable)?.setColor(dotColor)
            ?: run { drawerServerDot.setBackgroundColor(dotColor) }
        drawerServerSwitch.setOnCheckedChangeListener(null)
        drawerServerSwitch.isChecked = shownRunning
        drawerServerSwitch.setOnCheckedChangeListener { _, checked ->
            pendingServerToggle = checked
            listener.onSetServerRunning(checked)
            // A start/stop that never reaches the supervisor must not leave the switch stuck.
            handler.removeCallbacks(serverToggleTimeout)
            handler.postDelayed(serverToggleTimeout, 4_000L)
            updateServerStatus()
        }
    }

    private val serverToggleTimeout = Runnable {
        if (released) return@Runnable
        pendingServerToggle = null
        updateServerStatus()
    }

    /** A full-width row of the drawer. */
    private fun drawerActionRow(
        icon: Int,
        title: String,
        subtitle: String,
        onClick: () -> Unit,
    ): View {
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(18), dp(10), dp(14), dp(10))
            minimumHeight = dp(56)
            isClickable = true
            isFocusable = true
            background = selectableItemBackground()
            setOnClickListener { onClick() }
        }
        val badge = FrameLayout(activity).apply {
            background = ContextCompat.getDrawable(activity, R.drawable.bg_file_icon)
        }
        badge.addView(
            android.widget.ImageView(activity).apply {
                setImageResource(icon)
                ImageViewCompat.setImageTintList(this, ColorStateList.valueOf(ChatUi.primary(activity)))
                setPadding(dp(8), dp(8), dp(8), dp(8))
            },
            FrameLayout.LayoutParams(dp(34), dp(34), Gravity.CENTER),
        )
        row.addView(badge, LinearLayout.LayoutParams(dp(36), dp(36)))
        val texts = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), 0, 0, 0)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        texts.addView(
            ChatUi.text(activity, title, 14f, ChatUi.onSurface(activity)).apply {
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            },
        )
        texts.addView(ChatUi.text(activity, subtitle, 11f, ChatUi.onSurfaceVariant(activity)))
        row.addView(texts)
        return row
    }

    private fun drawerDivider(): View = View(activity).apply {
        setBackgroundColor(ChatUi.outline(activity))
        alpha = 0.35f
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            dp(1),
        ).apply {
            leftMargin = dp(18)
            rightMargin = dp(18)
            topMargin = dp(8)
            bottomMargin = dp(8)
        }
    }

    private fun selectableItemBackground(): android.graphics.drawable.Drawable? {
        val out = android.util.TypedValue()
        return if (activity.theme.resolveAttribute(android.R.attr.selectableItemBackground, out, true)) {
            ContextCompat.getDrawable(activity, out.resourceId)
        } else {
            null
        }
    }

    // ------------------------------------------------------------------ rendering

    /**
     * Keep the header subtitle and the two composer chips on the same friendly names. The catalog
     * loads in the background; until it arrives the labels fall back to readable ids.
     */
    private fun updateSessionLabels() {
        val active = session
        val subtitle = if (active == null) {
            "Chưa có cuộc trò chuyện"
        } else {
            val folder = File(active.directory).name.ifEmpty { active.directory }
            listOf(
                folder.takeIf { it.isNotBlank() },
                ComposerLabels.modelValue(active, composerModels, composerDefaultModel),
                ComposerLabels.agentValue(active, composerAgents),
            ).filterNotNull().joinToString(" · ")
        }
        if (subtitleView.text?.toString() != subtitle) subtitleView.text = subtitle
        modelChip.setValue(
            ComposerLabels.modelValue(active, composerModels, composerDefaultModel),
            ComposerLabels.modelProvider(active, composerModels, composerDefaultModel),
        )
        modelChip.setAvailable(active != null)
        agentChip.setValue(
            ComposerLabels.agentValue(active, composerAgents),
            active?.let { ComposerLabels.agentDescription(it.agent, composerAgents) },
        )
        agentChip.setAvailable(active != null)
        if (active != null) {
            client?.let { loadComposerCatalogs(it, active.directory) }
        }
    }

    /**
     * Fetch the models and primary agents once per directory. The session payload only carries
     * ids, so this is what lets the chips say "Big Pickle" and "Build" instead of
     * "opencode/big-pickle" and "build".
     */
    private fun loadComposerCatalogs(active: ChatClient, directory: String) {
        if (directory.isBlank()) return
        if (composerCatalogDirectory == directory) return
        if (composerCatalogLoading == directory) return
        composerCatalogLoading = directory
        background {
            val models = runCatching { active.models(directory) }.getOrDefault(emptyList())
            val default = runCatching { active.defaultModel(directory) }.getOrNull()
            val agents = runCatching { active.agents(directory) }.getOrDefault(emptyList())
            post {
                if (composerCatalogLoading == directory) composerCatalogLoading = null
                if (released || session?.directory != directory) return@post
                composerCatalogDirectory = directory
                composerModels = models
                composerDefaultModel = default
                composerAgents = agents
                updateSessionLabels()
            }
        }
    }

    private fun render(scroll: Boolean = false) {
        val active = session
        val title = active?.displayTitle ?: "OpenCode"
        // TextView.setText() rebuilds the layout even when the string is identical; the header
        // would re-measure on every streaming tick if it were written unconditionally.
        if (titleView.text?.toString() != title) titleView.text = title
        updateSessionLabels()
        // Cross-fade the header only when the conversation itself changes; a streaming refresh
        // updates the same title and must not restart the animation on every tick.
        val nextSessionId = active?.id
        if (!headerRendered || nextSessionId != renderedSessionId) {
            headerRendered = true
            renderedSessionId = nextSessionId
            crossfadeHeader()
        }

        val running = isRunning()
        updateScreenAwake(running)
        if (sessionStack.isEmpty()) {
            navButton.setImageResource(R.drawable.ic_menu)
            navButton.contentDescription = "Mở danh sách phiên"
        } else {
            navButton.setImageResource(R.drawable.ic_arrow_back)
            navButton.contentDescription = "Quay lại phiên trước"
        }
        fadeView(stopButton, running, fromScale = 0.9f)
        updateSendState()

        val rows = composeRows()
        adapter.submit(rows)
        updateJumpButton()
        updateShellPill()

        val showEmpty = rows.isEmpty()
        fadeView(emptyView, showEmpty)
        fadeView(emptyProgress, showEmpty && loading, fromScale = 0.85f)
        if (loading) {
            emptyTitle.text = "Đang tải"
            emptyHint.text = "Đang đọc cuộc trò chuyện từ máy chủ…"
        } else if (active == null) {
            emptyTitle.text = "OpenCode"
            emptyHint.text = "Nhập tin nhắn bên dưới để bắt đầu một cuộc trò chuyện mới."
        } else {
            emptyTitle.text = active.displayTitle
            emptyHint.text = "Chưa có tin nhắn. Hãy hỏi OpenCode về dự án này."
        }

        updateBanner()
        updateRequestDock()
        // A form field inside the transcript owns the reader's attention (and the IME). Re-reading
        // the server must not yank the list back to the newest row while they are typing.
        val typingInTranscript = transcript.findFocus() is EditText
        if (!typingInTranscript) {
            if (scroll) {
                // An explicit render (send, open, resume) asks to land on the newest row and keep
                // following it, just like the old scrollToBottom call did.
                stickToBottom = true
                followBottom()
            } else if (stickToBottom && rows.isNotEmpty()) {
                followBottom()
            }
        }
    }

    /** Fade the session title and subtitle in when the user switches conversation. */
    private fun crossfadeHeader() {
        listOf(titleView, subtitleView).forEach { view ->
            view.animate().cancel()
            view.alpha = 0f
            view.translationY = -dp(4).toFloat()
            view.animate()
                .alpha(1f)
                .translationY(0f)
                .setDuration(240L)
                .setInterpolator(DecelerateInterpolator())
                .start()
        }
    }

    private fun composeRows(): List<ChatRow> {
        val base = ArrayList<ChatRow>(olderRows.size + latestRows.size + 4)
        base += olderRows
        base += latestRows
        val rows = ArrayList<ChatRow>(base.size + pendingForms.size + pendingPermissions.size + 1)
        val id = session?.id
        // A question form paints its own card with the answer options. Until it settles, the
        // running `question` tool row would repeat the same prompt in a card right above it.
        val awaitingAnswer = id != null && pendingForms.any {
            it.isQuestion && it.sessionID == id
        }
        // Code Mode records one `execute` call and lists the tools it ran in metadata. Flatten it
        // here, after live overlays are merged, so the transcript shows the read/edit/glob calls
        // themselves instead of a single opaque script row.
        rows += ChatToolRows.hideAwaitingQuestion(
            ChatToolRows.flatten(ChatLiveTools.merge(base, liveTools)),
            awaitingAnswer,
        )
        if (id != null) {
            pendingForms
                .filter { it.sessionID == id || it.sessionID == "global" || it.sessionID in familyIds }
                .forEach { form ->
                    rows += ChatRow.Form("form:${form.id}", form)
                }
            pendingPermissions
                .filter { it.sessionID == id || it.sessionID in familyIds }
                .forEach { permission ->
                    rows += ChatRow.Permission("permission:${permission.id}", permission)
                }
        }
        if (isRunning() && !hasLiveRow()) {
            val live = session
            rows += ChatRow.Live(
                key = "live-status",
                agent = live?.let { ComposerLabels.agentValue(it, composerAgents) }.orEmpty(),
                model = live?.let {
                    ComposerLabels.modelValue(it, composerModels, composerDefaultModel)
                }.orEmpty(),
                status = "Đang suy nghĩ",
            )
        }
        return rows
    }

    private fun hasLiveRow(): Boolean {
        if (liveTools.values.any { it.running }) return true
        return latestRows.any { row ->
            (row is ChatRow.Assistant && row.inProgress) ||
                (row is ChatRow.Tool && row.call.running)
        }
    }

    /**
     * A run is in flight. `/api/session/active` is the authority (copied into [ChatSession.active]
     * on every refresh); [optimisticRunning] covers the moment between tapping send and the first
     * poll. A stale "running" tool row from an interrupted run must not keep the stop button up.
     */
    private fun isRunning(): Boolean = optimisticRunning || session?.active == true

    /**
     * Keep the display awake while a reply streams and the chat is the visible screen. A run can
     * take minutes; letting the device sleep hides the live transcript and drops the user out of
     * the conversation. Hiding, pausing or finishing the run releases the flag.
     */
    private fun updateScreenAwake(running: Boolean) {
        val wanted = running && !released && !paused && root.visibility == View.VISIBLE
        if (wanted == screenAwake) return
        screenAwake = wanted
        if (wanted) {
            activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    private fun updateBanner() {
        val pending = pendingForms.size + pendingPermissions.size
        val message = when {
            !connected && everConnected -> "Mất kết nối tới máy chủ, đang thử lại…"
            pending > 0 -> "$pending yêu cầu đang chờ bạn phản hồi"
            loading -> "Đang tải cuộc trò chuyện…"
            else -> ""
        }
        val show = message.isNotEmpty()
        // Set the text only when it changed. TextView.setText() creates a new layout even for the
        // same string, and this runs on every streaming refresh.
        if (statusBanner.text?.toString() != message) statusBanner.text = message
        // Animate the strip itself instead of running a transition over the whole chat. A scene
        // transition here used to fade and resize every transcript row whenever the pending count
        // crossed zero, which read as the whole conversation flickering.
        if (show != bannerVisible) {
            bannerVisible = show
            statusBanner.animate().cancel()
            if (show) {
                statusBanner.visibility = View.VISIBLE
                statusBanner.alpha = 0f
                statusBanner.animate()
                    .alpha(1f)
                    .setDuration(160L)
                    .setInterpolator(DecelerateInterpolator())
                    .start()
            } else {
                statusBanner.animate()
                    .alpha(0f)
                    .setDuration(120L)
                    .setInterpolator(DecelerateInterpolator())
                    .withEndAction {
                        // A new request may have re-shown the strip while this fade ran.
                        if (bannerVisible) {
                            statusBanner.alpha = 1f
                        } else {
                            statusBanner.visibility = View.GONE
                            statusBanner.alpha = 1f
                        }
                    }
                    .start()
            }
        }
        statusBanner.setTextColor(
            if (!connected && everConnected) ChatUi.error(activity)
            else ContextCompat.getColor(activity, R.color.oc_warning),
        )
    }

    /**
     * A compact copy of the pending request above the composer. A one-field question is answered
     * in its transcript card instead: repeating its options here would paint a second card for
     * the same decision. Larger forms offer a shortcut to the card, and permissions can be
     * decided without scrolling.
     *
     * Prompts waiting in the server's inbox are listed here too: a queued message would otherwise
     * be invisible, and the row lets the user promote it to steering, demote it, or cancel it.
     */
    private fun updateRequestDock() {
        val id = session?.id
        val form = if (id == null) {
            null
        } else {
            pendingForms.firstOrNull {
                !it.isQuestion &&
                    (it.sessionID == id || it.sessionID == "global" || it.sessionID in familyIds)
            }
        }
        val queued = pendingInputs.filter { !it.isCompaction }.take(3)
        val permission = pendingPermissions.firstOrNull()
        // This runs on every transcript refresh (several times a second while a run streams).
        // Tearing the cards down and rebuilding identical views forced the composer dock, and the
        // transcript above it, through an extra layout pass each tick. Rebuild only on real change.
        val signature = buildString {
            append(id.orEmpty())
            form?.let { append("\u0000form:").append(it.id).append('|').append(it.sessionID).append('|').append(it.title) }
            permission?.let {
                append("\u0000perm:").append(it.id).append('|').append(it.action)
                    .append('|').append(it.resources.joinToString(","))
                    .append('|').append(it.save.joinToString(","))
            }
            queued.forEach { input ->
                append("\u0000queued:").append(input.id).append('|').append(input.delivery)
                    .append('|').append(input.text.take(240))
            }
        }
        if (signature == requestDockSignature) return
        requestDockSignature = signature
        requestDock.removeAllViews()
        if (form == null && permission == null && queued.isEmpty()) {
            requestDock.visibility = View.GONE
            return
        }
        requestDock.visibility = View.VISIBLE
        if (permission != null) {
            val card = ChatUi.card(activity)
            val content = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), dp(8), dp(12), dp(8))
            }
            content.addView(
                ChatUi.label(activity, "Quyền đang chờ", ChatUi.warning(activity)),
            )
            content.addView(
                ChatUi.text(activity, permission.summary, 14f, ChatUi.onSurface(activity)).apply {
                    setPadding(0, dp(2), 0, dp(4))
                },
            )
            val actions = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
            listOf(
                "reject" to "Từ chối",
                "once" to "Một lần",
                "always" to "Luôn cho phép",
            ).forEach { (decision, label) ->
                actions.addView(
                    ChatUi.button(activity, label, filled = decision == "once").apply {
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                        ).apply { marginEnd = dp(8) }
                        setOnClickListener { replyPermission(permission, decision) }
                    },
                )
            }
            content.addView(actions)
            card.addView(content)
            requestDock.addView(card)
        }
        if (form != null) {
            val card = ChatUi.card(activity)
            val content = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), dp(8), dp(12), dp(8))
            }
            content.addView(
                ChatUi.label(activity, "Biểu mẫu đang chờ", ChatUi.primary(activity)),
            )
            content.addView(
                ChatUi.text(activity, form.title, 14f, ChatUi.onSurface(activity)).apply {
                    setPadding(0, dp(2), 0, dp(4))
                },
            )
            content.addView(
                ChatUi.button(activity, "Trả lời").apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { topMargin = dp(4) }
                    setOnClickListener { scrollToBottom(smooth = true) }
                },
            )
            if (form.sessionID != id && form.sessionID.startsWith("ses_")) {
                content.addView(
                    ChatUi.button(activity, "Mở phiên con").apply {
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                        ).apply { topMargin = dp(4) }
                        setOnClickListener { openChildSession(form.sessionID) }
                    },
                )
            }
            card.addView(content)
            requestDock.addView(card)
        }
        queued.forEach { input -> requestDock.addView(queuedInputCard(input)) }
    }

    private fun queuedInputCard(input: PendingInput): View {
        val card = ChatUi.card(activity)
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }
        content.addView(
            ChatUi.label(
                activity,
                if (input.delivery == "queue") "Đang xếp hàng" else "Sẽ chèn vào lượt chạy",
                if (input.delivery == "queue") ChatUi.onSurfaceVariant(activity) else ChatUi.primary(activity),
            ),
        )
        content.addView(
            ChatUi.text(
                activity,
                input.text.take(240).ifBlank { "Tin nhắn đang chờ" },
                14f,
                ChatUi.onSurface(activity),
            ).apply { setPadding(0, dp(2), 0, dp(4)) },
        )
        val actions = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        actions.addView(
            ChatUi.button(
                activity,
                if (input.delivery == "queue") "Chèn ngay" else "Xếp hàng",
            ).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { marginEnd = dp(8) }
                setOnClickListener {
                    val target = if (input.delivery == "queue") "steer" else "queue"
                    changePendingInputDelivery(input, target)
                }
            },
        )
        actions.addView(
            ChatUi.button(activity, "Huỷ").apply {
                setOnClickListener { cancelPendingInput(input) }
            },
        )
        content.addView(actions)
        card.addView(content)
        return card
    }

    /** The active run gets a choice: join it now (`steer`) or wait for it (`queue`). */
    private fun chooseDelivery() {
        val text = composer.text?.toString()?.trim().orEmpty()
        if (text.isEmpty() && pendingAttachments.isEmpty()) return
        MaterialAlertDialogBuilder(activity)
            .setTitle("Phiên đang chạy")
            .setMessage(
                "Chèn ngay để OpenCode xử lý tin nhắn trong lượt đang chạy, " +
                    "hoặc xếp hàng để gửi sau khi lượt này xong.",
            )
            .setPositiveButton("Chèn ngay") { _, _ -> send("steer") }
            .setNeutralButton("Xếp hàng") { _, _ -> send("queue") }
            .setNegativeButton("Huỷ", null)
            .show()
    }

    private fun changePendingInputDelivery(input: PendingInput, delivery: String) {
        val active = client ?: return
        val current = session ?: return
        background {
            try {
                active.setPendingInputDelivery(current.id, input.id, delivery)
                post { scheduleRefresh(250) }
            } catch (e: Exception) {
                post { listener.onShowSnack(e.message ?: "Không đổi được cách gửi.") }
            }
        }
    }

    private fun cancelPendingInput(input: PendingInput) {
        val active = client ?: return
        val current = session ?: return
        background {
            try {
                active.cancelPendingInput(current.id, input.id)
                post { scheduleRefresh(150) }
            } catch (e: Exception) {
                post { listener.onShowSnack(e.message ?: "Không huỷ được tin nhắn đang chờ.") }
            }
        }
    }

    // ------------------------------------------------------------------ dictation

    private fun toggleDictation() {
        if (dictating) {
            stopDictation()
            return
        }
        if (ContextCompat.checkSelfPermission(activity, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            val launcher = micPermissionLauncher
            if (launcher == null) {
                listener.onShowSnack("Ứng dụng không xin được quyền micro.")
            } else {
                launcher.launch(Manifest.permission.RECORD_AUDIO)
            }
            return
        }
        startDictation()
    }

    private fun startDictation() {
        if (released || dictating) return
        val token = ++dictationToken
        dictationFallback = false
        val base = composer.text?.toString().orEmpty()
        dictationLabel.text = "Đang kết nối micro…"
        dictationDone.isEnabled = true
        dictationWave.stop()
        showDictationBar()
        setMicRecording(true)
        val session = DictationSession(
            context = activity,
            onTranscript = { text ->
                handler.post {
                    if (!released && dictating && token == dictationToken) {
                        composer.setText(text)
                        composer.setSelection(text.length)
                    }
                }
            },
            onError = { message ->
                handler.post {
                    // When the system voice activity takes over, the inline failure is only an
                    // implementation detail; showing both messages would be noise.
                    if (!released && token == dictationToken && !dictationFallback) {
                        listener.onShowSnack(message)
                    }
                }
            },
            onFinished = {
                handler.post {
                    if (token == dictationToken) finishDictation()
                }
            },
            onReady = {
                handler.post {
                    if (!released && dictating && token == dictationToken) {
                        dictationLabel.text = "Đang nghe…"
                        dictationWave.start()
                    }
                }
            },
            onLevel = { rms ->
                handler.post {
                    if (!released && dictating && token == dictationToken) {
                        dictationWave.start()
                        dictationWave.setLevel(rms)
                    }
                }
            },
            onSpeechEnd = {
                handler.post {
                    if (!released && dictating && token == dictationToken) {
                        dictationLabel.text = "Đang xử lý…"
                        dictationWave.stop()
                        // The engine heard the end of speech; results should follow. Drop a pass
                        // that stalls here instead of pinning the composer in "processing".
                        handler.postDelayed({
                            if (token == dictationToken && dictating) cancelDictation()
                        }, DICTATION_RESULT_TIMEOUT)
                    }
                }
            },
        )
        dictation = session
        dictating = true
        val started = session.start(base)
        if (!started) {
            dictationFallback = true
            finishDictation()
            launchSystemSpeech()
        }
    }

    /**
     * Fallback for devices whose inline recognizer is missing or refuses to start. The platform
     * voice-input activity is slower (it owns its own dialog) but it is present on far more
     * devices than a bundled recognition service and does not force offline recognition.
     */
    private fun launchSystemSpeech() {
        val launcher = speechIntentLauncher
        if (launcher == null) {
            listener.onShowSnack("Thiết bị không có trình nhận dạng giọng nói.")
            return
        }
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(
                RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM,
            )
            putExtra(RecognizerIntent.EXTRA_PROMPT, "Nói nội dung cần nhập")
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
        }
        if (intent.resolveActivity(activity.packageManager) == null) {
            listener.onShowSnack("Thiết bị không có trình nhận dạng giọng nói.")
            return
        }
        runCatching { launcher.launch(intent) }
            .onFailure { listener.onShowSnack("Không mở được trình nhận dạng giọng nói.") }
    }

    private fun finishDictation() {
        dictation = null
        dictating = false
        hideDictationBar()
        setMicRecording(false)
    }

    /**
     * Ask the recognizer to finalize and show "processing". Some engines never deliver a result
     * after `stopListening()`; the watchdog drops the pass instead of leaving the composer stuck
     * in a dictating state forever.
     */
    private fun stopDictation() {
        val session = dictation ?: return
        session.stop()
        dictationDone.isEnabled = false
        dictationLabel.text = "Đang xử lý…"
        dictationWave.stop()
        val token = dictationToken
        handler.postDelayed({
            if (token == dictationToken && dictating && dictation === session) {
                cancelDictation()
                listener.onShowSnack("Không nhận được kết quả giọng nói. Hãy thử lại.")
            }
        }, DICTATION_RESULT_TIMEOUT)
    }

    /** Stop the mic and discard the recognizer; used when the chat hides, pauses or is released. */
    private fun cancelDictation() {
        dictationToken++
        val session = dictation
        dictation = null
        dictating = false
        hideDictationBar()
        setMicRecording(false)
        session?.cancel()
    }

    private fun showDictationBar() {
        dictationBar.animate().cancel()
        dictationBar.visibility = View.VISIBLE
        dictationBar.alpha = 0f
        dictationBar.animate().alpha(1f).setDuration(160L).start()
    }

    private fun hideDictationBar() {
        dictationWave.stop()
        dictationBar.animate().cancel()
        if (dictationBar.visibility != View.VISIBLE) return
        dictationBar.animate()
            .alpha(0f)
            .setDuration(140L)
            .withEndAction {
                if (!dictating) {
                    dictationBar.visibility = View.GONE
                    dictationBar.alpha = 1f
                }
            }
            .start()
    }

    private fun setMicRecording(recording: Boolean) {
        micButton.contentDescription =
            if (recording) "Dừng nhập bằng giọng nói" else "Nhập bằng giọng nói"
        ImageViewCompat.setImageTintList(
            micButton,
            ColorStateList.valueOf(
                if (recording) ChatUi.primary(activity) else ChatUi.onSurfaceVariant(activity),
            ),
        )
        micPulse?.cancel()
        micPulse = null
        micButton.alpha = 1f
        if (recording) {
            micPulse = ObjectAnimator.ofFloat(micButton, View.ALPHA, 1f, 0.45f).apply {
                duration = 680L
                repeatMode = android.animation.ValueAnimator.REVERSE
                repeatCount = android.animation.ValueAnimator.INFINITE
                start()
            }
        }
    }

    private fun updateSendState() {
        val hasText = composer.text?.toString()?.isNotBlank() == true
        val enabled = hasText || pendingAttachments.isNotEmpty()
        sendButton.isEnabled = enabled
        // A gentle scale change makes the button feel alive when the composer becomes sendable.
        if (enabled != sendReady) {
            sendReady = enabled
            sendButton.animate().cancel()
            sendButton.animate()
                .scaleX(if (enabled) 1f else 0.94f)
                .scaleY(if (enabled) 1f else 0.94f)
                .setDuration(160L)
                .setInterpolator(DecelerateInterpolator())
                .start()
        }
    }

    /** A short bounce after tapping Gửi, so the send registers even before the transcript updates. */
    private fun acknowledgeSend() {
        sendButton.animate().cancel()
        sendButton.animate()
            .scaleX(1.08f)
            .scaleY(1.08f)
            .setDuration(90L)
            .setInterpolator(DecelerateInterpolator())
            .withEndAction {
                sendButton.animate()
                    .scaleX(0.94f)
                    .scaleY(0.94f)
                    .setDuration(160L)
                    .setInterpolator(DecelerateInterpolator())
                    .start()
            }
            .start()
    }

    /**
     * Keep the bottom of the newest row against the viewport after a streaming update.
     *
     * [scrollToBottom] is for an explicit jump: it stops any scroll and first positions the top of
     * the row, which is right when the reader taps the button but wrong on every delta. A growing
     * reply only needs the height it just added, so this measures once after layout and scrolls by
     * that gap. Nothing moves when the row did not grow, and a drag or fling is left alone.
     */
    private fun followBottom() {
        if (adapter.itemCount == 0) return
        // Our own smooth jump or the reader's fling is already moving the list; do not fight it.
        if (programmaticScroll) return
        if (transcript.scrollState != RecyclerView.SCROLL_STATE_IDLE) return
        setJumpVisible(false)
        val token = ++bottomScrollToken
        runAfterLayout(transcript) {
            if (released || token != bottomScrollToken) return@runAfterLayout
            if (programmaticScroll) return@runAfterLayout
            if (transcript.scrollState != RecyclerView.SCROLL_STATE_IDLE) return@runAfterLayout
            val manager = transcript.layoutManager as? LinearLayoutManager ?: return@runAfterLayout
            val target = adapter.itemCount - 1
            val last = manager.findViewByPosition(target)
            if (last == null) {
                // The newest row is not laid out at all (first page, or a jump from far away):
                // let the explicit path position it once, then following resumes on the next tick.
                scrollToBottom()
                return@runAfterLayout
            }
            val delta = last.bottom - transcript.height + transcript.paddingBottom
            if (delta > 0) transcript.scrollBy(0, delta)
            updateJumpButton()
        }
    }

    private fun scrollToBottom(smooth: Boolean = false) {
        if (adapter.itemCount == 0) return
        val target = adapter.itemCount - 1
        stickToBottom = true
        programmaticScroll = true
        setJumpVisible(false)
        transcript.stopScroll()
        val token = ++bottomScrollToken
        // The adapter diff was just dispatched; the rows have not been re-measured yet. Measure
        // after that layout pass, otherwise the scroll sees the previous (shorter) reply and a
        // growing answer keeps sliding below the fold with every delta.
        runAfterLayout(transcript) {
            if (released || token != bottomScrollToken) return@runAfterLayout
            val manager = transcript.layoutManager as? LinearLayoutManager ?: return@runAfterLayout
            if (smooth) {
                // Jump close, then smooth the remaining distance so long transcripts don't animate
                // for seconds while still landing on the real bottom of the last message.
                val distance = bottomDistance()
                if (distance > transcript.height * 2) {
                    manager.scrollToPositionWithOffset(target, 0)
                    runAfterLayout(transcript) {
                        if (released || token != bottomScrollToken) return@runAfterLayout
                        alignBottom(target, animate = true)
                    }
                } else {
                    alignBottom(target, animate = true)
                }
            } else {
                // Align the last row's bottom with the viewport so the newest message is visible
                // immediately; plain scrollToPosition() can leave a long bubble off screen.
                manager.scrollToPositionWithOffset(target, 0)
                runAfterLayout(transcript) {
                    if (released || token != bottomScrollToken) return@runAfterLayout
                    alignBottom(target, animate = false)
                }
            }
        }
    }

    /**
     * Runs [action] once, after the next layout pass of [view]. A diff dispatch only schedules
     * layout; measuring a row before that pass reads its old height, so the action is posted after
     * the traversal completes.
     */
    private fun runAfterLayout(view: View, action: () -> Unit) {
        if (view.isLaidOut && !view.isLayoutRequested) {
            view.post(action)
            return
        }
        view.addOnLayoutChangeListener(object : View.OnLayoutChangeListener {
            override fun onLayoutChange(
                v: View,
                left: Int,
                top: Int,
                right: Int,
                bottom: Int,
                oldLeft: Int,
                oldTop: Int,
                oldRight: Int,
                oldBottom: Int,
            ) {
                v.removeOnLayoutChangeListener(this)
                v.post(action)
            }
        })
    }

    /**
     * Scroll so the bottom edge of [target] row sits at the bottom of the viewport. This handles
     * the common case where the last row (a long assistant reply) is taller than the screen.
     */
    private fun alignBottom(target: Int, animate: Boolean) {
        if (released) return
        val manager = transcript.layoutManager as? LinearLayoutManager ?: return
        val last = manager.findViewByPosition(target)
        if (last != null) {
            finishBottomScroll(last.bottom - transcript.height + transcript.paddingBottom, animate)
            return
        }
        // Target not laid out yet; jump there first, then retry once the row is measured.
        manager.scrollToPositionWithOffset(target, 0)
        runAfterLayout(transcript) {
            if (released) return@runAfterLayout
            val retry = (transcript.layoutManager as? LinearLayoutManager)
                ?.findViewByPosition(target)
            if (retry == null) {
                finalizeBottomScroll()
            } else {
                finishBottomScroll(
                    retry.bottom - transcript.height + transcript.paddingBottom,
                    animate,
                )
            }
        }
    }

    private fun finishBottomScroll(delta: Int, animate: Boolean) {
        if (released) return
        when {
            delta == 0 -> finalizeBottomScroll()
            animate -> {
                // The smooth scroll below is still our own travel to the newest row; keep the
                // gesture listener from reading it as the reader leaving the bottom.
                programmaticScroll = true
                transcript.smoothScrollBy(0, delta)
                transcript.postDelayed({
                    if (released) return@postDelayed
                    finalizeBottomScroll()
                }, 220L)
            }
            else -> {
                transcript.scrollBy(0, delta)
                finalizeBottomScroll()
            }
        }
    }

    private fun finalizeBottomScroll() {
        if (released) return
        // smoothScrollBy can outlive the 220 ms timer above. Wait for the animator to stop before
        // releasing the programmatic flag; otherwise the tail of our own scroll would look like a
        // gesture and could turn following off halfway down.
        if (transcript.scrollState == RecyclerView.SCROLL_STATE_SETTLING) {
            transcript.postDelayed({ if (!released) finalizeBottomScroll() }, 60L)
            return
        }
        programmaticScroll = false
        // The scroll was aimed at the newest row. If that row grew while the scroll ran, the
        // viewport is simply a little behind, not following the reader away from the bottom:
        // keep stickToBottom so the next streaming render closes the gap.
        updateJumpButton()
    }

    private fun updateJumpButton() {
        val distance = bottomDistance()
        val show = adapter.itemCount > 0 && !stickToBottom &&
            distance > dp(JUMP_BUTTON_THRESHOLD_DP) &&
            !programmaticScroll &&
            transcript.scrollState != RecyclerView.SCROLL_STATE_SETTLING
        // onScrolled fires for every layout the growing reply causes. Restarting the same fade on
        // each one left the button half-transparent and visibly blinking, so only a real change of
        // its visibility target starts an animation.
        setJumpVisible(show)
    }

    private fun setJumpVisible(show: Boolean) {
        if (show == jumpVisible) return
        jumpVisible = show
        fadeView(jumpButton, show, fromScale = 0.85f)
    }

    /** Pixels the user can still scroll down; 0 means the newest row is already in view. */
    private fun bottomDistance(): Int {
        if (adapter.itemCount == 0) return 0
        if (!transcript.canScrollVertically(1)) return 0
        val manager = transcript.layoutManager as? LinearLayoutManager ?: return 0
        val last = manager.findLastVisibleItemPosition()
        if (last < 0) return 0
        val view = manager.findViewByPosition(last) ?: return dp(JUMP_BUTTON_THRESHOLD_DP + 1)
        val itemBottom = manager.getDecoratedBottom(view)
        val viewportBottom = transcript.height - transcript.paddingBottom
        val hiddenRows = (adapter.itemCount - 1 - last).coerceAtLeast(0)
        // Approximate rows below the viewport so a partially visible last row doesn't hide the button.
        return (itemBottom - viewportBottom).coerceAtLeast(0) + hiddenRows * view.height.coerceAtLeast(dp(48))
    }

    /**
     * Fade (and optionally scale) a view in or out instead of flipping [View.VISIBLE]/[View.GONE]
     * on the next frame. Cancelling a running animation first keeps a fast toggle from leaving a
     * half-transparent button behind.
     */
    private fun fadeView(view: View, show: Boolean, fromScale: Float = 1f) {
        // Already heading to (or resting at) this state. Cancelling and restarting here would keep
        // a streaming render from ever finishing the fade, so the control would pulse forever.
        if (fadeTargets[view] == show) return
        fadeTargets[view] = show
        view.animate().cancel()
        if (show) {
            val wasVisible = view.visibility == View.VISIBLE
            view.visibility = View.VISIBLE
            if (wasVisible && view.alpha == 1f && view.scaleX == 1f && view.scaleY == 1f) return
            if (!wasVisible) {
                view.alpha = 0f
                view.scaleX = fromScale
                view.scaleY = fromScale
            }
            view.animate()
                .alpha(1f)
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(180L)
                .setInterpolator(DecelerateInterpolator())
                .start()
        } else {
            if (view.visibility != View.VISIBLE) return
            view.animate()
                .alpha(0f)
                .scaleX(fromScale)
                .scaleY(fromScale)
                .setDuration(130L)
                .setInterpolator(DecelerateInterpolator())
                .withEndAction {
                    if (view.alpha < 0.01f) {
                        view.visibility = View.GONE
                        view.alpha = 1f
                        view.scaleX = 1f
                        view.scaleY = 1f
                    }
                }
                .start()
        }
    }

    // ------------------------------------------------------------------ network

    private fun background(block: () -> Unit) {
        if (released) return
        executor.execute {
            try {
                block()
            } catch (e: Exception) {
                post { reportFailure(e) }
            }
        }
    }

    private fun post(block: () -> Unit) {
        handler.post {
            if (!released) block()
        }
    }

    private fun reportFailure(error: Throwable) {
        connected = false
        loading = false
        refreshing = false
        loadingEarlier = false
        optimisticRunning = false
        render()
        if (error is ChatClient.ChatApiException && error.statusCode == 404) {
            listener.onShowSnack("Phiên này không còn tồn tại trên máy chủ.")
        } else {
            listener.onShowSnack(error.message ?: "Không kết nối được máy chủ OpenCode.")
        }
    }

    private fun scheduleRefresh(delayMs: Long) {
        if (released) return
        if (delayMs <= 0L) {
            // An explicit refresh (show, open, resume) must not wait behind a debounce window.
            handler.removeCallbacks(refreshRunnable)
            refreshPending = true
            handler.post(refreshRunnable)
            return
        }
        // Do not let a stream of events keep postponing the read: the first event wins and the
        // transcript refreshes on that cadence even while deltas keep arriving.
        if (refreshPending) return
        refreshPending = true
        handler.postDelayed(refreshRunnable, delayMs)
    }

    private fun refreshInternal() {
        if (released) return
        val active = client ?: return
        val id = session?.id ?: run { loadSessions(null); return }
        if (refreshing) {
            scheduleRefresh(400)
            return
        }
        val token = requestToken
        refreshing = true
        background {
            val info = active.session(id)
            val page = active.messages(id)
            val permissions = runCatching { active.permissions(info.directory) }
                .getOrDefault(emptyList())
            val forms = runCatching { active.forms(info.directory) }.getOrDefault(emptyList())
            val inbox = runCatching { active.pendingInputs(id) }.getOrDefault(emptyList())
            val runningNow = runCatching { id in active.activeSessionIds() }
                .getOrDefault(info.running)
            val family = sessionFamily(active, id, permissions, forms)
            val visiblePermissions =
                filterAutoApprovedPermissions(active, permissions.filter { it.sessionID in family })
            post {
                refreshing = false
                // A refresh that started for the previous transcript must not write its rows
                // over the session the user opened while it was in flight.
                if (released || token != requestToken || session?.id != id) return@post
                session = info.copy(active = runningNow)
                OpenCodeSettings.markChatRead(activity, info.id, info.updated)
                pruneLiveTools(page.rows)
                latestRows = page.rows
                if (olderRows.isEmpty()) olderCursor = page.nextCursor
                familyIds = family
                syncShellFollowers()
                val nextForms = forms.filter { it.sessionID in family || it.sessionID == "global" }
                // A question/permission that just arrived is the one thing the user has to act on;
                // bring the transcript down to it instead of leaving it below the fold.
                val attentionGrew =
                    visiblePermissions.size + nextForms.size > pendingPermissions.size + pendingForms.size
                if (attentionGrew) stickToBottom = true
                pendingPermissions = visiblePermissions
                pendingForms = nextForms
                pendingInputs = inbox
                connected = true
                everConnected = true
                val recentlySent = sentAt != 0L &&
                    System.currentTimeMillis() - sentAt <= 2_000L
                if (runningNow) {
                    optimisticRunning = true
                } else if (!recentlySent) {
                    optimisticRunning = false
                }
                loading = false
                render(scroll = stickToBottom)
                // Keep polling while the run is live, and once more while a just-sent prompt has
                // not shown up in `/api/session/active` yet. Without the second read the optimistic
                // "running" state could stick when the SSE stream is unavailable.
                if (runningNow) {
                    scheduleRefresh(1_500)
                } else if (recentlySent && optimisticRunning) {
                    scheduleRefresh(700)
                }
            }
        }
    }

    private fun loadSessions(target: String?) {
        val active = client ?: return
        background {
            val list = active.sessions()
            post {
                if (released) return@post
                sessions = list
                val chosen = target
                    ?: OpenCodeSettings.lastSessionId(activity)?.takeIf { id ->
                        list.any { it.id == id }
                    }
                    ?: list.firstOrNull()?.id
                if (chosen != null) {
                    openSession(chosen)
                } else {
                    saveDraft()
                    clearLiveTools()
                    bottomScrollToken++
                    session = null
                    latestRows = emptyList()
                    olderRows = emptyList()
                    olderCursor = null
                    pendingPermissions = emptyList()
                    pendingForms = emptyList()
                    pendingInputs = emptyList()
                    restoreDraft(null)
                    loading = false
                    connected = true
                    everConnected = true
                    render()
                }
            }
        }
    }

    private fun startStream() {
        if (paused || released) return
        val activePort = port
        if (activePort <= 0 || secret.isBlank()) return
        if (stream != null) return
        val next = ChatEventStream(
            activePort,
            secret,
            object : ChatEventStream.Listener {
                override fun onEvent(type: String, data: JSONObject?) {
                    post {
                        if (paused) return@post
                        connected = true
                        everConnected = true
                        val eventSession = data?.optString("sessionID", "")
                            .orEmpty()
                            .takeIf { it.isNotEmpty() }
                        // Tool lifecycle events describe exactly the row the transcript already
                        // has, so fold them in place instead of spending a full replay on every
                        // streamed argument.
                        val liveTool = if (type.startsWith("session.tool.")) {
                            ChatLiveTools.parse(type, data)
                        } else {
                            null
                        }
                        if (liveTool != null && eventSession == session?.id) {
                            applyLiveTool(liveTool)
                            return@post
                        }
                        // A permission or form event can belong to a subagent session, whose id is
                        // not the open one. The pending list is location-scoped, so a read here
                        // still surfaces the prompt instead of only refreshing the drawer.
                        val attention = type.startsWith("form.") || type.startsWith("permission.")
                        when {
                            type == "server.connected" -> scheduleRefresh(150)
                            attention -> scheduleRefresh(120)
                            eventSession != null && eventSession != session?.id ->
                                handler.removeCallbacks(sessionListRunnable).also {
                                    handler.postDelayed(sessionListRunnable, 1_500)
                                }
                            else -> scheduleRefresh(220)
                        }
                    }
                }

                override fun onConnection(connectedNow: Boolean, detail: String?) {
                    post {
                        if (paused) return@post
                        if (connectedNow) {
                            connected = true
                            everConnected = true
                            updateBanner()
                        } else {
                            connected = false
                            updateBanner()
                        }
                    }
                }
            },
        )
        stream = next
        next.start()
    }

    private fun stopStream() {
        stream?.stop()
        stream = null
    }

    // ------------------------------------------------------------------ live tools

    private fun applyLiveTool(event: LiveToolEvent) {
        if (event.sessionID != session?.id) return
        val key = event.key
        val existing = liveTools[key] ?: findToolCall(key)
        val next = ChatLiveTools.reduce(existing, event, System.currentTimeMillis())
        if (next == null) {
            // The row is newer than the last read and the event did not name the tool. A replay
            // creates it; the following events update it in place.
            scheduleRefresh(220)
            return
        }
        liveTools[key] = next
        if (event.kind == LiveToolEvent.Kind.CALLED ||
            event.kind == LiveToolEvent.Kind.SUCCESS ||
            event.kind == LiveToolEvent.Kind.FAILED
        ) {
            // Durable boundaries also reconcile timing and any fields only REST knows.
            scheduleRefresh(600)
        }
        syncShellFollowers()
        scheduleLiveRender()
    }

    private fun findToolCall(key: String): ToolCallData? {
        latestRows.asSequence().filterIsInstance<ChatRow.Tool>().firstOrNull { it.key == key }
            ?.let { return it.call }
        return olderRows.asSequence().filterIsInstance<ChatRow.Tool>().firstOrNull { it.key == key }?.call
    }

    private fun scheduleLiveRender() {
        if (released || liveRenderPending) return
        liveRenderPending = true
        handler.postDelayed(liveRenderRunnable, 100L)
    }

    /** Drops live state once REST has settled the same call; REST is then authoritative. */
    private fun pruneLiveTools(fresh: List<ChatRow>) {
        if (liveTools.isEmpty()) return
        val durable = fresh.asSequence()
            .filterIsInstance<ChatRow.Tool>()
            .associate { it.key to it.call }
        val idle = session?.active != true
        val iterator = liveTools.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            val server = durable[entry.key]
            if (server != null) {
                // A background shell settles its tool but keeps writing, so it stays followed.
                if (!server.running && server.shellStatus != "running") iterator.remove()
            } else if (idle && entry.value.running) {
                // The run settled and the transcript has no such call: no later event will finish
                // this overlay, so keeping it would leave a spinner running forever. A settled
                // overlay stays until the transcript catches up, which avoids dropping a card
                // that a slow page has not read yet.
                iterator.remove()
            }
        }
    }

    private fun appendShellOutput(
        sessionID: String,
        key: String,
        shellID: String,
        text: String,
        replace: Boolean,
    ) {
        if (session?.id != sessionID) return
        val current = liveTools[key] ?: return
        if (current.shellID != shellID) return
        val combined = if (replace) text else current.output + text
        val output = ChatParser.tailToolOutput(combined)
        if (output == current.output) return
        liveTools[key] = current.copy(output = output)
        // The capture only shows inside an opened row. While the row is closed (the usual case)
        // repainting the whole transcript for every chunk rebuilt an unchanged row ten times a
        // second; the floating pill reads the command and status, not the output.
        if (adapter.showsToolOutput(key)) scheduleLiveRender()
    }

    private fun finishShell(sessionID: String, key: String, shellID: String) {
        finishedShells += shellID
        if (session?.id != sessionID) return
        val current = liveTools[key] ?: return
        if (current.shellID != shellID || current.shellStatus != "running") return
        liveTools[key] = current.copy(shellStatus = "exited")
        scheduleLiveRender()
    }

    /** Starts a follower for every running shell tool, including one restored by a replay. */
    private fun syncShellFollowers() {
        if (latestRows.isEmpty() && olderRows.isEmpty() && liveTools.isEmpty()) return
        val wanted = LinkedHashMap<String, String>()
        val base = ArrayList<ChatRow>(olderRows.size + latestRows.size)
        base += olderRows
        base += latestRows
        for (row in base) {
            if (row !is ChatRow.Tool) continue
            val live = liveTools[row.key]
            val source = live ?: row.call
            val shellID = source.shellID ?: continue
            if (shellID in finishedShells) continue
            if (source.running || source.shellStatus == "running") {
                if (live == null) liveTools[row.key] = row.call
                wanted[row.key] = shellID
            }
        }
        for ((key, call) in liveTools) {
            val shellID = call.shellID ?: continue
            if (shellID in finishedShells) continue
            if (call.running || call.shellStatus == "running") wanted[key] = shellID
        }
        val iterator = shellFollowers.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (wanted[entry.key] != entry.value.shellID) {
                entry.value.stop()
                iterator.remove()
            }
        }
        if (wanted.isEmpty()) return
        val api = client ?: return
        val id = session?.id ?: return
        val directory = session?.directory.orEmpty()
        for ((key, shellID) in wanted) {
            if (shellFollowers[key]?.shellID == shellID) continue
            shellFollowers.remove(key)?.stop()
            val follower = ShellFollower(key, shellID, id, directory, api)
            shellFollowers[key] = follower
            follower.start()
        }
    }

    private fun stopShellFollowers() {
        shellFollowers.values.forEach { it.stop() }
        shellFollowers.clear()
    }

    // ------------------------------------------------------------------ running shells

    /** The shells the server is still running, newest first, from REST rows and live overlays. */
    private fun collectRunningShells(): List<RunningShell> {
        val base = ArrayList<ChatRow>(olderRows.size + latestRows.size)
        base += olderRows
        base += latestRows
        return ChatShells.collect(base, liveTools, finishedShells)
    }

    private fun updateShellPill() {
        shellPill.bind(collectRunningShells())
    }

    private fun openShellOutput() {
        val api = client ?: return
        val active = session ?: return
        if (shellSheet?.isShowing == true) return
        val shells = collectRunningShells()
        if (shells.isEmpty()) {
            updateShellPill()
            return
        }
        shellSheet = ShellOutputSheet(
            activity = activity,
            client = api,
            directory = active.directory,
            shells = shells,
            onStopped = ::onShellStopped,
            onDismissed = { shellSheet = null },
        ).also { it.show() }
    }

    private fun dismissShellSheet() {
        shellSheet?.dismiss()
        shellSheet = null
    }

    /** The sheet stopped a shell: settle its row now and let REST confirm the server state. */
    private fun onShellStopped(shellID: String) {
        if (released) return
        finishedShells += shellID
        val iter = shellFollowers.entries.iterator()
        while (iter.hasNext()) {
            val entry = iter.next()
            if (entry.value.shellID == shellID) {
                entry.value.stop()
                iter.remove()
            }
        }
        val now = System.currentTimeMillis()
        for ((key, call) in liveTools.entries.toList()) {
            if (call.shellID != shellID) continue
            liveTools[key] = if (call.running) {
                call.copy(
                    status = "error",
                    shellStatus = "exited",
                    error = call.error ?: "Đã dừng lệnh",
                    completedAt = now,
                )
            } else {
                call.copy(shellStatus = "exited")
            }
        }
        scheduleLiveRender()
        scheduleRefresh(300)
    }

    private fun clearLiveTools() {
        stopShellFollowers()
        liveTools.clear()
        finishedShells.clear()
        liveRenderPending = false
        handler.removeCallbacks(liveRenderRunnable)
    }

    /**
     * Tails one shell's capture off the main thread. A follower reads pages until it catches the
     * capture's current size, polls the shell's status, and starts again until the command exits.
     */
    private inner class ShellFollower(
        private val key: String,
        val shellID: String,
        private val sessionID: String,
        private val directory: String,
        private val api: ChatClient,
    ) {
        @Volatile
        private var stopped = false

        private val thread = Thread({ run() }, "opencode-shell-$shellID").apply { isDaemon = true }

        fun start() {
            thread.start()
        }

        fun stop() {
            stopped = true
            thread.interrupt()
        }

        private fun run() {
            var cursor: Int? = null
            var startedMidCapture = false
            // Whether the next page replaces the card: true until the first page arrives, and not
            // reset by a retry or the later reads would replace the output already shown.
            var initial = true
            var failures = 0
            try {
                while (!stopped) {
                    try {
                        if (cursor == null) {
                            // Probe the size first: a capture that already holds gigabytes must not
                            // be read from its beginning just to show the newest lines.
                            val probe = api.shellOutput(shellID, directory, Int.MAX_VALUE, 1)
                            cursor = maxOf(0, probe.size - INITIAL_SHELL_TAIL)
                            startedMidCapture = cursor > 0
                        }
                        // The first page replaces whatever the tool event already put on the card,
                        // because the capture is authoritative and may overlap that text.
                        while (!stopped) {
                            val current = cursor ?: 0
                            val page = api.shellOutput(shellID, directory, current, SHELL_PAGE_BYTES)
                            if (page.cursor <= current) break
                            if (page.output.isNotEmpty()) {
                                val text = if (initial && startedMidCapture) {
                                    "…\n${page.output}"
                                } else {
                                    page.output
                                }
                                val replace = initial
                                initial = false
                                post { appendShellOutput(sessionID, key, shellID, text, replace) }
                            }
                            cursor = page.cursor
                            if (page.cursor >= page.size) break
                        }
                        val running = api.shellInfo(shellID, directory).status == "running"
                        failures = 0
                        if (!running) {
                            // The status and the last page can race; drain what was written after
                            // the page before closing the capture.
                            while (!stopped) {
                                val current = cursor ?: 0
                                val page = api.shellOutput(shellID, directory, current, SHELL_PAGE_BYTES)
                                if (page.cursor <= current) break
                                if (page.output.isNotEmpty()) {
                                    val text = if (initial && startedMidCapture) {
                                        "…\n${page.output}"
                                    } else {
                                        page.output
                                    }
                                    val replace = initial
                                    initial = false
                                    post { appendShellOutput(sessionID, key, shellID, text, replace) }
                                }
                                cursor = page.cursor
                                if (page.cursor >= page.size) break
                            }
                            post { finishShell(sessionID, key, shellID) }
                            return
                        }
                        Thread.sleep(SHELL_POLL_MS)
                    } catch (_: InterruptedException) {
                        return
                    } catch (error: ChatClient.ChatApiException) {
                        if (error.statusCode == 404) {
                            post { finishShell(sessionID, key, shellID) }
                            return
                        }
                        if (!retry(++failures)) return
                    } catch (_: Exception) {
                        if (!retry(++failures)) return
                    }
                }
            } finally {
                post {
                    if (shellFollowers[key] === this) shellFollowers.remove(key)
                }
            }
        }

        private fun retry(failures: Int): Boolean {
            val doublings = (failures - 1).coerceIn(0, 4)
            val delay = minOf(30_000L, 1_500L * (1 shl doublings))
            return try {
                Thread.sleep(delay)
                !stopped
            } catch (_: InterruptedException) {
                false
            }
        }
    }

    // ------------------------------------------------------------------ composer

    /** Keep the text of the session we are leaving, so switching back restores it. */
    private fun saveDraft() {
        val id = composerSessionId ?: session?.id ?: return
        OpenCodeSettings.setChatDraft(activity, id, composer.text?.toString().orEmpty())
    }

    /** Show [id]'s saved draft, or an empty composer when there is none. */
    private fun restoreDraft(id: String?) {
        composerSessionId = id
        fileMentions.clear()
        agentMentions.clear()
        skillMentions.clear()
        chosenCommand = null
        hideSuggestions()
        val text = OpenCodeSettings.chatDraft(activity, id)
        composer.setText(text)
        composer.setSelection(text.length)
        updateSendState()
    }

    /** The `/` or `@` token the caret currently sits in, or null when there is none. */
    private fun activeTrigger(): ComposerTrigger? {
        val text = composer.text?.toString() ?: return null
        val startSel = composer.selectionStart
        val endSel = composer.selectionEnd
        if (startSel < 0 || startSel != endSel) return null
        return composerTrigger(text, startSel)
    }

    private fun hideSuggestions() {
        suggestionRequest++
        suggestionsPanel.visibility = View.GONE
        suggestionsPanel.removeAllViews()
    }

    /**
     * Refresh the slash-command / `@file` list for the token at the caret. Commands are fetched
     * once per directory; files are found by the server as the query grows and cached by query.
     */
    private fun updateAutocomplete() {
        if (dictating) {
            hideSuggestions()
            return
        }
        val trigger = activeTrigger()
        if (trigger == null) {
            hideSuggestions()
            return
        }
        val active = client ?: run {
            hideSuggestions()
            return
        }
        val directory = session?.directory ?: OpenCodeSettings.workspaceDir(activity)
        if (trigger.kind == '/') {
            if (commandDirectory == directory) {
                showCommandSuggestions(trigger, commandCatalog)
            } else if (!loadingCommands) {
                loadingCommands = true
                background {
                    val commands = runCatching { active.commands(directory) }.getOrDefault(emptyList())
                    post {
                        loadingCommands = false
                        commandDirectory = directory
                        commandCatalog = commands
                        updateAutocomplete()
                    }
                }
            }
            return
        }
        if (mentionDirectory != directory && !loadingMentionCatalog) {
            loadingMentionCatalog = true
            background {
                val agents = runCatching { active.mentionAgents(directory) }.getOrDefault(emptyList())
                val skills = runCatching { active.skills(directory) }.getOrDefault(emptyList())
                post {
                    loadingMentionCatalog = false
                    mentionDirectory = directory
                    agentCatalog = agents
                    skillCatalog = skills
                    updateAutocomplete()
                }
            }
        }
        val key = directory + "\u0000" + trigger.query
        fileSuggestionCache[key]?.let { files ->
            showMentionSuggestions(trigger, files)
            return
        }
        val request = ++suggestionRequest
        background {
            val files = runCatching { active.findFiles(directory, trigger.query, 12) }
                .getOrDefault(emptyList())
            post {
                if (request != suggestionRequest) return@post
                if (fileSuggestionCache.size > 40) fileSuggestionCache.clear()
                fileSuggestionCache[key] = files
                val now = activeTrigger()
                if (now == trigger) showMentionSuggestions(trigger, files) else updateAutocomplete()
            }
        }
    }

    private fun showCommandSuggestions(trigger: ComposerTrigger, commands: List<ChatClient.CommandOption>) {
        val query = trigger.query.lowercase(Locale.ROOT)
        val matches = commands
            .filter { it.name.lowercase(Locale.ROOT).startsWith(query) }
            .take(6)
        if (matches.isEmpty()) {
            hideSuggestions()
            return
        }
        paintSuggestions(
            matches.map { command ->
                Suggestion(
                    title = "/" + command.name,
                    subtitle = command.description.ifBlank { null },
                    replace = "/" + command.name + " ",
                    command = command.name,
                )
            },
        )
    }

    private fun showMentionSuggestions(trigger: ComposerTrigger, files: List<ChatClient.FileOption>) {
        val query = trigger.query.lowercase(Locale.ROOT)
        val items = ArrayList<Suggestion>()
        files.take(4).forEach { file ->
            val token = "@" + file.relativePath
            val folder = file.relativePath.substringBeforeLast('/', "")
            items += Suggestion(
                title = token,
                subtitle = folder.ifBlank { null },
                replace = "$token ",
                file = file,
            )
        }
        agentCatalog
            .filter { it.name.lowercase(Locale.ROOT).startsWith(query) }
            .take(2)
            .forEach { agent ->
                items += Suggestion(
                    title = "@" + agent.name,
                    subtitle = listOf("agent", agent.description)
                        .filter { it.isNotBlank() }
                        .joinToString(" · "),
                    replace = "@" + agent.name + " ",
                    agent = agent,
                )
            }
        skillCatalog
            .filter { it.name.lowercase(Locale.ROOT).startsWith(query) }
            .take(2)
            .forEach { skill ->
                items += Suggestion(
                    title = "@" + skill.name,
                    subtitle = listOf("skill", skill.description)
                        .filter { it.isNotBlank() }
                        .joinToString(" · "),
                    replace = "@" + skill.name + " ",
                    skill = skill,
                )
            }
        if (items.isEmpty()) {
            hideSuggestions()
            return
        }
        paintSuggestions(items.take(6))
    }

    private fun paintSuggestions(items: List<Suggestion>) {
        suggestionsPanel.removeAllViews()
        val card = ChatUi.card(activity)
        val list = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(6), dp(2), dp(6), dp(2))
        }
        items.forEach { item ->
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(10), dp(6), dp(10), dp(6))
                isClickable = true
                setOnClickListener { pickSuggestion(item) }
            }
            row.addView(
                ChatUi.text(
                    activity,
                    item.title,
                    14f,
                    ChatUi.onSurface(activity),
                    mono = item.file != null,
                ),
            )
            item.subtitle?.takeIf { it.isNotBlank() }?.let { subtitle ->
                row.addView(ChatUi.text(activity, subtitle, 11f, ChatUi.onSurfaceVariant(activity)))
            }
            list.addView(row)
        }
        card.addView(list)
        suggestionsPanel.addView(card)
        suggestionsPanel.visibility = View.VISIBLE
    }

    private fun pickSuggestion(item: Suggestion) {
        val text = composer.text?.toString() ?: return
        val trigger = activeTrigger() ?: return
        val updated = text.substring(0, trigger.start) + item.replace + text.substring(trigger.end)
        composer.setText(updated)
        composer.setSelection(trigger.start + item.replace.length)
        item.file?.let { file -> fileMentions["@" + file.relativePath] = file }
        item.command?.let { chosenCommand = it }
        item.agent?.let { agent -> agentMentions["@" + agent.name] = agent }
        item.skill?.let { skill -> skillMentions["@" + skill.name] = skill }
        hideSuggestions()
        updateSendState()
    }

    /** Mention files for the `@path` tokens still present in [text]. */
    private fun mentionsIn(text: String): List<ChatClient.MentionFile> {
        if (fileMentions.isEmpty()) return emptyList()
        val result = ArrayList<ChatClient.MentionFile>()
        for ((token, file) in fileMentions) {
            val start = text.indexOf(token)
            if (start < 0) continue
            val end = start + token.length
            if (start > 0 && !text[start - 1].isWhitespace()) continue
            if (end < text.length && !text[end].isWhitespace()) continue
            result += ChatClient.MentionFile(
                uri = mentionFileUri(file.absolutePath),
                name = file.name,
                description = file.relativePath,
                start = start,
                end = end,
            )
        }
        return result
    }

    private fun agentMentionsIn(text: String): List<ChatClient.MentionTarget> =
        targetsIn(text, agentMentions.mapValues { it.value.id })

    private fun skillMentionsIn(text: String): List<ChatClient.MentionTarget> =
        targetsIn(text, skillMentions.mapValues { it.value.id })

    private fun targetsIn(
        text: String,
        tokens: Map<String, String>,
    ): List<ChatClient.MentionTarget> {
        if (tokens.isEmpty()) return emptyList()
        val result = ArrayList<ChatClient.MentionTarget>()
        for ((token, id) in tokens) {
            val start = text.indexOf(token)
            if (start < 0) continue
            val end = start + token.length
            if (start > 0 && !text[start - 1].isWhitespace()) continue
            if (end < text.length && !text[end].isWhitespace()) continue
            result += ChatClient.MentionTarget(id, start, end)
        }
        return result
    }

    /** The command name and arguments when [text] starts with a known slash command. */
    private fun commandFor(text: String): Pair<String, String>? =
        splitSlashCommand(text, chosenCommand, commandCatalog)

    private fun send(delivery: String? = null) {
        if (dictating) cancelDictation()
        val text = composer.text?.toString()?.trim().orEmpty()
        val attachments = pendingAttachments.toList()
        if (text.isEmpty() && attachments.isEmpty()) return
        val active = client ?: return
        val command = commandFor(text)
        val sentText = command?.second ?: text
        val mentions = mentionsIn(sentText)
        val agentTargets = agentMentionsIn(sentText)
        val skillTargets = skillMentionsIn(sentText)
        composer.setText("")
        OpenCodeSettings.setChatDraft(activity, composerSessionId ?: session?.id, "")
        pendingAttachments.clear()
        renderAttachments()
        updateSendState()
        acknowledgeSend()
        optimisticRunning = true
        sentAt = System.currentTimeMillis()
        val names = attachments.map { it.name }
        val current = session
        if (current == null) {
            val directory = OpenCodeSettings.workspaceDir(activity)
            background {
                val created = try {
                    active.createSession(directory)
                } catch (e: Exception) {
                    post { sendFailed(e, text, attachments) }
                    return@background
                }
                val outgoing = try {
                    prepareAttachments(attachments)
                } catch (e: Exception) {
                    post { sendFailed(e, text, attachments) }
                    return@background
                }
                post {
                    if (released) return@post
                    session = created
                    OpenCodeSettings.markChatRead(activity, created.id, created.updated)
                    composerSessionId = created.id
                    latestRows = listOf(
                        userRow(text, names, created.agent, created.modelLabel),
                    )
                    olderRows = emptyList()
                    olderCursor = null
                    listener.onSessionChanged(created.id, created.directory)
                    render(scroll = true)
                }
                try {
                    if (command != null) {
                        active.runCommand(
                            created.id,
                            command.first,
                            command.second,
                            outgoing,
                            mentions,
                            agentTargets,
                            skillTargets,
                            delivery,
                        )
                    } else {
                        active.sendPrompt(
                            created.id,
                            text,
                            outgoing,
                            mentions,
                            agentTargets,
                            skillTargets,
                            delivery,
                        )
                    }
                    post { scheduleRefresh(350) }
                } catch (e: Exception) {
                    post { sendFailed(e, text, attachments) }
                }
            }
            return
        }
        // A queued prompt is not in the transcript yet; it waits in the inbox dock, so an
        // optimistic row would vanish on the next refresh and look like a lost message.
        if (delivery != "queue") {
            latestRows = latestRows + userRow(
                text,
                names,
                current.agent,
                current.modelLabel,
            )
            render(scroll = true)
        }
        background {
            val outgoing = try {
                prepareAttachments(attachments)
            } catch (e: Exception) {
                post { sendFailed(e, text, attachments) }
                return@background
            }
            try {
                if (command != null) {
                    active.runCommand(
                        current.id,
                        command.first,
                        command.second,
                        outgoing,
                        mentions,
                        agentTargets,
                        skillTargets,
                        delivery,
                    )
                } else {
                    active.sendPrompt(
                        current.id,
                        text,
                        outgoing,
                        mentions,
                        agentTargets,
                        skillTargets,
                        delivery,
                    )
                }
                post { scheduleRefresh(350) }
            } catch (e: Exception) {
                post { sendFailed(e, text, attachments) }
            }
        }
    }

    /**
     * Re-send the most recent prompt. The server API has no revert call, so a retry is a fresh
     * turn with the same text; attachments cannot be reconstructed from the transcript and are
     * left out on purpose.
     */
    private fun resendLastPrompt() {
        if (session == null) {
            listener.onShowSnack("Chưa có cuộc trò chuyện nào được chọn.")
            return
        }
        if (isRunning()) {
            listener.onShowSnack("Phiên đang chạy, hãy dừng lượt hiện tại trước khi gửi lại.")
            return
        }
        if (composer.text?.toString()?.isNotBlank() == true || pendingAttachments.isNotEmpty()) {
            listener.onShowSnack("Hãy gửi hoặc xoá nội dung đang nhập trước khi gửi lại.")
            return
        }
        val last = latestRows.filterIsInstance<ChatRow.User>().lastOrNull()
            ?: olderRows.filterIsInstance<ChatRow.User>().lastOrNull()
        val text = last?.text?.trim().orEmpty()
        if (text.isEmpty()) {
            listener.onShowSnack("Không tìm thấy tin nhắn trước đó để gửi lại.")
            return
        }
        composer.setText(text)
        composer.setSelection(text.length)
        send()
    }

    private fun userRow(
        text: String,
        attachments: List<String>,
        agent: String,
        model: String,
    ): ChatRow.User = ChatRow.User(
        key = "local-${System.nanoTime()}",
        text = text,
        attachments = attachments,
        agent = agent,
        model = model,
        time = System.currentTimeMillis(),
    )

    private fun sendFailed(
        error: Throwable,
        text: String,
        attachments: List<PendingAttachment> = emptyList(),
    ) {
        optimisticRunning = false
        sentAt = 0L
        // The composer was cleared for the optimistic send; give the user back both the text and
        // the files so a transient failure does not silently drop an attachment.
        if (attachments.isNotEmpty()) {
            pendingAttachments.clear()
            pendingAttachments += attachments
            renderAttachments()
        }
        render()
        if (composer.text.isNullOrBlank() && text.isNotBlank()) {
            composer.setText(text)
            updateSendState()
        }
        OpenCodeSettings.setChatDraft(activity, composerSessionId ?: session?.id, text)
        listener.onShowSnack(error.message ?: "Không gửi được tin nhắn.")
    }

    // ------------------------------------------------------------------ attachments

    private fun addAttachments(uris: List<Uri>) {
        if (released || uris.isEmpty()) return
        val room = MAX_ATTACHMENTS - pendingAttachments.size
        if (room <= 0) {
            listener.onShowSnack("Chỉ đính kèm tối đa $MAX_ATTACHMENTS tệp.")
            return
        }
        // Read the current total on the UI thread; the background pass must not iterate the live
        // list while the user adds or removes chips.
        val existingBytes = pendingAttachments.fold(0L) { sum, item -> sum + item.size }
        executor.execute {
            val resolved = ArrayList<PendingAttachment>()
            var total = existingBytes
            for (uri in uris.take(room)) {
                val item = describeAttachment(uri) ?: continue
                if (total + item.size > MAX_TOTAL_ATTACHMENT_BYTES) {
                    continue
                }
                resolved += item
                total += item.size
            }
            post {
                if (released) return@post
                pendingAttachments += resolved
                renderAttachments()
                updateSendState()
                if (resolved.isEmpty()) {
                    listener.onShowSnack("Không đọc được tệp đã chọn hoặc tệp quá lớn.")
                }
            }
        }
    }

    private fun describeAttachment(uri: Uri): PendingAttachment? = try {
        val resolver = activity.contentResolver
        var name = uri.lastPathSegment.orEmpty().ifBlank { "attachment" }
        var size = 0L
        resolver.query(
            uri,
            arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
            null,
            null,
            null,
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (nameIndex >= 0 && !cursor.isNull(nameIndex)) {
                    cursor.getString(nameIndex)?.takeIf { it.isNotBlank() }?.let { name = it }
                }
                val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) {
                    size = cursor.getLong(sizeIndex).coerceAtLeast(0L)
                }
            }
        }
        if (size > MAX_ATTACHMENT_BYTES) null
        else PendingAttachment(
            uri = uri,
            name = name.substringAfterLast('/'),
            mime = resolver.getType(uri) ?: "application/octet-stream",
            size = size,
        )
    } catch (e: Exception) {
        null
    }

    private fun prepareAttachments(
        attachments: List<PendingAttachment>,
    ): List<ChatClient.OutgoingAttachment> {
        if (attachments.isEmpty()) return emptyList()
        val result = ArrayList<ChatClient.OutgoingAttachment>(attachments.size)
        var total = 0L
        for (attachment in attachments) {
            val stream = activity.contentResolver.openInputStream(attachment.uri)
                ?: throw ChatClient.ChatApiException("Không đọc được tệp ${attachment.name}")
            val bytes = stream.use { it.readBytes() }
            total += bytes.size
            if (bytes.size > MAX_ATTACHMENT_BYTES || total > MAX_TOTAL_ATTACHMENT_BYTES) {
                throw ChatClient.ChatApiException("Tệp đính kèm quá lớn: ${attachment.name}")
            }
            result += ChatClient.OutgoingAttachment(attachment.name, attachment.mime, bytes)
        }
        return result
    }

    private fun renderAttachments() {
        val previousCount = attachmentsRow.childCount
        attachmentsRow.removeAllViews()
        pendingAttachments.forEachIndexed { index, attachment ->
            val chip = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = ContextCompat.getDrawable(activity, R.drawable.bg_chip)
                setPadding(dp(8), dp(2), dp(4), dp(2))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { rightMargin = dp(6) }
            }
            chip.addView(
                ChatUi.text(activity, attachment.name, 12f, ChatUi.onSurface(activity)).apply {
                    typeface = Typeface.MONOSPACE
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.MIDDLE
                    setPadding(0, 0, dp(4), 0)
                },
            )
            chip.addView(
                AppCompatImageButton(activity).apply {
                    setImageResource(R.drawable.ic_close)
                    background = null
                    ImageViewCompat.setImageTintList(
                        this,
                        ColorStateList.valueOf(ChatUi.outline(activity)),
                    )
                    contentDescription = "Bỏ đính kèm ${attachment.name}"
                    setPadding(dp(3), dp(3), dp(3), dp(3))
                    layoutParams = LinearLayout.LayoutParams(dp(22), dp(22))
                    setOnClickListener {
                        pendingAttachments.remove(attachment)
                        renderAttachments()
                        updateSendState()
                    }
                },
            )
            attachmentsRow.addView(chip)
            // Only a newly appended chip slides in; a removal re-renders the remaining chips
            // without animating them all over again.
            if (index >= previousCount) {
                chip.alpha = 0f
                chip.translationX = dp(12).toFloat()
                chip.animate()
                    .alpha(1f)
                    .translationX(0f)
                    .setDuration(180L)
                    .setInterpolator(DecelerateInterpolator())
                    .start()
            }
        }
        fadeView(attachmentsScroll, pendingAttachments.isNotEmpty())
    }

    private fun stopRunning() {
        val active = client ?: return
        val id = session?.id ?: return
        optimisticRunning = false
        background {
            active.interrupt(id)
            post {
                listener.onShowSnack("Đã dừng lượt chạy.")
                scheduleRefresh(300)
            }
        }
    }

    // ------------------------------------------------------------------ sessions

    private fun createNewSession() {
        val active = client ?: return
        val directory = session?.directory?.takeIf { it.isNotBlank() }
            ?: OpenCodeSettings.workspaceDir(activity)
        saveDraft()
        cancelDictation()
        dismissShellSheet()
        background {
            val created = active.createSession(directory)
            post {
                session = created
                OpenCodeSettings.markChatRead(activity, created.id, created.updated)
                latestRows = emptyList()
                olderRows = emptyList()
                olderCursor = null
                pendingPermissions = emptyList()
                pendingForms = emptyList()
                pendingInputs = emptyList()
                restoreDraft(created.id)
                pendingComposerText?.let { text ->
                    pendingComposerText = null
                    composer.setText(text)
                    composer.setSelection(text.length)
                }
                listener.onSessionChanged(created.id, created.directory)
                render(scroll = true)
                listener.onShowSnack("Đã tạo cuộc trò chuyện mới.")
                composer.requestFocus()
            }
        }
    }

    private fun showSessionMenu(anchor: View) {
        if (session == null) {
            listener.onShowSnack("Chưa có cuộc trò chuyện nào được chọn.")
            return
        }
        val popup = PopupMenu(activity, anchor)
        popup.menu.add(0, 1, 0, "Đổi tên")
        popup.menu.add(0, 2, 1, "Nén ngữ cảnh")
        popup.menu.add(0, 3, 2, "Lưu trữ")
        popup.menu.add(0, 4, 3, "Xoá")
        popup.menu.add(0, 5, 4, "Xuất Markdown")
        popup.menu.add(0, 6, 5, "Xuất JSON")
        popup.menu.add(0, 7, 6, "Phiên con")
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> renameCurrentSession()
                2 -> compactCurrentSession()
                3 -> archiveCurrentSession()
                4 -> deleteCurrentSession()
                5 -> exportCurrentSession("md")
                6 -> exportCurrentSession("json")
                7 -> showChildSessionsDialog()
            }
            true
        }
        popup.show()
    }

    /**
     * Lists the sessions spawned by this transcript's `task`/`subagent` calls. The reference's
     * background-work panel also shows shells; this dialog is the same door for child transcripts,
     * with a running marker while the server reports them active.
     */
    private fun showChildSessionsDialog() {
        val active = client ?: return
        val current = session ?: return
        listener.onShowSnack("Đang tải phiên con…")
        background {
            val children = runCatching { active.childSessions(current.id) }.getOrDefault(emptyList())
            post {
                if (children.isEmpty()) {
                    listener.onShowSnack("Phiên này không có phiên con.")
                    return@post
                }
                val labels = children.map { child ->
                    val running = if (child.running) "● đang chạy · " else ""
                    running + child.displayTitle
                }.toTypedArray()
                MaterialAlertDialogBuilder(activity)
                    .setTitle("Phiên con (${children.size})")
                    .setItems(labels) { _, which ->
                        children.getOrNull(which)?.let { openChildSession(it.id) }
                    }
                    .setNegativeButton("Đóng", null)
                    .show()
            }
        }
    }

    private fun renameCurrentSession() {
        val active = client ?: return
        val current = session ?: return
        val input = EditText(activity).apply {
            setText(current.displayTitle)
            setSelection(text.length)
            setSingleLine()
        }
        val frame = FrameLayout(activity).apply {
            setPadding(dp(20), dp(4), dp(20), 0)
            addView(input)
        }
        MaterialAlertDialogBuilder(activity)
            .setTitle("Đổi tên cuộc trò chuyện")
            .setView(frame)
            .setPositiveButton("Lưu") { _, _ ->
                val title = input.text?.toString()?.trim().orEmpty()
                if (title.isEmpty()) return@setPositiveButton
                background {
                    active.renameSession(current.id, title)
                    post {
                        if (session?.id == current.id) {
                            session = session?.copy(title = title)
                            render()
                        }
                        listener.onShowSnack("Đã đổi tên cuộc trò chuyện.")
                    }
                }
            }
            .setNegativeButton("Huỷ", null)
            .show()
    }

    /**
     * Fetch the session transfer payload, turn it into Markdown or JSON, write it to the cache and
     * hand the file to the system share sheet. The server is the source of the transcript, so an
     * export includes messages that were paginated out of the open screen.
     */
    private fun exportCurrentSession(extension: String) {
        val active = client ?: return
        val current = session ?: return
        listener.onShowSnack("Đang chuẩn bị bản xuất…")
        background {
            val root = try {
                active.exportSession(current.id)
            } catch (e: Exception) {
                post {
                    listener.onShowSnack(e.message ?: "Không xuất được cuộc trò chuyện.")
                }
                return@background
            }
            val content = if (extension == "json") {
                sessionExportJson(root)
            } else {
                sessionExportMarkdown(root)
            }
            val file = try {
                val directory = File(activity.cacheDir, "exports")
                if (!directory.isDirectory && !directory.mkdirs()) {
                    throw IllegalStateException("Không tạo được thư mục xuất.")
                }
                File(
                    directory,
                    sessionExportFileName(current.displayTitle, extension),
                ).apply { writeText(content) }
            } catch (e: Exception) {
                post {
                    listener.onShowSnack(e.message ?: "Không ghi được tệp xuất.")
                }
                return@background
            }
            post {
                try {
                    val uri = FileProvider.getUriForFile(
                        activity,
                        activity.packageName + ".files",
                        file,
                    )
                    val intent = Intent(Intent.ACTION_SEND).apply {
                        type = if (extension == "json") "application/json" else "text/markdown"
                        putExtra(Intent.EXTRA_STREAM, uri)
                        putExtra(Intent.EXTRA_SUBJECT, current.displayTitle)
                        clipData = ClipData.newUri(activity.contentResolver, file.name, uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    activity.startActivity(Intent.createChooser(intent, "Chia sẻ cuộc trò chuyện"))
                } catch (e: Exception) {
                    listener.onShowSnack(e.message ?: "Không mở được khay chia sẻ.")
                }
            }
        }
    }

    private fun compactCurrentSession() {
        val active = client ?: return
        val current = session ?: return
        background {
            active.compactSession(current.id)
            post {
                listener.onShowSnack("Đang nén ngữ cảnh…")
                scheduleRefresh(500)
            }
        }
    }

    private fun archiveCurrentSession() {
        val active = client ?: return
        val current = session ?: return
        MaterialAlertDialogBuilder(activity)
            .setTitle("Lưu trữ cuộc trò chuyện")
            .setMessage("Cuộc trò chuyện sẽ được ẩn khỏi danh sách nhưng không bị xoá.")
            .setPositiveButton("Lưu trữ") { _, _ ->
                background {
                    active.archiveSession(current.id)
                    post {
                        session = null
                        latestRows = emptyList()
                        olderRows = emptyList()
                        olderCursor = null
                        loadSessions(null)
                    }
                }
            }
            .setNegativeButton("Huỷ", null)
            .show()
    }

    private fun deleteCurrentSession() {
        val active = client ?: return
        val current = session ?: return
        MaterialAlertDialogBuilder(activity)
            .setTitle("Xoá cuộc trò chuyện")
            .setMessage("Cuộc trò chuyện sẽ bị xoá khỏi máy chủ. Không thể hoàn tác.")
            .setPositiveButton("Xoá") { _, _ ->
                background {
                    active.deleteSession(current.id)
                    post {
                        session = null
                        latestRows = emptyList()
                        olderRows = emptyList()
                        olderCursor = null
                        loadSessions(null)
                        listener.onShowSnack("Đã xoá cuộc trò chuyện.")
                    }
                }
            }
            .setNegativeButton("Huỷ", null)
            .show()
    }

    // ------------------------------------------------------------------ model / agent

    private fun showModelDialog() {
        val active = client ?: return
        val current = session ?: run {
            listener.onShowSnack("Hãy tạo hoặc chọn một cuộc trò chuyện trước.")
            return
        }
        background {
            val models = runCatching { active.models(current.directory) }.getOrDefault(emptyList())
            val default = runCatching { active.defaultModel(current.directory) }.getOrNull()
            post {
                if (released) return@post
                if (session?.id != current.id) return@post
                if (models.isEmpty()) {
                    listener.onShowSnack("Máy chủ chưa cung cấp mô hình nào.")
                    return@post
                }
                // The picker may have fresher data than the chip catalog; adopt it.
                composerCatalogDirectory = current.directory
                composerCatalogLoading = null
                composerModels = models
                if (default != null) composerDefaultModel = default
                updateSessionLabels()

                val selected = models.firstOrNull { model ->
                    if (current.modelId.isNotBlank()) {
                        model.modelId == current.modelId &&
                            (current.providerId.isBlank() || model.providerId == current.providerId)
                    } else {
                        default?.let {
                            model.modelId == it.modelId && model.providerId == it.providerId
                        } == true
                    }
                }
                val rows = ArrayList<View>(models.size)
                var dialog: Dialog? = null
                models.forEach { model ->
                    val isSelected = selected?.let {
                        it.modelId == model.modelId && it.providerId == model.providerId
                    } == true
                    val detail = buildString {
                        append(model.providerId)
                        if (model.variants.isNotEmpty()) {
                            append(" · ")
                            append(model.variants.size)
                            append(" biến thể")
                        }
                        if (isSelected) append(" · Đang dùng")
                    }
                    rows += pickerOption(
                        icon = R.drawable.ic_model,
                        accent = ChatUi.primary(activity),
                        title = model.label,
                        detail = detail,
                        selected = isSelected,
                    ) {
                        dialog?.dismiss()
                        chooseVariant(model)
                    }
                }
                val body = pickerDialogContent(
                    icon = R.drawable.ic_model,
                    accent = ChatUi.primary(activity),
                    title = "Chọn mô hình",
                    subtitle = "Đang dùng: " +
                        ComposerLabels.modelValue(current, models, default),
                    rows = rows,
                )
                dialog = MaterialAlertDialogBuilder(activity)
                    .setView(body)
                    .setNegativeButton("Đóng", null)
                    .show()
            }
        }
    }

    private fun chooseVariant(model: ChatClient.ModelOption) {
        val current = session ?: return
        if (model.variants.isEmpty()) {
            applyModel(model, null)
            return
        }
        val sameModel = current.modelId == model.modelId &&
            (current.providerId.isBlank() || current.providerId == model.providerId)
        val currentVariant = if (sameModel) {
            current.variant?.takeIf { it.isNotBlank() && it != "default" }
        } else {
            null
        }
        val rows = ArrayList<View>(model.variants.size + 1)
        var dialog: Dialog? = null
        rows += pickerOption(
            icon = R.drawable.ic_model,
            accent = ChatUi.primary(activity),
            title = "Mặc định",
            detail = "Không chỉ định biến thể",
            selected = currentVariant.isNullOrBlank(),
        ) {
            dialog?.dismiss()
            applyModel(model, null)
        }
        model.variants.forEach { variant ->
            rows += pickerOption(
                icon = R.drawable.ic_model,
                accent = ChatUi.primary(activity),
                title = ComposerLabels.fromIdentifier(variant),
                detail = "Biến thể: $variant",
                selected = currentVariant == variant,
            ) {
                dialog?.dismiss()
                applyModel(model, variant)
            }
        }
        val body = pickerDialogContent(
            icon = R.drawable.ic_model,
            accent = ChatUi.primary(activity),
            title = "Biến thể",
            subtitle = model.label,
            rows = rows,
        )
        dialog = MaterialAlertDialogBuilder(activity)
            .setView(body)
            .setNegativeButton("Huỷ", null)
            .show()
    }

    private fun applyModel(model: ChatClient.ModelOption, variant: String?) {
        val active = client ?: return
        val current = session ?: return
        background {
            active.switchModel(current.id, model, variant)
            post {
                if (session?.id == current.id) {
                    session = session?.copy(
                        modelId = model.modelId,
                        providerId = model.providerId,
                        variant = variant,
                    )
                    render()
                }
                listener.onShowSnack("Đã chuyển sang ${model.label}.")
                scheduleRefresh(300)
            }
        }
    }

    private fun showAgentDialog() {
        val active = client ?: return
        val current = session ?: run {
            listener.onShowSnack("Hãy tạo hoặc chọn một cuộc trò chuyện trước.")
            return
        }
        background {
            val agents = runCatching { active.agents(current.directory) }.getOrDefault(emptyList())
            post {
                if (released) return@post
                if (session?.id != current.id) return@post
                if (agents.isEmpty()) {
                    listener.onShowSnack("Máy chủ chưa cung cấp tác nhân nào.")
                    return@post
                }
                composerCatalogDirectory = current.directory
                composerCatalogLoading = null
                composerAgents = agents
                updateSessionLabels()

                val currentId = current.agent.ifBlank { "build" }
                val rows = ArrayList<View>(agents.size)
                var dialog: Dialog? = null
                agents.forEach { agent ->
                    val isSelected = agent.id == currentId
                    val detail = buildString {
                        if (agent.description.isNotBlank()) append(agent.description)
                        if (isSelected) {
                            if (isNotEmpty()) append(" · ")
                            append("Đang dùng")
                        }
                    }
                    rows += pickerOption(
                        icon = R.drawable.ic_agent,
                        accent = ChatUi.secondary(activity),
                        title = agent.name,
                        detail = detail,
                        selected = isSelected,
                    ) {
                        dialog?.dismiss()
                        applyAgent(agent)
                    }
                }
                val body = pickerDialogContent(
                    icon = R.drawable.ic_agent,
                    accent = ChatUi.secondary(activity),
                    title = "Chọn tác nhân",
                    subtitle = "Đang dùng: " + ComposerLabels.agentValue(current, agents),
                    rows = rows,
                )
                dialog = MaterialAlertDialogBuilder(activity)
                    .setView(body)
                    .setNegativeButton("Đóng", null)
                    .show()
            }
        }
    }

    private fun applyAgent(agent: ChatClient.AgentOption) {
        val active = client ?: return
        val current = session ?: return
        background {
            active.switchAgent(current.id, agent.id)
            post {
                if (session?.id == current.id) {
                    session = session?.copy(agent = agent.id)
                    render()
                }
                listener.onShowSnack("Đã chuyển sang tác nhân ${agent.name}.")
                scheduleRefresh(300)
            }
        }
    }

    /**
     * The shared shell of both pickers: an icon badge, the role title, the active value, then the
     * option rows in a height-capped scroll so a long provider list cannot push the buttons away.
     */
    private fun pickerDialogContent(
        icon: Int,
        accent: Int,
        title: String,
        subtitle: String,
        rows: List<View>,
    ): View {
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(10))
        }
        header.addView(
            pickerBadge(icon, accent, 40),
            LinearLayout.LayoutParams(dp(40), dp(40)).apply { marginEnd = dp(12) },
        )
        val titles = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        titles.addView(
            TextView(activity).apply {
                text = title
                setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 18f)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(ChatUi.onSurface(activity))
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            },
        )
        titles.addView(
            TextView(activity).apply {
                text = subtitle
                setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12f)
                setTextColor(ChatUi.onSurfaceVariant(activity))
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, dp(2), 0, 0)
            },
        )
        header.addView(titles)
        content.addView(header)
        content.addView(
            View(activity).apply {
                setBackgroundColor(ChatUi.withAlpha(ChatUi.outline(activity), 0x22))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    dp(1),
                ).apply {
                    marginStart = dp(16)
                    marginEnd = dp(16)
                }
            },
        )
        val list = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(6), dp(6), dp(6), dp(6))
        }
        rows.forEach { list.addView(it) }
        val scroll = MaxHeightScrollView(
            activity,
            (activity.resources.displayMetrics.heightPixels * 0.58f).toInt(),
        ).apply {
            isFillViewport = false
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            addView(
                list,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
        content.addView(
            scroll,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        return content
    }

    private fun pickerOption(
        icon: Int,
        accent: Int,
        title: String,
        detail: String,
        selected: Boolean,
        onClick: () -> Unit,
    ): View = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        isClickable = true
        isFocusable = true
        minimumHeight = dp(58)
        setPadding(dp(10), dp(8), dp(10), dp(8))
        background = roundedRect(
            if (selected) ChatUi.withAlpha(accent, 0x14) else Color.TRANSPARENT,
            14,
        )
        foreground = pickerRipple(14)
        contentDescription = buildString {
            append(title)
            if (detail.isNotBlank()) {
                append(". ")
                append(detail)
            }
            if (selected) append(". Đang dùng")
            append(". Nhấn để chọn.")
        }
        setOnClickListener { onClick() }
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = dp(2) }

        addView(
            pickerBadge(icon, accent, 34),
            LinearLayout.LayoutParams(dp(34), dp(34)).apply { marginEnd = dp(11) },
        )
        val text = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        text.addView(
            TextView(activity).apply {
                this.text = title
                setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 15f)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(ChatUi.onSurface(activity))
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            },
        )
        if (detail.isNotBlank()) {
            text.addView(
                TextView(activity).apply {
                    this.text = detail
                    setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12f)
                    setTextColor(ChatUi.onSurfaceVariant(activity))
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(0, dp(2), 0, 0)
                },
            )
        }
        addView(text)
        if (selected) {
            addView(
                ImageView(activity).apply {
                    setImageResource(R.drawable.ic_check_circle)
                    ImageViewCompat.setImageTintList(
                        this,
                        ColorStateList.valueOf(accent),
                    )
                    scaleType = ImageView.ScaleType.CENTER_INSIDE
                },
                LinearLayout.LayoutParams(dp(20), dp(20)).apply { marginStart = dp(8) },
            )
        }
    }

    private fun pickerBadge(icon: Int, accent: Int, sizeDp: Int): View =
        LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            background = roundedRect(ChatUi.withAlpha(accent, 0x1F), (sizeDp / 3).coerceAtLeast(8))
            addView(
                ImageView(activity).apply {
                    setImageResource(icon)
                    ImageViewCompat.setImageTintList(
                        this,
                        ColorStateList.valueOf(accent),
                    )
                    scaleType = ImageView.ScaleType.CENTER_INSIDE
                },
                LinearLayout.LayoutParams(
                    dp((sizeDp * 0.5f).toInt()),
                    dp((sizeDp * 0.5f).toInt()),
                ),
            )
        }

    private fun roundedRect(color: Int, radiusDp: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(color)
        }

    private fun pickerRipple(radiusDp: Int): android.graphics.drawable.RippleDrawable {
        val mask = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(Color.WHITE)
        }
        return android.graphics.drawable.RippleDrawable(
            ColorStateList.valueOf(ChatUi.withAlpha(ChatUi.primary(activity), 0x26)),
            null,
            mask,
        )
    }

    // ------------------------------------------------------------------ attention

    /**
     * The open session plus any subagents below it. Only walks the tree when the pending list
     * actually mentions another session, so an idle refresh stays at the existing request count.
     */
    private fun sessionFamily(
        active: ChatClient,
        id: String,
        permissions: List<PermissionRequest>,
        forms: List<FormRequest>,
    ): Set<String> {
        val hasForeign = permissions.any { it.sessionID != id } ||
            forms.any { it.sessionID != id && it.sessionID != "global" }
        if (!hasForeign) return setOf(id)
        val descendants = runCatching { active.descendantSessionIds(id) }.getOrDefault(emptySet())
        return descendants + id
    }

    /**
     * Answer search and read-only tool permission prompts automatically when the user opted in,
     * so the agent can look things up without interrupting the conversation. Writes and commands
     * keep asking. Returns the prompts that still need a human. Runs on [executor], like the rest
     * of the network work.
     */
    private fun filterAutoApprovedPermissions(
        active: ChatClient,
        permissions: List<PermissionRequest>,
    ): List<PermissionRequest> {
        if (!OpenCodeSettings.autoApprovePermissions(activity)) return permissions
        val remaining = ArrayList<PermissionRequest>()
        permissions.forEach { permission ->
            if (!canAutoApprove(permission.action)) {
                remaining += permission
                return@forEach
            }
            if (!autoApprovedPermissions.add(permission.id)) return@forEach
            val answered = runCatching {
                active.replyPermission(permission.sessionID, permission.id, "once")
            }.isSuccess
            // A failed reply stays pending and is retried on the next refresh.
            if (!answered) autoApprovedPermissions.remove(permission.id)
        }
        return remaining
    }

    /** Search and read-only tools are safe to answer automatically; writes still ask. */
    private fun canAutoApprove(action: String): Boolean {
        val key = action.trim().lowercase(Locale.getDefault())
        if (key.isEmpty()) return false
        if (key in autoApproveActions) return true
        return key.contains("search") || key.contains("fetch") || key.contains("read")
    }

    private fun replyPermission(request: PermissionRequest, decision: String) {
        val active = client ?: return
        background {
            active.replyPermission(request.sessionID, request.id, decision)
            post {
                pendingPermissions = pendingPermissions.filterNot { it.id == request.id }
                render()
                scheduleRefresh(250)
            }
        }
    }

    private fun showForm(request: FormRequest) {
        val scroll = ScrollView(activity)
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(4), dp(20), dp(4))
        }
        scroll.addView(box)
        val inputs = ArrayList<FieldInput>()
        val fieldViews = ArrayList<FieldView>()
        var updatingVisibility = false
        /** The current page is the index into the currently visible fields. */
        var page = 0
        var renderPage: () -> Unit = {}

        // Fields can carry `when` guards. Conditions are evaluated in declaration order against
        // the answers typed so far, so a hidden field also drops out of the submitted answer.
        fun refreshVisibility() {
            if (updatingVisibility) return
            updatingVisibility = true
            try {
                val answers = LinkedHashMap<String, Any?>()
                for (view in fieldViews) {
                    val visible = view.field.conditions.all { it.matches(answers[it.key]) }
                    view.visible = visible
                    if (visible) {
                        val value = runCatching { view.getter() }.getOrNull()
                        if (value != null && !isBlankAnswer(value)) {
                            answers[view.field.key] = value
                        }
                    }
                }
                renderPage()
            } finally {
                updatingVisibility = false
            }
        }

        request.fields.forEach { field ->
            val start = box.childCount
            val caption = TextView(activity).apply {
                text = (field.title ?: field.key) + if (field.required) " *" else ""
                setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 13f)
                setTextColor(ChatUi.onSurface(activity))
                setPadding(0, dp(10), 0, dp(2))
            }
            box.addView(caption)
            if (!field.description.isNullOrBlank()) {
                box.addView(
                    TextView(activity).apply {
                        text = field.description
                        setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 11f)
                        setTextColor(ChatUi.onSurfaceVariant(activity))
                        setPadding(0, 0, 0, dp(2))
                    },
                )
            }
            when (field.type) {
                "boolean", "external" -> {
                    val external = field.type == "external"
                    if (external && !field.url.isNullOrBlank()) {
                        box.addView(
                            ChatUi.button(activity, "Mở liên kết xác nhận").apply {
                                setOnClickListener { openExternal(field.url) }
                            },
                        )
                    }
                    val check = CheckBox(activity).apply {
                        isChecked = field.defaultBoolean == true
                        text = if (external) {
                            "Tôi đã hoàn thành bước này"
                        } else {
                            field.title ?: field.key
                        }
                    }
                    box.addView(check)
                    if (external) {
                        // The server only accepts `true` for an external step: an unchecked box is
                        // an unanswered form, never a "no".
                        inputs += FieldInput(field.key, true) {
                            if (check.isChecked) true else null
                        }
                    } else {
                        inputs += FieldInput(field.key, field.required) { check.isChecked }
                    }
                }
                "multiselect" -> {
                    val checks = ArrayList<Pair<String, CheckBox>>()
                    field.options.forEach { option ->
                        val check = CheckBox(activity).apply { text = option.label }
                        box.addView(check)
                        checks += option.value to check
                    }
                    val custom = if (field.custom) {
                        EditText(activity).apply {
                            hint = "Khác…"
                            setSingleLine()
                        }.also { box.addView(it) }
                    } else {
                        null
                    }
                    inputs += FieldInput(field.key, field.required) {
                        val array = JSONArray()
                        checks.forEach { (value, check) ->
                            if (check.isChecked) array.put(value)
                        }
                        custom?.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let {
                            array.put(it)
                        }
                        array
                    }
                }
                "number", "integer" -> {
                    val edit = EditText(activity).apply {
                        hint = field.description ?: field.key
                        inputType = if (field.type == "integer") {
                            InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_SIGNED
                        } else {
                            InputType.TYPE_CLASS_NUMBER or
                                InputType.TYPE_NUMBER_FLAG_DECIMAL or
                                InputType.TYPE_NUMBER_FLAG_SIGNED
                        }
                        setText(
                            field.defaultNumber?.let {
                                if (field.type == "integer") it.toLong().toString() else it.toString()
                            }.orEmpty(),
                        )
                    }
                    box.addView(edit)
                    inputs += FieldInput(field.key, field.required) {
                        val raw = edit.text?.toString()?.trim().orEmpty()
                        if (raw.isEmpty()) {
                            null
                        } else if (field.type == "integer") {
                            raw.toLongOrNull()
                        } else {
                            raw.toDoubleOrNull()
                        }
                    }
                }
                else -> {
                    if (field.options.isNotEmpty()) {
                        val group = RadioGroup(activity).apply { orientation = RadioGroup.VERTICAL }
                        val radios = ArrayList<RadioButton>()
                        field.options.forEach { option ->
                            val radio = RadioButton(activity).apply {
                                id = View.generateViewId()
                                text = option.label
                                tag = option.value
                                isChecked = field.defaultText != null && field.defaultText == option.value
                            }
                            radios += radio
                            group.addView(radio)
                        }
                        box.addView(group)
                        val custom = if (field.custom) {
                            EditText(activity).apply { hint = "Khác…" }.also { box.addView(it) }
                        } else {
                            null
                        }
                        inputs += FieldInput(field.key, field.required) {
                            custom?.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }
                                ?: (radios.firstOrNull { it.isChecked }?.tag as? String)
                        }
                    } else {
                        val edit = EditText(activity).apply {
                            hint = field.description ?: field.key
                            setText(field.defaultText.orEmpty())
                            if (field.format == "multiline") {
                                inputType = InputType.TYPE_CLASS_TEXT or
                                    InputType.TYPE_TEXT_FLAG_MULTI_LINE
                                minLines = 2
                            } else {
                                setSingleLine()
                            }
                        }
                        box.addView(edit)
                        inputs += FieldInput(field.key, field.required) {
                            edit.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }
                        }
                    }
                }
            }
            val getter = inputs.lastOrNull { it.key == field.key }?.getter ?: { null }
            fieldViews += FieldView(field, start, box.childCount, getter)
        }

        if (request.fields.isEmpty()) {
            box.addView(
                TextView(activity).apply {
                    text = "Máy chủ không gửi trường nào cho biểu mẫu này."
                    setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 13f)
                    setTextColor(ChatUi.onSurfaceVariant(activity))
                },
            )
        }

        // Only the first field starts visible; page rendering owns the rest from here.
        for (view in fieldViews.drop(1)) {
            for (index in view.start until view.end) {
                box.getChildAt(index)?.visibility = View.GONE
            }
        }

        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(request.title)
            .setView(scroll)
            .setPositiveButton("Gửi", null)
            .setNeutralButton("Quay lại", null)
            .setNegativeButton("Huỷ", null)
            .create()

        fun visiblePages(): List<Int> = fieldViews.indices.filter { fieldViews[it].visible }

        // Typing in a field calls refreshVisibility() for every character. Only paint the parts of
        // the dialog chrome that actually changed: re-setting the title or a button on each key
        // makes Material's dialog re-measure (and visibly jump) while the user is typing.
        var renderedTitle: String? = null
        var renderedPositive: String? = null
        var renderedNeutral: Boolean? = null

        fun updateChrome(titleText: String, positiveText: String, neutralVisible: Boolean) {
            if (renderedTitle != titleText) {
                renderedTitle = titleText
                dialog.setTitle(titleText)
            }
            val positive = runCatching { dialog.getButton(DialogInterface.BUTTON_POSITIVE) }
                .getOrNull()
            if (positive != null && renderedPositive != positiveText) {
                renderedPositive = positiveText
                positive.text = positiveText
            }
            val neutral = runCatching { dialog.getButton(DialogInterface.BUTTON_NEUTRAL) }
                .getOrNull()
            if (neutral != null && renderedNeutral != neutralVisible) {
                renderedNeutral = neutralVisible
                neutral.visibility = if (neutralVisible) View.VISIBLE else View.GONE
            }
        }

        fun setFieldVisible(index: Int, visible: Boolean) {
            val view = fieldViews[index]
            val want = if (visible) View.VISIBLE else View.GONE
            for (child in view.start until view.end) {
                val childView = box.getChildAt(child) ?: continue
                if (childView.visibility != want) childView.visibility = want
            }
        }

        renderPage = render@ {
            val pages = visiblePages()
            if (pages.isEmpty()) {
                page = 0
                fieldViews.indices.forEach { setFieldVisible(it, false) }
                updateChrome(request.title, "Gửi", false)
                return@render
            }
            if (page > pages.lastIndex) page = pages.lastIndex
            if (page < 0) page = 0
            val shown = pages[page]
            fieldViews.indices.forEach { index -> setFieldVisible(index, index == shown) }
            updateChrome(
                if (pages.size > 1) {
                    "${request.title}  (${page + 1}/${pages.size})"
                } else {
                    request.title
                },
                if (page < pages.lastIndex) "Tiếp" else "Gửi",
                page > 0,
            )
        }

        dialog.setOnShowListener {
            dialog.getButton(DialogInterface.BUTTON_NEUTRAL).setOnClickListener {
                if (page > 0) {
                    page--
                    refreshVisibility()
                }
            }
            dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener {
                val pages = visiblePages()
                if (pages.isNotEmpty() && page < pages.lastIndex) {
                    page++
                    refreshVisibility()
                    return@setOnClickListener
                }
                val answer = JSONObject()
                for (input in inputs) {
                    val fieldView = fieldViews.firstOrNull { it.field.key == input.key }
                    if (fieldView != null && !fieldView.visible) continue
                    val value = try {
                        input.getter()
                    } catch (e: Exception) {
                        null
                    }
                    if (isBlankAnswer(value)) {
                        if (input.required) {
                            page = pages.indexOfFirst {
                                fieldViews[it].field.key == input.key
                            }.takeIf { it >= 0 } ?: page
                            refreshVisibility()
                            listener.onShowSnack("Hãy trả lời: ${input.key}")
                            return@setOnClickListener
                        }
                        continue
                    }
                    val field = request.fields.firstOrNull { it.key == input.key }
                    if (field != null) {
                        validateField(field, value)?.let { message ->
                            listener.onShowSnack(message)
                            return@setOnClickListener
                        }
                    }
                    answer.put(input.key, value)
                }
                dialog.dismiss()
                submitForm(request, answer)
            }
            refreshVisibility()
        }
        watchFormInputs(box) { refreshVisibility() }
        dialog.show()
    }

    private fun isBlankAnswer(value: Any?): Boolean = when (value) {
        null -> true
        is String -> value.isBlank()
        is JSONArray -> value.length() == 0
        else -> false
    }

    /**
     * Server-side constraints are checked before posting so a mistyped answer is caught in the
     * dialog instead of coming back as a failed reply. Required/blank is handled by the caller.
     */
    private fun validateField(field: FormField, value: Any?): String? {
        val label = field.title ?: field.key
        when (value) {
            is String -> {
                field.minLength?.let {
                    if (value.codePointCount(0, value.length) < it) {
                        return "$label cần ít nhất $it ký tự"
                    }
                }
                field.maxLength?.let {
                    if (value.codePointCount(0, value.length) > it) {
                        return "$label chỉ được tối đa $it ký tự"
                    }
                }
                if (field.options.isNotEmpty() && !field.custom &&
                    field.options.none { it.value == value }
                ) {
                    return "Hãy chọn một lựa chọn cho $label"
                }
                field.pattern?.let { pattern ->
                    val matches = runCatching { Regex(pattern).containsMatchIn(value) }
                        .getOrDefault(true)
                    if (!matches) return "$label không đúng định dạng"
                }
                if (field.format == "email" && !value.contains("@")) {
                    return "$label không phải email hợp lệ"
                }
                if (field.format == "uri" && !value.contains("://")) {
                    return "$label không phải liên kết hợp lệ"
                }
            }
            is Number -> {
                val number = value.toDouble()
                field.minimum?.let {
                    if (number < it) return "$label phải lớn hơn hoặc bằng $it"
                }
                field.maximum?.let {
                    if (number > it) return "$label phải nhỏ hơn hoặc bằng $it"
                }
                if (field.type == "integer" && number != Math.rint(number)) {
                    return "$label phải là số nguyên"
                }
            }
            is JSONArray -> {
                field.minItems?.let {
                    if (value.length() < it) return "$label cần ít nhất $it mục"
                }
                field.maxItems?.let {
                    if (value.length() > it) return "$label chỉ được tối đa $it mục"
                }
            }
        }
        return null
    }

    /** Re-evaluates conditional fields whenever one of their inputs changes. */
    private fun watchFormInputs(view: View, onChange: () -> Unit) {
        when (view) {
            is RadioGroup -> view.setOnCheckedChangeListener { _, _ -> onChange() }
            is CheckBox -> view.setOnCheckedChangeListener { _, _ -> onChange() }
            is EditText -> view.addTextChangedListener(
                object : TextWatcher {
                    override fun beforeTextChanged(
                        text: CharSequence?,
                        start: Int,
                        count: Int,
                        after: Int,
                    ) = Unit

                    override fun onTextChanged(
                        text: CharSequence?,
                        start: Int,
                        before: Int,
                        count: Int,
                    ) = onChange()

                    override fun afterTextChanged(text: Editable?) = Unit
                },
            )
            is ViewGroup -> for (index in 0 until view.childCount) {
                watchFormInputs(view.getChildAt(index), onChange)
            }
        }
    }

    private fun submitForm(request: FormRequest, answer: JSONObject) {
        val active = client ?: return
        if (!respondingForms.add(request.id)) return
        val directory = session?.directory ?: OpenCodeSettings.workspaceDir(activity)
        // Hide the card as soon as the tap lands: the options are still on screen until the reply
        // returns, and a second tap would otherwise answer the same question twice.
        pendingForms = pendingForms.filterNot { it.id == request.id }
        render()
        background {
            try {
                active.replyForm(request.sessionID, request.id, answer, directory)
                post {
                    respondingForms.remove(request.id)
                    scheduleRefresh(250)
                }
            } catch (error: Exception) {
                // The reply may have landed even though the response was lost. Re-read the
                // pending forms: if this one is gone, the answer settled and there is nothing
                // to show; otherwise put the card back with the failure reason.
                val forms = runCatching { active.forms(directory) }.getOrNull()
                post {
                    respondingForms.remove(request.id)
                    if (forms != null) {
                        pendingForms = forms.filter {
                            it.sessionID in familyIds || it.sessionID == "global" ||
                                it.sessionID == session?.id
                        }
                    } else if (pendingForms.none { it.id == request.id }) {
                        pendingForms = pendingForms + request
                    }
                    val stillWaiting = forms == null || forms.any { it.id == request.id }
                    render(scroll = stillWaiting)
                    if (stillWaiting) {
                        listener.onShowSnack(
                            error.message ?: "Không gửi được câu trả lời, hãy thử lại.",
                        )
                    }
                    scheduleRefresh(250)
                }
            }
        }
    }

    private fun dismissForm(request: FormRequest) {
        val active = client ?: return
        if (!respondingForms.add(request.id)) return
        val directory = session?.directory ?: OpenCodeSettings.workspaceDir(activity)
        pendingForms = pendingForms.filterNot { it.id == request.id }
        render()
        background {
            try {
                active.cancelForm(request.sessionID, request.id, directory = directory)
                post {
                    respondingForms.remove(request.id)
                    scheduleRefresh(250)
                }
            } catch (error: Exception) {
                post {
                    respondingForms.remove(request.id)
                    if (pendingForms.none { it.id == request.id }) {
                        pendingForms = pendingForms + request
                    }
                    render(scroll = true)
                    listener.onShowSnack(
                        error.message ?: "Không bỏ qua được câu hỏi, hãy thử lại.",
                    )
                    scheduleRefresh(250)
                }
            }
        }
    }

    private fun loadEarlier() {
        val active = client ?: return
        val id = session?.id ?: return
        val cursor = olderCursor ?: return
        if (loadingEarlier) return
        loadingEarlier = true
        background {
            val page = active.messages(id, cursor)
            post {
                loadingEarlier = false
                if (session?.id != id) return@post
                val added = page.rows
                if (added.isNotEmpty()) {
                    olderRows = added + olderRows
                }
                olderCursor = if (added.isEmpty()) null else page.nextCursor
                render()
                if (added.isNotEmpty()) {
                    // render() re-submits the list; keep the row the user was looking at in place
                    // instead of jumping to the bottom of the freshly added history.
                    transcript.post { if (!released) transcript.scrollToPosition(added.size) }
                }
            }
        }
    }

    private fun openExternal(url: String?) {
        if (url.isNullOrBlank()) return
        try {
            activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (e: Exception) {
            listener.onShowSnack("Không mở được liên kết: $url")
        }
    }

    private fun openPath(path: String) {
        val value = path.trim()
        if (value.isEmpty()) return
        val file = File(value)
        val resolved = if (file.isAbsolute) {
            file
        } else {
            File(session?.directory ?: OpenCodeSettings.workspaceDir(activity), value)
        }
        listener.onOpenPath(resolved.absolutePath)
    }

    private fun dp(value: Int): Int = ChatUi.dp(activity, value)

    private data class FieldInput(
        val key: String,
        val required: Boolean,
        val getter: () -> Any?,
    )

    /** A field's child range in the dialog plus whether its `when` guards currently pass. */
    private data class FieldView(
        val field: FormField,
        val start: Int,
        val end: Int,
        val getter: () -> Any?,
        var visible: Boolean = true,
    )

    private data class PendingAttachment(
        val uri: Uri,
        val name: String,
        val mime: String,
        val size: Long,
    )

    private companion object {
        const val MAX_ATTACHMENTS = 6
        const val MAX_ATTACHMENT_BYTES = 4L * 1024 * 1024
        const val MAX_TOTAL_ATTACHMENT_BYTES = 8L * 1024 * 1024
        const val DICTATION_RESULT_TIMEOUT = 6_000L

        /** Shell capture pages, and how much of an existing capture the first read shows. */
        const val SHELL_PAGE_BYTES = 64 * 1024
        const val INITIAL_SHELL_TAIL = 32 * 1024
        const val SHELL_POLL_MS = 800L

        /** Rows from the top that trigger the next page of history while scrolling up. */
        const val EARLIER_PREFETCH_ROWS = 3

        /** Hide the jump button once the user is effectively at the bottom. */
        const val JUMP_BUTTON_THRESHOLD_DP = 96
    }
}
