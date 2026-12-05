package com.opencode.android

import android.app.Activity
import android.Manifest
import android.content.ClipData
import android.content.DialogInterface
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.net.Uri
import android.provider.OpenableColumns
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.transition.AutoTransition
import android.transition.TransitionManager
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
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
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Native OpenCode chat.
 *
 * This is the replacement for the loopback WebView: a session drawer, a live transcript, rich
 * tool cards, pending permissions/forms and a composer, all built from ordinary Android Views.
 * The server still runs unchanged on 127.0.0.1; only the client is native.
 *
 * All HTTP work happens on [executor]; the SSE subscription calls back from its own thread and is
 * bounced to the main thread. A transcript replay is deliberately coarse: an event schedules one
 * debounced read of the current session, so a missed delta frame never corrupts the screen.
 */
class ChatScreen(
    private val activity: Activity,
    private val container: ViewGroup,
    private val listener: Listener,
) {

    interface Listener {
        fun onSessionChanged(id: String, directory: String)
        fun onOpenPath(path: String)
        fun onShowSnack(message: String)
    }

    private val handler = android.os.Handler(android.os.Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor()

    private val root = LinearLayout(activity)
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
    private val modelButton = MaterialButton(activity)
    private val agentButton = MaterialButton(activity)
    private val sessionBackButton = AppCompatImageButton(activity)
    /** Parents to return to when a child (subagent) transcript was opened in place. */
    private val sessionStack = ArrayDeque<String>()
    private val attachmentsScroll = HorizontalScrollView(activity)
    private val attachmentsRow = LinearLayout(activity)
    private val jumpButton = MaterialButton(activity)
    private val pendingAttachments = ArrayList<PendingAttachment>()
    private val attachmentLauncher = (activity as? androidx.activity.ComponentActivity)?.let { component ->
        component.activityResultRegistry.register(
            "opencode-chat-attachments",
            component,
            ActivityResultContracts.GetMultipleContents(),
        ) { uris -> addAttachments(uris) }
    }
    private val micButton = AppCompatImageButton(activity)
    private var dictation: DictationSession? = null
    private var dictating = false
    private var dictationToken = 0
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
    private val adapter = ChatAdapter(activity, object : ChatAdapter.Listener {
        override fun onPermission(request: PermissionRequest, decision: String) =
            replyPermission(request, decision)

        override fun onForm(request: FormRequest) = showForm(request)

        override fun onFormAnswer(request: FormRequest, answer: JSONObject) =
            submitForm(request, answer)

        override fun onDismissForm(request: FormRequest) = dismissForm(request)

        override fun onLoadEarlier() = loadEarlier()

        override fun onOpenPath(path: String) = openPath(path)
        override fun onOpenSession(id: String) = openChildSession(id)

        override fun onCopied() = listener.onShowSnack("Đã sao chép câu trả lời.")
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
    private var headerRendered = false
    private var renderedSessionId: String? = null
    private var sendReady = true
    private var screenAwake = false

    private var refreshPending = false
    private val refreshRunnable = Runnable {
        refreshPending = false
        refreshInternal()
    }
    private val sessionListRunnable = Runnable {
        // An event for another session only needs the drawer's cached list to stay warm; it must
        // never switch the transcript away from the session the user is reading.
        val active = client ?: return@Runnable
        background {
            val list = runCatching { active.sessions() }.getOrDefault(emptyList())
            post { sessions = list }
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
    }

    // ------------------------------------------------------------------ public API

    /** Attach to a server and open [targetSession], the last session, or a fresh transcript. */
    fun show(serverPort: Int, serverSecret: String, targetSession: String? = null) {
        if (released) return
        root.visibility = View.VISIBLE
        val validSecret = serverSecret.ifBlank { secret }
        if (client == null || port != serverPort || secret != validSecret) {
            // A replaced server has a new port/password: the old subscription would keep talking
            // to the previous process, so drop it before the new client subscribes.
            stopStream()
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
        root.visibility = View.GONE
        cancelDictation()
        updateScreenAwake(false)
        stopStream()
    }

    fun pause() {
        paused = true
        cancelDictation()
        updateScreenAwake(false)
        stopStream()
    }

    fun resume() {
        paused = false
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
        // A notification tap can open a session while the chat is hidden behind another screen;
        // make sure the transcript is the visible layer and its live events are subscribed.
        root.visibility = View.VISIBLE
        startStream()
        if (clean == session?.id && latestRows.isNotEmpty()) {
            scheduleRefresh(0)
            return
        }
        saveDraft()
        cancelDictation()
        requestToken++
        val token = requestToken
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
            post {
                if (released || token != requestToken) return@post
                session = info.copy(active = runningNow)
                OpenCodeSettings.markChatRead(activity, info.id, info.updated)
                latestRows = page.rows
                olderRows = emptyList()
                olderCursor = page.nextCursor
                familyIds = family
                restoreDraft(clean)
                pendingPermissions = permissions.filter { it.sessionID in family }
                pendingForms = forms.filter { it.sessionID in family || it.sessionID == "global" }
                pendingInputs = inbox
                loading = false
                connected = true
                everConnected = true
                optimisticRunning = runningNow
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
        cancelDictation()
        released = true
        updateScreenAwake(false)
        handler.removeCallbacksAndMessages(null)
        stopStream()
        attachmentLauncher?.unregister()
        micPermissionLauncher?.unregister()
        executor.shutdownNow()
        if (root.parent === container) container.removeView(root)
    }

    // ------------------------------------------------------------------ UI construction

    private fun buildUi() {
        root.orientation = LinearLayout.VERTICAL
        root.setBackgroundColor(
            MaterialColors.getColor(
                activity,
                com.google.android.material.R.attr.colorSurface,
                ContextCompat.getColor(activity, R.color.oc_surface),
            ),
        )
        root.addView(buildHeader())
        root.addView(buildControls())
        statusBanner.visibility = View.GONE
        statusBanner.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12f)
        statusBanner.setTextColor(ContextCompat.getColor(activity, R.color.oc_warning))
        statusBanner.setBackgroundColor(ContextCompat.getColor(activity, R.color.oc_warning_container))
        statusBanner.setPadding(dp(16), dp(6), dp(16), dp(6))
        root.addView(statusBanner)

        val transcriptFrame = FrameLayout(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
        }
        transcript.setBackgroundColor(android.graphics.Color.TRANSPARENT)
        transcript.layoutManager = LinearLayoutManager(activity).apply { stackFromEnd = false }
        transcript.adapter = adapter
        // New rows fade in. Change animations stay off: a streaming delta rebinds a row every few
        // hundred milliseconds, and a cross-fade there would make the transcript flicker.
        transcript.itemAnimator = DefaultItemAnimator().apply {
            supportsChangeAnimations = false
            addDuration = 220L
            removeDuration = 140L
            moveDuration = 220L
        }
        transcript.setPadding(dp(10), dp(8), dp(10), dp(12))
        transcript.clipToPadding = false
        transcript.overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
        transcript.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                val manager = recyclerView.layoutManager as? LinearLayoutManager ?: return
                if (adapter.itemCount == 0) return
                stickToBottom = manager.findLastVisibleItemPosition() >= adapter.itemCount - 2
                updateJumpButton()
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
            text = "↓"
            isAllCaps = false
            minWidth = 0
            minimumWidth = 0
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 18f)
            setInsetTop(0)
            setInsetBottom(0)
            setPadding(dp(12), dp(4), dp(12), dp(4))
            visibility = View.GONE
            contentDescription = "Xuống tin nhắn mới nhất"
            setOnClickListener { scrollToBottom(smooth = true) }
        }
        transcriptFrame.addView(
            jumpButton,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.END,
            ).apply {
                rightMargin = dp(12)
                bottomMargin = dp(12)
            },
        )
        root.addView(transcriptFrame)
        root.addView(buildComposer())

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

    private fun buildHeader(): View {
        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), dp(4), dp(6), dp(4))
        }
        sessionBackButton.apply {
            styleIconButton(this, R.drawable.ic_arrow_back, "Quay lại phiên trước")
            visibility = View.GONE
            setOnClickListener { goBackSession() }
        }
        header.addView(sessionBackButton)
        header.addView(
            iconButton(R.drawable.ic_session, "Danh sách phiên") { showSessionsDialog() },
        )
        val titleBlock = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), 0, dp(8), 0)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleView.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 15f)
        titleView.setTextColor(ChatUi.onSurface(activity))
        titleView.typeface = Typeface.DEFAULT_BOLD
        titleView.maxLines = 1
        titleView.ellipsize = TextUtils.TruncateAt.END
        subtitleView.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 11f)
        subtitleView.setTextColor(ChatUi.onSurfaceVariant(activity))
        subtitleView.maxLines = 1
        subtitleView.ellipsize = TextUtils.TruncateAt.END
        titleBlock.addView(titleView)
        titleBlock.addView(subtitleView)
        header.addView(titleBlock)
        header.addView(
            iconButton(R.drawable.ic_note_add, "Cuộc trò chuyện mới") { createNewSession() },
        )
        header.addView(
            iconButton(R.drawable.ic_more_vert, "Tuỳ chọn phiên") { showSessionMenu(it) },
        )
        return header
    }

    private fun buildControls(): View {
        val scroll = HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            setPadding(dp(12), 0, dp(12), dp(2))
        }
        val row = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        modelButton.apply {
            text = "Model"
            isAllCaps = false
            minimumWidth = 0
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12f)
            setInsetTop(0)
            setInsetBottom(0)
            setOnClickListener { showModelDialog() }
        }
        agentButton.apply {
            text = "Agent"
            isAllCaps = false
            minimumWidth = 0
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12f)
            setInsetTop(0)
            setInsetBottom(0)
            setOnClickListener { showAgentDialog() }
        }
        row.addView(modelButton)
        row.addView(agentButton)
        scroll.addView(row)
        return scroll
    }

    private fun buildEmptyView() {
        emptyView.orientation = LinearLayout.VERTICAL
        emptyView.gravity = Gravity.CENTER
        emptyView.setPadding(dp(32), dp(24), dp(32), dp(24))
        emptyTitle.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 20f)
        emptyTitle.setTextColor(ChatUi.onSurface(activity))
        emptyTitle.gravity = Gravity.CENTER
        emptyTitle.text = "OpenCode"
        emptyHint.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 13f)
        emptyHint.setTextColor(ChatUi.onSurfaceVariant(activity))
        emptyHint.gravity = Gravity.CENTER
        emptyHint.setPadding(0, dp(6), 0, 0)
        emptyProgress.indeterminateDrawable?.setTint(ChatUi.primary(activity))
        emptyProgress.visibility = View.GONE
        emptyView.addView(emptyTitle)
        emptyView.addView(emptyHint)
        emptyView.addView(
            emptyProgress,
            LinearLayout.LayoutParams(dp(28), dp(28)).apply { topMargin = dp(12) },
        )
    }

    private fun buildComposer(): View {
        val wrap = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(2), dp(10), dp(10))
        }
        requestDock.orientation = LinearLayout.VERTICAL
        requestDock.visibility = View.GONE
        wrap.addView(requestDock)
        suggestionsPanel.orientation = LinearLayout.VERTICAL
        suggestionsPanel.visibility = View.GONE
        wrap.addView(suggestionsPanel)
        val card = ChatUi.card(activity)
        card.setCardBackgroundColor(ChatUi.surfaceContainerHighest(activity))
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(8))
        }
        composer.apply {
            hint = "Nhắn OpenCode…"
            setTextColor(ChatUi.onSurface(activity))
            setHintTextColor(ChatUi.outline(activity))
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 15f)
            background = ContextCompat.getDrawable(activity, R.drawable.bg_input)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            minLines = 1
            maxLines = 6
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
        val actions = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6), 0, 0)
        }
        stopButton.apply {
            text = "Dừng"
            isAllCaps = false
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 13f)
            setOnClickListener { stopRunning() }
        }
        sendButton.apply {
            text = "Gửi"
            isAllCaps = false
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 13f)
            setOnClickListener { if (isRunning()) chooseDelivery() else send() }
        }
        micButton.apply {
            styleIconButton(this, R.drawable.ic_mic, "Nhập bằng giọng nói")
            setOnClickListener { toggleDictation() }
        }
        actions.addView(micButton)
        actions.addView(
            iconButton(R.drawable.ic_file, "Đính kèm tệp") {
                val launcher = attachmentLauncher
                if (launcher == null) {
                    listener.onShowSnack("Thiết bị không hỗ trợ chọn tệp.")
                } else {
                    launcher.launch("*/*")
                }
            },
        )
        actions.addView(stopButton)
        actions.addView(View(activity).apply { layoutParams = LinearLayout.LayoutParams(0, 1, 1f) })
        actions.addView(sendButton)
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
        button.layoutParams = LinearLayout.LayoutParams(dp(40), dp(40))
    }

    // ------------------------------------------------------------------ rendering

    private fun render(scroll: Boolean = false) {
        val active = session
        titleView.text = active?.displayTitle ?: "OpenCode"
        subtitleView.text = if (active == null) {
            "Chưa có cuộc trò chuyện"
        } else {
            val folder = File(active.directory).name.ifEmpty { active.directory }
            listOf(
                folder.takeIf { it.isNotBlank() },
                active.modelLabel.takeIf { it.isNotBlank() },
                active.agent.takeIf { it.isNotBlank() },
            ).filterNotNull().joinToString(" · ")
        }
        modelButton.text = "Model: " + (active?.modelLabel?.takeIf { it.isNotBlank() } ?: "mặc định")
        agentButton.text = "Agent: " + (active?.agent?.takeIf { it.isNotBlank() } ?: "mặc định")
        modelButton.isEnabled = active != null
        agentButton.isEnabled = active != null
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
        sessionBackButton.visibility = if (sessionStack.isEmpty()) View.GONE else View.VISIBLE
        fadeView(stopButton, running, fromScale = 0.9f)
        updateSendState()

        val rows = composeRows()
        adapter.submit(rows)
        updateJumpButton()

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
        if (scroll) scrollToBottom() else if (stickToBottom && rows.isNotEmpty()) scrollToBottom()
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
        val rows = ArrayList<ChatRow>(olderRows.size + latestRows.size + 4)
        if (olderCursor != null) rows += ChatRow.Earlier("earlier")
        rows += olderRows
        rows += latestRows
        val id = session?.id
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
            rows += ChatRow.Note("running", "Đang xử lý…")
        }
        return rows
    }

    private fun hasLiveRow(): Boolean = latestRows.any { row ->
        (row is ChatRow.Assistant && row.inProgress) ||
            (row is ChatRow.Tool && row.call.running)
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
        // The banner sits above the transcript: expand/collapse it with the same motion as the
        // rest of the chat instead of snapping a strip in and out.
        if ((statusBanner.visibility == View.VISIBLE) != show) {
            TransitionManager.beginDelayedTransition(
                root,
                AutoTransition().apply {
                    duration = 180L
                    interpolator = DecelerateInterpolator()
                },
            )
        }
        statusBanner.text = message
        statusBanner.visibility = if (show) View.VISIBLE else View.GONE
        statusBanner.setTextColor(
            if (!connected && everConnected) ChatUi.error(activity)
            else ContextCompat.getColor(activity, R.color.oc_warning),
        )
    }

    /**
     * A compact copy of the first pending request above the composer. For a one-field question
     * the options are tappable right there, so the answer is visible without scrolling the
     * transcript; larger forms offer a shortcut to the card.
     *
     * Prompts waiting in the server's inbox are listed here too: a queued message would otherwise
     * be invisible, and the row lets the user promote it to steering, demote it, or cancel it.
     */
    private fun updateRequestDock() {
        requestDock.removeAllViews()
        val id = session?.id
        val form = if (id == null) {
            null
        } else {
            pendingForms.firstOrNull {
                it.sessionID == id || it.sessionID == "global" || it.sessionID in familyIds
            }
        }
        val queued = pendingInputs.filter { !it.isCompaction }.take(3)
        val permission = pendingPermissions.firstOrNull()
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
                ChatUi.label(
                    activity,
                    if (form.isQuestion) "Câu hỏi đang chờ" else "Biểu mẫu đang chờ",
                    ChatUi.primary(activity),
                ),
            )
            content.addView(
                ChatUi.text(activity, form.title, 14f, ChatUi.onSurface(activity)).apply {
                    setPadding(0, dp(2), 0, dp(4))
                },
            )
            val field = form.fields.singleOrNull()
                ?.takeIf { form.isQuestion && it.options.isNotEmpty() && it.type != "multiselect" }
            if (field != null) {
                field.options.take(3).forEach { option ->
                    content.addView(
                        ChatUi.button(activity, option.label).apply {
                            layoutParams = LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.WRAP_CONTENT,
                            ).apply { topMargin = dp(4) }
                            setOnClickListener {
                                submitForm(form, JSONObject().put(field.key, option.value))
                            }
                        },
                    )
                }
            }
            content.addView(
                ChatUi.button(activity, if (field == null) "Trả lời" else "Xem tất cả")
                    .apply {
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
            dictation?.stop()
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
        val base = composer.text?.toString().orEmpty()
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
                    if (!released && token == dictationToken) listener.onShowSnack(message)
                }
            },
            onFinished = {
                handler.post {
                    if (token == dictationToken) finishDictation()
                }
            },
        )
        dictation = session
        dictating = true
        setMicRecording(true)
        val started = session.start(base)
        if (started) listener.onShowSnack("Đang nghe… Chạm micro lần nữa để dừng.")
    }

    private fun finishDictation() {
        dictation = null
        dictating = false
        setMicRecording(false)
    }

    /** Stop the mic and discard the recognizer; used when the chat hides, pauses or is released. */
    private fun cancelDictation() {
        dictationToken++
        val session = dictation
        dictation = null
        dictating = false
        setMicRecording(false)
        session?.cancel()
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

    private fun scrollToBottom(smooth: Boolean = false) {
        if (adapter.itemCount == 0) return
        val target = adapter.itemCount - 1
        transcript.post {
            if (released) return@post
            if (smooth) transcript.smoothScrollToPosition(target)
            else transcript.scrollToPosition(target)
        }
        stickToBottom = true
        updateJumpButton()
    }

    private fun updateJumpButton() {
        val show = adapter.itemCount > 0 && !stickToBottom
        fadeView(jumpButton, show, fromScale = 0.8f)
    }

    /**
     * Fade (and optionally scale) a view in or out instead of flipping [View.VISIBLE]/[View.GONE]
     * on the next frame. Cancelling a running animation first keeps a fast toggle from leaving a
     * half-transparent button behind.
     */
    private fun fadeView(view: View, show: Boolean, fromScale: Float = 1f) {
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
            post {
                refreshing = false
                // A refresh that started for the previous transcript must not write its rows
                // over the session the user opened while it was in flight.
                if (released || token != requestToken || session?.id != id) return@post
                session = info.copy(active = runningNow)
                OpenCodeSettings.markChatRead(activity, info.id, info.updated)
                latestRows = page.rows
                if (olderRows.isEmpty()) olderCursor = page.nextCursor
                familyIds = family
                val nextPermissions = permissions.filter { it.sessionID in family }
                val nextForms = forms.filter { it.sessionID in family || it.sessionID == "global" }
                // A question/permission that just arrived is the one thing the user has to act on;
                // bring the transcript down to it instead of leaving it below the fold.
                val attentionGrew =
                    nextPermissions.size + nextForms.size > pendingPermissions.size + pendingForms.size
                if (attentionGrew) stickToBottom = true
                pendingPermissions = nextPermissions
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

    private fun showSessionsDialog() {
        val active = client ?: return
        background {
            val list = runCatching { active.sessions() }.getOrDefault(emptyList())
            post {
                if (released) return@post
                sessions = list
                if (list.isEmpty()) {
                    MaterialAlertDialogBuilder(activity)
                        .setTitle("Cuộc trò chuyện")
                        .setMessage("Chưa có cuộc trò chuyện nào. Tạo một cuộc mới để bắt đầu.")
                        .setPositiveButton("Cuộc trò chuyện mới") { _, _ -> createNewSession() }
                        .setNegativeButton("Đóng", null)
                        .show()
                    return@post
                }
                showSessionChooser(list)
            }
        }
    }

    /**
     * A searchable session list. The full title and the project directory are both matched, so a
     * long list stays usable without leaving the chat or scrolling through every conversation.
     */
    private fun showSessionChooser(list: List<ChatSession>) {
        val filtered = ArrayList<ChatSession>()
        val labels = ArrayList<String>()
        val listAdapter = android.widget.ArrayAdapter(
            activity,
            android.R.layout.simple_list_item_1,
            labels,
        )
        fun label(item: ChatSession): String = buildString {
            if (item.id == session?.id) append("● ")
            append(item.displayTitle)
            val age = OpenCodeApi.relativeAge(item.updated)
            if (age.isNotEmpty()) append("  ·  ").append(age)
            if (item.running) append("  ·  đang chạy")
            if (sessionUnread(
                    item.updated,
                    OpenCodeSettings.chatReadAt(activity, item.id),
                    item.id == session?.id,
                )
            ) {
                append("  ·  chưa đọc")
            }
            if (item.directory.isNotBlank()) append("\n").append(item.directory)
        }
        fun rebuild(query: String) {
            val needle = query.trim().lowercase()
            filtered.clear()
            labels.clear()
            list.filter { item ->
                needle.isEmpty() ||
                    item.displayTitle.lowercase().contains(needle) ||
                    item.directory.lowercase().contains(needle)
            }.forEach { item ->
                filtered += item
                labels += label(item)
            }
            listAdapter.notifyDataSetChanged()
        }

        val search = EditText(activity).apply {
            hint = "Tìm theo tên hoặc thư mục"
            setSingleLine()
            setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_search, 0, 0, 0)
            setCompoundDrawablePadding(dp(8))
        }
        val listView = android.widget.ListView(activity).apply {
            dividerHeight = dp(1)
            this.adapter = listAdapter
        }
        val column = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(4), dp(20), 0)
            addView(
                search,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
            addView(
                listView,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    dp(360),
                ),
            )
        }

        val unread = list.count { item ->
            sessionUnread(
                item.updated,
                OpenCodeSettings.chatReadAt(activity, item.id),
                item.id == session?.id,
            )
        }
        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(
                if (unread > 0) "Cuộc trò chuyện · $unread chưa đọc" else "Cuộc trò chuyện",
            )
            .setView(column)
            .setPositiveButton("Cuộc trò chuyện mới") { _, _ -> createNewSession() }
            .setNeutralButton("Tải lại") { _, _ -> showSessionsDialog() }
            .setNegativeButton("Đóng", null)
            .create()

        listView.setOnItemClickListener { _, _, position, _ ->
            val picked = filtered.getOrNull(position) ?: return@setOnItemClickListener
            dialog.dismiss()
            openSession(picked.id)
        }
        dialog.setOnShowListener {
            // The platform fades the dialog window in; the list itself also settles from a short
            // offset so switching conversations feels like a panel, not a hard cut.
            column.alpha = 0f
            column.translationY = dp(10).toFloat()
            column.animate()
                .alpha(1f)
                .translationY(0f)
                .setDuration(220L)
                .setInterpolator(DecelerateInterpolator())
                .start()
        }
        search.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) =
                Unit

            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) =
                rebuild(s?.toString().orEmpty())

            override fun afterTextChanged(s: android.text.Editable?) = Unit
        })
        rebuild("")
        dialog.show()
    }

    private fun createNewSession() {
        val active = client ?: return
        val directory = session?.directory?.takeIf { it.isNotBlank() }
            ?: OpenCodeSettings.workspaceDir(activity)
        saveDraft()
        cancelDictation()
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
            post {
                if (released) return@post
                if (models.isEmpty()) {
                    listener.onShowSnack("Máy chủ chưa cung cấp model nào.")
                    return@post
                }
                val labels = models.map { "${it.label}  ·  ${it.providerId}" }.toTypedArray()
                MaterialAlertDialogBuilder(activity)
                    .setTitle("Chọn model")
                    .setItems(labels) { _, which -> chooseVariant(models[which]) }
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
        val labels = ArrayList<String>()
        labels += "Mặc định"
        labels += model.variants
        MaterialAlertDialogBuilder(activity)
            .setTitle("Biến thể của ${model.label}")
            .setItems(labels.toTypedArray()) { _, which ->
                applyModel(model, if (which == 0) null else model.variants[which - 1])
            }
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
                if (agents.isEmpty()) {
                    listener.onShowSnack("Máy chủ chưa cung cấp agent nào.")
                    return@post
                }
                val labels = agents.map { agent ->
                    if (agent.description.isBlank()) agent.name
                    else "${agent.name}  ·  ${agent.description}"
                }.toTypedArray()
                MaterialAlertDialogBuilder(activity)
                    .setTitle("Chọn agent")
                    .setItems(labels) { _, which -> applyAgent(agents[which]) }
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
                listener.onShowSnack("Đã chuyển sang agent ${agent.name}.")
                scheduleRefresh(300)
            }
        }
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

        renderPage = render@ {
            val pages = visiblePages()
            val positive = runCatching { dialog.getButton(DialogInterface.BUTTON_POSITIVE) }
                .getOrNull()
            val neutral = runCatching { dialog.getButton(DialogInterface.BUTTON_NEUTRAL) }
                .getOrNull()
            if (pages.isEmpty()) {
                page = 0
                for (view in fieldViews) {
                    for (index in view.start until view.end) {
                        box.getChildAt(index)?.visibility = View.GONE
                    }
                }
                positive?.text = "Gửi"
                neutral?.visibility = View.GONE
                return@render
            }
            if (page > pages.lastIndex) page = pages.lastIndex
            if (page < 0) page = 0
            val shown = pages[page]
            fieldViews.forEachIndexed { index, view ->
                val visible = index == shown
                for (child in view.start until view.end) {
                    box.getChildAt(child)?.visibility =
                        if (visible) View.VISIBLE else View.GONE
                }
            }
            dialog.setTitle(
                if (pages.size > 1) {
                    "${request.title}  (${page + 1}/${pages.size})"
                } else {
                    request.title
                },
            )
            positive?.text = if (page < pages.lastIndex) "Tiếp" else "Gửi"
            neutral?.visibility = if (page > 0) View.VISIBLE else View.GONE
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
        val directory = session?.directory ?: OpenCodeSettings.workspaceDir(activity)
        background {
            try {
                active.replyForm(request.sessionID, request.id, answer, directory)
                post {
                    pendingForms = pendingForms.filterNot { it.id == request.id }
                    render()
                    scheduleRefresh(250)
                }
            } catch (error: Exception) {
                // The reply may have landed even though the response was lost. Re-read the
                // pending forms: if this one is gone, the answer settled and there is nothing
                // to show; otherwise keep it on screen with the failure reason.
                val forms = runCatching { active.forms(directory) }.getOrDefault(emptyList())
                post {
                    val settled = forms.none { it.id == request.id }
                    if (settled) {
                        pendingForms = pendingForms.filterNot { it.id == request.id }
                        render()
                    } else {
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
        val directory = session?.directory ?: OpenCodeSettings.workspaceDir(activity)
        background {
            active.cancelForm(request.sessionID, request.id, directory = directory)
            post {
                pendingForms = pendingForms.filterNot { it.id == request.id }
                render()
                scheduleRefresh(250)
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
    }
}
