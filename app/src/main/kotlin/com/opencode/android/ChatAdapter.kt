package com.opencode.android

import android.content.Context
import android.content.Intent
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.graphics.Paint
import android.graphics.Typeface
import android.text.TextUtils
import android.transition.AutoTransition
import android.transition.TransitionManager
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.widget.CheckBox
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.color.MaterialColors
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * Paints the transcript rows of the native chat.
 *
 * Every row is built from plain Views inside a RecyclerView: user bubbles, assistant Markdown,
 * collapsible reasoning, rich tool cards (shell output, patches and todo lists), system notices,
 * pending permission requests and server forms. Expansion state stays in the adapter, so a
 * streaming refresh does not close a card the user opened.
 */
class ChatAdapter(
    private val context: Context,
    private val listener: Listener,
) : RecyclerView.Adapter<ChatAdapter.RowHolder>() {

    interface Listener {
        fun onPermission(request: PermissionRequest, decision: String)
        fun onForm(request: FormRequest)
        fun onFormAnswer(request: FormRequest, answer: JSONObject)
        fun onDismissForm(request: FormRequest)
        fun onLoadEarlier()
        fun onOpenPath(path: String)
        fun onOpenSession(id: String)
        fun onCopied(message: String)
        /** Re-send the most recent user prompt after a failed or unsatisfying answer. */
        fun onRetry()
    }

    class RowHolder(val root: LinearLayout) : RecyclerView.ViewHolder(root)

    private var rows: List<ChatRow> = emptyList()
    private val expanded = HashSet<String>()

    /** True only while a toggled row is being rebound, so streaming refreshes do not re-animate. */
    private var animatingToggle = false

    /**
     * Reconcile instead of `notifyDataSetChanged`: a streaming session refreshes the transcript
     * every few hundred milliseconds, and repainting every row on each tick both loses scroll
     * position and makes selectable text impossible to use. The row keys are stable, so the diff
     * only rebinds the parts that actually changed.
     */
    fun submit(newRows: List<ChatRow>) {
        if (rows === newRows) return
        if (rows.isEmpty() && newRows.isEmpty()) return
        val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
            override fun getOldListSize(): Int = rows.size

            override fun getNewListSize(): Int = newRows.size

            override fun areItemsTheSame(oldPosition: Int, newPosition: Int): Boolean {
                val old = rows[oldPosition]
                val new = newRows[newPosition]
                return old.javaClass == new.javaClass && old.key == new.key
            }

            override fun areContentsTheSame(oldPosition: Int, newPosition: Int): Boolean =
                rows[oldPosition] == newRows[newPosition]
        }, false)
        rows = newRows
        diff.dispatchUpdatesTo(this)
    }

    /** Repaint one row after an expansion toggle without disturbing the rest of the list. */
    private fun toggleExpanded(key: String) {
        if (!expanded.add(key)) expanded.remove(key)
        val index = rows.indexOfFirst { it.key == key }
        if (index >= 0) notifyItemChanged(index, PAYLOAD_TOGGLE) else notifyDataSetChanged()
    }

    /** Keys that are already expanded, so a new adapter can keep the state across recreation. */
    fun expansionState(): Set<String> = HashSet(expanded)

    fun restoreExpansion(state: Set<String>) {
        expanded.clear()
        expanded.addAll(state)
    }

    override fun getItemCount(): Int = rows.size

    override fun getItemViewType(position: Int): Int = when (rows[position]) {
        is ChatRow.User -> TYPE_USER
        is ChatRow.Assistant -> TYPE_ASSISTANT
        is ChatRow.Reasoning -> TYPE_REASONING
        is ChatRow.Tool -> TYPE_TOOL
        is ChatRow.Note -> TYPE_NOTE
        is ChatRow.Permission -> TYPE_PERMISSION
        is ChatRow.Form -> TYPE_FORM
        is ChatRow.Earlier -> TYPE_EARLIER
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RowHolder {
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = RecyclerView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }
        return RowHolder(root)
    }

    override fun onBindViewHolder(holder: RowHolder, position: Int) {
        val root = holder.root
        root.removeAllViews()
        // A recycled holder may have been a right-aligned user bubble; every other row starts at
        // the leading edge unless it sets its own gravity (user, earlier).
        root.gravity = Gravity.START
        when (val row = rows[position]) {
            is ChatRow.User -> bindUser(root, row)
            is ChatRow.Assistant -> bindAssistant(root, row)
            is ChatRow.Reasoning -> bindReasoning(root, row)
            is ChatRow.Tool -> bindTool(root, row)
            is ChatRow.Note -> bindNote(root, row)
            is ChatRow.Permission -> bindPermission(root, row)
            is ChatRow.Form -> bindForm(root, row)
            is ChatRow.Earlier -> bindEarlier(root)
        }
    }

    /**
     * A tap on a tool or reasoning header rebinds only that row. The delayed transition turns the
     * height/fade change into an animation instead of a card that snaps open or closed.
     */
    override fun onBindViewHolder(holder: RowHolder, position: Int, payloads: MutableList<Any>) {
        val toggle = payloads.contains(PAYLOAD_TOGGLE)
        if (toggle) {
            TransitionManager.beginDelayedTransition(
                holder.root,
                AutoTransition().apply {
                    duration = TOGGLE_DURATION
                    interpolator = DecelerateInterpolator()
                },
            )
        }
        animatingToggle = toggle
        onBindViewHolder(holder, position)
        animatingToggle = false
    }

    // ------------------------------------------------------------------ user

    private fun bindUser(root: LinearLayout, row: ChatRow.User) {
        root.gravity = Gravity.END
        root.setPadding(dp(context, 44), dp(context, 6), dp(context, 4), dp(context, 6))
        val card = ChatUi.card(context)
        card.setCardBackgroundColor(
            MaterialColors.getColor(
                context,
                com.google.android.material.R.attr.colorPrimaryContainer,
                ChatUi.surfaceContainerHighest(context),
            ),
        )
        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(context, 14), dp(context, 10), dp(context, 14), dp(context, 10))
        }
        val meta = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        meta.addView(ChatUi.label(context, "Bạn", ChatUi.primary(context)))
        val detail = listOf(
            row.agent.takeIf { it.isNotBlank() },
            row.model.takeIf { it.isNotBlank() },
            OpenCodeApi.relativeAge(row.time).takeIf { it.isNotBlank() },
        ).filterNotNull().joinToString(" · ")
        if (detail.isNotEmpty()) {
            meta.addView(ChatUi.weightSpacer(context))
            meta.addView(ChatUi.label(context, detail, ChatUi.onSurfaceVariant(context)))
        }
        content.addView(meta)
        if (row.text.isNotBlank()) {
            content.addView(
                ChatUi.text(context, row.text, 15f, ChatUi.onSurface(context)).apply {
                    setTextIsSelectable(true)
                    setPadding(0, dp(context, 4), 0, 0)
                },
            )
        }
        if (row.attachments.isNotEmpty()) {
            val chips = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, dp(context, 6), 0, 0)
            }
            row.attachments.forEach { name ->
                chips.addView(attachmentChip(name))
            }
            content.addView(chips)
        }
        card.addView(content)
        root.addView(card)
    }

    // ------------------------------------------------------------------ assistant

    private fun bindAssistant(root: LinearLayout, row: ChatRow.Assistant) {
        root.setPadding(dp(context, 4), dp(context, 8), dp(context, 4), dp(context, 4))
        if (row.inProgress && row.text.isBlank()) {
            root.addView(typingIndicator("Đang trả lời"))
        }
        if (row.text.isNotBlank()) {
            val segments = MarkdownRenderer.segments(row.text)
            segments.forEachIndexed { index, segment ->
                when (segment) {
                    is MarkdownRenderer.Segment.Text -> {
                        val body = ChatUi.markdown(
                            context,
                            segment.markdown,
                            streaming = row.inProgress && index == segments.lastIndex,
                        )
                        // Long-press copies the whole reply, including Markdown source, without
                        // breaking link taps (a selectable TextView would swallow them).
                        body.setOnLongClickListener {
                            ChatUi.copy(context, "OpenCode", row.text)
                            listener.onCopied("Đã sao chép câu trả lời.")
                            true
                        }
                        root.addView(body)
                    }

                    is MarkdownRenderer.Segment.Code -> root.addView(
                        codeBlock(segment, streaming = row.inProgress && index == segments.lastIndex),
                    )
                }
            }
        }
        if (row.inProgress && row.text.isNotBlank()) {
            root.addView(typingIndicator("Đang viết"))
        }

        val details = ArrayList<String>()
        if (row.model.isNotBlank()) details += row.model
        if (row.agent.isNotBlank()) details += row.agent
        if (row.durationMs > 0L) details += formatDuration(row.durationMs)
        row.tokens?.let { usage ->
            if (usage.total > 0L) details += "${formatCount(usage.total)} token"
        }
        row.cost?.takeIf { it > 0.0 }?.let { details += formatCost(it) }
        val age = OpenCodeApi.relativeAge(row.time)
        if (age.isNotEmpty()) details += age

        if (details.isEmpty() && row.text.isBlank()) return
        val footer = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(context, 4), 0, dp(context, 2))
        }
        footer.addView(
            ChatUi.label(context, details.joinToString(" · "), ChatUi.outline(context)).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        if (row.text.isNotBlank() && !row.inProgress) {
            footer.addView(copyAction(row.text, "Sao chép câu trả lời", "Đã sao chép câu trả lời."))
            footer.addView(
                iconAction(
                    R.drawable.ic_share,
                    "Chia sẻ câu trả lời",
                    ChatUi.onSurfaceVariant(context),
                ) {
                    val send = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_TEXT, row.text)
                    }
                    runCatching {
                        context.startActivity(
                            Intent.createChooser(send, "Chia sẻ câu trả lời"),
                        )
                    }
                },
            )
        }
        if (retryable(row)) {
            footer.addView(
                iconAction(
                    R.drawable.ic_refresh,
                    "Gửi lại tin nhắn trước",
                    ChatUi.primary(context),
                ) { listener.onRetry() },
            )
        }
        root.addView(footer)
    }

    /**
     * Fenced code gets its own card: a language label, a real copy target and a horizontally
     * scrollable monospace body. Inline Markdown cannot offer those per block.
     */
    private fun codeBlock(segment: MarkdownRenderer.Segment.Code, streaming: Boolean = false): View {
        val card = ChatUi.card(context).apply {
            setCardBackgroundColor(ChatUi.surfaceContainerHighest(context))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(context, 4)
                bottomMargin = dp(context, 4)
            }
        }
        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(context, 12), dp(context, 6), dp(context, 6), 0)
        }
        header.addView(
            ChatUi.label(
                context,
                buildString {
                    append(segment.language.ifBlank { "code" })
                    if (streaming) append(" · đang viết")
                },
                if (streaming) ChatUi.primary(context) else ChatUi.onSurfaceVariant(context),
            ),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        header.addView(copyAction(segment.code, "Sao chép mã", "Đã sao chép mã.", sizeDp = 30))
        column.addView(header)

        val scroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            setPadding(dp(context, 12), 0, dp(context, 12), dp(context, 10))
        }
        val code = TextView(context).apply {
            typeface = Typeface.MONOSPACE
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(ChatUi.onSurface(context))
            setLineSpacing(dp(context, 2).toFloat(), 1f)
            text = segment.code.trimEnd()
            setTextIsSelectable(true)
            setHorizontallyScrolling(true)
            setPadding(0, dp(context, 4), dp(context, 4), 0)
            setOnLongClickListener {
                ChatUi.copy(context, "OpenCode", segment.code)
                listener.onCopied("Đã sao chép mã.")
                true
            }
        }
        scroll.addView(
            code,
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        column.addView(scroll)
        card.addView(column)
        return card
    }

    private fun typingIndicator(label: String): View = TypingDotsView(context).apply {
        bind(label)
        setPadding(0, dp(context, 2), 0, dp(context, 2))
    }

    /**
     * A quiet 36dp icon target with a borderless ripple. The glyph is only 18dp so the footer
     * reads as metadata rather than a second row of buttons; TalkBack still gets a Vietnamese
     * description and a tooltip.
     */
    private fun iconAction(
        icon: Int,
        description: String,
        color: Int,
        sizeDp: Int = 36,
        onClick: (ImageView) -> Unit,
    ): ImageView = ImageView(context).apply {
        setImageResource(icon)
        setColorFilter(color)
        scaleType = ImageView.ScaleType.CENTER_INSIDE
        contentDescription = description
        tooltipText = description
        val inset = ((sizeDp - 18) / 2).coerceAtLeast(4)
        setPadding(dp(context, inset), dp(context, inset), dp(context, inset), dp(context, inset))
        background = borderlessBackground()
        isClickable = true
        isFocusable = true
        layoutParams = LinearLayout.LayoutParams(dp(context, sizeDp), dp(context, sizeDp))
        setOnClickListener { onClick(this) }
    }

    private fun copyAction(
        text: String,
        description: String,
        copiedMessage: String,
        sizeDp: Int = 36,
    ): ImageView =
        iconAction(R.drawable.ic_copy, description, ChatUi.primary(context), sizeDp) { view ->
            ChatUi.copy(context, "OpenCode", text)
            listener.onCopied(copiedMessage)
            view.setImageResource(R.drawable.ic_check_circle)
            view.setColorFilter(ChatUi.success(context))
            view.contentDescription = "Đã sao chép"
            view.postDelayed({
                if (view.isAttachedToWindow) {
                    view.setImageResource(R.drawable.ic_copy)
                    view.setColorFilter(ChatUi.primary(context))
                    view.contentDescription = description
                }
            }, 1_600L)
        }

    private fun borderlessBackground(): android.graphics.drawable.Drawable? {
        val out = android.util.TypedValue()
        val attr = android.R.attr.selectableItemBackgroundBorderless
        return if (context.theme.resolveAttribute(attr, out, true)) {
            androidx.core.content.ContextCompat.getDrawable(context, out.resourceId)
        } else {
            null
        }
    }

    /**
     * Only the transcript's last reply can be re-sent: an older one would fork the conversation
     * at a point the server has already passed. While any reply is streaming there is nothing to
     * retry yet.
     */
    private fun retryable(row: ChatRow.Assistant): Boolean {
        if (rows.any { it is ChatRow.Assistant && it.inProgress }) return false
        val index = rows.indexOfFirst { it.key == row.key }
        if (index < 0) return false
        for (next in index + 1 until rows.size) {
            when (rows[next]) {
                is ChatRow.User, is ChatRow.Assistant -> return false
                else -> Unit
            }
        }
        return true
    }

    // ------------------------------------------------------------------ reasoning

    private fun bindReasoning(root: LinearLayout, row: ChatRow.Reasoning) {
        root.setPadding(dp(context, 4), dp(context, 4), dp(context, 4), dp(context, 4))
        val open = expanded.contains(row.key) || row.inProgress
        val card = ChatUi.card(context)
        card.setCardBackgroundColor(
            MaterialColors.getColor(
                context,
                com.google.android.material.R.attr.colorSurfaceContainer,
                ChatUi.surfaceContainerLow(context),
            ),
        )
        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(context, 12), dp(context, 10), dp(context, 12), dp(context, 10))
        }
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val tint = if (row.inProgress) ChatUi.primary(context) else ChatUi.onSurfaceVariant(context)
        header.addView(
            ChatUi.iconBadge(
                context,
                R.drawable.ic_chat_thinking,
                tint,
                ChatUi.withAlpha(tint, if (row.inProgress) 0x2A else 0x18),
            ),
        )
        val titleCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val headline = ChatUi.text(
            context,
            if (row.inProgress) "Đang suy luận" else "Suy luận",
            14f,
            tint,
        ).apply { setTypeface(typeface, Typeface.BOLD) }
        if (row.inProgress) pulse(headline)
        titleCol.addView(headline)
        titleCol.addView(
            ChatUi.label(
                context,
                if (row.inProgress) "Đang phân tích bước tiếp theo" else "Nhấn để xem chi tiết",
                ChatUi.onSurfaceVariant(context),
            ).apply { setPadding(0, dp(context, 2), 0, 0) },
        )
        header.addView(titleCol)
        header.addView(
            ChatUi.label(context, if (open) "▾" else "▸", ChatUi.outline(context)).apply {
                if (animatingToggle) {
                    rotation = if (open) -90f else 90f
                    animate().rotation(0f).setDuration(CHEVRON_DURATION)
                        .setInterpolator(DecelerateInterpolator()).start()
                }
            },
        )
        header.setOnClickListener { toggleExpanded(row.key) }
        content.addView(header)
        if (open) {
            content.addView(
                ChatUi.markdown(context, row.text, 13f, ChatUi.onSurfaceVariant(context)).apply {
                    setTextIsSelectable(true)
                    setPadding(0, dp(context, 8), 0, 0)
                },
            )
        } else {
            val preview = row.text.lineSequence().firstOrNull().orEmpty().take(120)
            content.addView(
                ChatUi.text(context, preview, 12f, ChatUi.outline(context)).apply {
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(0, dp(context, 6), 0, 0)
                },
            )
        }
        card.addView(content)
        root.addView(card)
    }

    // ------------------------------------------------------------------ tool

    private fun bindTool(root: LinearLayout, row: ChatRow.Tool) {
        root.setPadding(dp(context, 4), dp(context, 4), dp(context, 4), dp(context, 4))
        val call = row.call
        val open = expanded.contains(row.key) || call.running || call.failed
        val card = ChatUi.card(context)
        if (call.failed) {
            card.strokeWidth = dp(context, 1)
            card.strokeColor = ChatUi.withAlpha(ChatUi.error(context), 0x88)
            card.setCardBackgroundColor(ChatUi.withAlpha(ChatUi.error(context), 0x10))
        } else if (call.running) {
            card.strokeWidth = dp(context, 1)
            card.strokeColor = ChatUi.withAlpha(ChatUi.primary(context), 0x55)
        }
        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(context, 12), dp(context, 10), dp(context, 12), dp(context, 10))
        }
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val icon = toolIcon(call)
        val tint = statusColor(call)
        val badge = ChatUi.iconBadge(context, icon, tint, ChatUi.withAlpha(tint, if (call.running) 0x2A else 0x16))
        if (call.running) pulse(badge)
        header.addView(badge)

        val titleCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(
            ChatUi.text(context, call.displayName, 14f, ChatUi.onSurface(context)).apply {
                setTypeface(typeface, Typeface.BOLD)
            },
        )
        val subtitle = toolSubtitle(call)
        titleCol.addView(
            ChatUi.text(context, subtitle, 12f, ChatUi.onSurfaceVariant(context)).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, dp(context, 2), 0, 0)
            },
        )
        header.addView(titleCol)
        header.addView(
            ChatUi.label(context, if (open) "▾" else "▸", ChatUi.outline(context)).apply {
                setPadding(dp(context, 8), 0, 0, 0)
                if (animatingToggle) {
                    rotation = if (open) -90f else 90f
                    animate().rotation(0f).setDuration(CHEVRON_DURATION)
                        .setInterpolator(DecelerateInterpolator()).start()
                }
            },
        )
        header.setOnClickListener { toggleExpanded(row.key) }
        content.addView(header)

        val statusBits = ArrayList<String>()
        when {
            call.running -> {
                statusBits += "Đang chạy"
                if (call.startedAt > 0L) {
                    OpenCodeApi.elapsed(call.startedAt).takeIf { it.isNotEmpty() }?.let(statusBits::add)
                }
            }
            call.failed -> statusBits += "Thất bại"
            else -> {
                val duration = OpenCodeApi.duration(call.startedAt, call.completedAt)
                if (duration.isNotEmpty()) statusBits += duration
                OpenCodeApi.relativeAge(call.startedAt).takeIf { it.isNotEmpty() }?.let(statusBits::add)
            }
        }
        if (statusBits.isNotEmpty()) {
            content.addView(
                ChatUi.label(context, statusBits.joinToString(" · "), statusColor(call)).apply {
                    setPadding(0, dp(context, 2), 0, 0)
                },
            )
        }

        // A task/subagent call names the child session it spawned. The child transcript opens
        // in place, and the header back button returns to this parent.
        val childSession = call.sessionID?.takeIf {
            call.name == "task" || call.name == "subagent"
        }
        if (childSession != null) {
            content.addView(
                ChatUi.button(context, "Mở phiên con").apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { topMargin = dp(context, 6) }
                    setOnClickListener { listener.onOpenSession(childSession) }
                },
            )
        }

        // An answered question is part of the conversation, so its prompts and answers stay
        // visible even when the rest of the tool card is collapsed.
        if (call.isQuestion) {
            call.questions.forEachIndexed { index, question ->
                val heading = question.header.ifBlank { "Câu hỏi ${index + 1}" }
                content.addView(
                    ChatUi.label(context, heading, ChatUi.primary(context)).apply {
                        setPadding(0, dp(context, 8), 0, dp(context, 2))
                    },
                )
                content.addView(ChatUi.text(context, question.question, 13f, ChatUi.onSurface(context)))
                val answers = call.questionAnswers.getOrNull(index).orEmpty()
                val answer = when {
                    answers.isNotEmpty() -> answers.joinToString(", ")
                    call.failed -> "Đã bỏ qua"
                    call.running -> "Đang chờ trả lời…"
                    else -> "Chưa trả lời"
                }
                content.addView(
                    ChatUi.text(
                        context,
                        "→ $answer",
                        13f,
                        if (answers.isEmpty()) ChatUi.outline(context) else ChatUi.success(context),
                    ).apply { setPadding(dp(context, 12), dp(context, 2), 0, 0) },
                )
            }
        }

        if (open) {
            val hasBody = call.output.isNotBlank() || call.error?.isNotBlank() == true ||
                call.patches.isNotEmpty() || call.todos.isNotEmpty() || call.inputJson.isNotBlank() || call.isQuestion
            if (call.running && !hasBody) {
                content.addView(typingIndicator(toolRunningLabel(call)).apply {
                    setPadding(0, dp(context, 8), 0, dp(context, 2))
                })
            }
            if (call.patches.isNotEmpty()) {
                call.patches.forEach { patch ->
                    val stats = ChatUi.diffStats(patch.patch)
                    val label = if (stats.isEmpty()) patch.file else "${patch.file}  $stats"
                    if (label.isNotBlank()) {
                        content.addView(
                            ChatUi.label(context, label, ChatUi.primary(context)).apply {
                                setPadding(0, dp(context, 8), 0, dp(context, 2))
                                setOnClickListener { listener.onOpenPath(patch.file) }
                            },
                        )
                    }
                    if (patch.patch.isNotBlank()) {
                        content.addView(
                            ChatUi.diff(context, patch.patch).apply {
                                setPadding(dp(context, 8), dp(context, 6), dp(context, 8), dp(context, 6))
                            },
                        )
                    }
                }
            }
            if (call.todos.isNotEmpty()) {
                call.todos.forEach { todo ->
                    val line = ChatUi.text(
                        context,
                        (if (todo.done) "☑ " else if (todo.active) "◐ " else "☐ ") + todo.content,
                        13f,
                        when {
                            todo.done -> ChatUi.outline(context)
                            todo.active -> ChatUi.primary(context)
                            else -> ChatUi.onSurface(context)
                        },
                    )
                    if (todo.done) {
                        line.paintFlags = line.paintFlags or Paint.STRIKE_THRU_TEXT_FLAG
                    }
                    line.setPadding(0, dp(context, 3), 0, 0)
                    content.addView(line)
                }
            }
            if (call.error != null && call.error.isNotBlank()) {
                val message = call.errorType?.takeIf { it.isNotBlank() }?.let { "$it: ${call.error}" }
                    ?: call.error
                content.addView(
                    ChatUi.text(context, message, 13f, ChatUi.error(context)).apply {
                        setTextIsSelectable(true)
                        setPadding(0, dp(context, 8), 0, 0)
                    },
                )
            }
            if (call.output.isNotBlank() && !call.isQuestion) {
                content.addView(
                    ChatUi.code(context, call.output).apply {
                        setPadding(dp(context, 8), dp(context, 6), dp(context, 8), dp(context, 6))
                    },
                )
            }
            if (!call.isQuestion && call.output.isBlank() && call.patches.isEmpty() &&
                call.todos.isEmpty() && call.inputJson.isNotBlank()
            ) {
                content.addView(
                    ChatUi.code(context, call.inputJson).apply {
                        setPadding(dp(context, 8), dp(context, 6), dp(context, 8), dp(context, 6))
                    },
                )
            }
        }

        card.addView(content)
        root.addView(card)
    }

    private fun statusColor(call: ToolCallData): Int = when {
        call.failed -> ChatUi.error(context)
        call.running -> ChatUi.primary(context)
        call.status == "completed" -> ChatUi.success(context)
        else -> ChatUi.warning(context)
    }

    private fun toolIcon(call: ToolCallData): Int {
        val name = call.name.lowercase(Locale.ROOT)
        return when {
            call.isQuestion -> R.drawable.ic_chat_question
            name.contains("bash") || name.contains("shell") || name.contains("terminal") -> R.drawable.ic_terminal
            name.contains("read") || name.contains("glob") || name.contains("grep") || name.contains("search") -> R.drawable.ic_search
            name.contains("edit") || name.contains("patch") || name.contains("write") || name.contains("apply") -> R.drawable.ic_edit
            name.contains("websearch") || name.contains("web_search") -> R.drawable.ic_public
            name.contains("web") || name.contains("fetch") || name.contains("http") || name.contains("link") -> R.drawable.ic_chat_link
            name.contains("task") || name.contains("subagent") || name.contains("agent") -> R.drawable.ic_chat_bolt
            name.contains("todo") -> R.drawable.ic_check_circle
            else -> R.drawable.ic_chat_bolt
        }
    }

    private fun toolSubtitle(call: ToolCallData): String {
        val subject = call.subject?.trim().orEmpty()
        return when {
            call.running && subject.isNotEmpty() -> subject
            call.running -> toolRunningLabel(call)
            call.failed && subject.isNotEmpty() -> subject
            call.failed -> "Có lỗi xảy ra"
            subject.isNotEmpty() -> subject
            else -> "Hoàn tất"
        }
    }

    private fun toolRunningLabel(call: ToolCallData): String = when {
        call.name.contains("bash") || call.name.contains("shell") -> "Đang chạy lệnh…"
        call.name.contains("edit") || call.name.contains("patch") || call.name.contains("write") -> "Đang áp dụng thay đổi…"
        call.name.contains("read") || call.name.contains("grep") || call.name.contains("glob") -> "Đang đọc và tìm kiếm…"
        call.name.contains("websearch") || call.name.contains("web_search") -> "Đang tìm kiếm web…"
        call.name.contains("web") || call.name.contains("fetch") -> "Đang lấy dữ liệu web…"
        call.name.contains("task") || call.name.contains("subagent") -> "Đang chạy tác vụ con…"
        call.isQuestion -> "Đang chờ câu trả lời…"
        else -> "Đang xử lý…"
    }

    // ------------------------------------------------------------------ notes

    private fun bindNote(root: LinearLayout, row: ChatRow.Note) {
        root.setPadding(dp(context, 4), dp(context, 4), dp(context, 4), dp(context, 4))
        if (row.title == null) {
            val body = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                setPadding(dp(context, 8), dp(context, 6), dp(context, 8), dp(context, 6))
            }
            val dot = ChatUi.text(context, "●", 10f, ChatUi.primary(context)).apply {
                setPadding(0, 0, dp(context, 8), 0)
            }
            if (row.key == "running") pulse(dot)
            body.addView(dot)
            body.addView(ChatUi.text(context, row.text, 12f, ChatUi.onSurfaceVariant(context)))
            root.addView(body)
            return
        }
        val card = ChatUi.card(context)
        val tint = if (row.isError) {
            MaterialColors.getColor(context, com.google.android.material.R.attr.colorOnErrorContainer, ChatUi.error(context))
        } else {
            ChatUi.primary(context)
        }
        if (row.isError) {
            card.setCardBackgroundColor(
                MaterialColors.getColor(
                    context,
                    com.google.android.material.R.attr.colorErrorContainer,
                    ChatUi.surfaceContainerLow(context),
                ),
            )
            card.strokeColor = ChatUi.withAlpha(tint, 0x55)
        }
        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(context, 12), dp(context, 10), dp(context, 12), dp(context, 10))
        }
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(
            ChatUi.iconBadge(
                context,
                if (row.isError) R.drawable.ic_info else R.drawable.ic_chat_bolt,
                tint,
                ChatUi.withAlpha(tint, 0x18),
            ),
        )
        val titleCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(ChatUi.text(context, row.title.orEmpty(), 14f, tint).apply { setTypeface(typeface, Typeface.BOLD) })
        titleCol.addView(ChatUi.text(context, row.text, 13f, if (row.isError) tint else ChatUi.onSurface(context)).apply {
            setTextIsSelectable(true)
            setPadding(0, dp(context, 4), 0, 0)
        })
        header.addView(titleCol)
        content.addView(header)
        if (row.isError) {
            val actions = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END
                setPadding(0, dp(context, 6), 0, 0)
            }
            actions.addView(copyAction(row.text, "Sao chép lỗi", "Đã sao chép lỗi."))
            actions.addView(
                iconAction(
                    R.drawable.ic_refresh,
                    "Gửi lại tin nhắn trước",
                    tint,
                ) { listener.onRetry() },
            )
            content.addView(actions)
        }
        card.addView(content)
        root.addView(card)
    }

    // ------------------------------------------------------------------ attention

    private fun bindPermission(root: LinearLayout, row: ChatRow.Permission) {
        root.setPadding(dp(context, 4), dp(context, 6), dp(context, 4), dp(context, 6))
        val card = ChatUi.card(context)
        card.strokeWidth = dp(context, 1)
        card.strokeColor = ChatUi.withAlpha(ChatUi.warning(context), 0x88)
        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(context, 12), dp(context, 10), dp(context, 12), dp(context, 10))
        }
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(
            ChatUi.iconBadge(
                context,
                R.drawable.ic_lock,
                ChatUi.warning(context),
                ChatUi.withAlpha(ChatUi.warning(context), 0x20),
            ),
        )
        val titleCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(ChatUi.text(context, "Cần quyền truy cập", 14f, ChatUi.warning(context)).apply {
            setTypeface(typeface, Typeface.BOLD)
        })
        titleCol.addView(ChatUi.text(context, row.request.summary, 13f, ChatUi.onSurface(context)).apply {
            setPadding(0, dp(context, 4), 0, 0)
        })
        header.addView(titleCol)
        content.addView(header)
        val actions = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        actions.addView(
            ChatUi.button(context, "Từ chối").apply {
                setOnClickListener { listener.onPermission(row.request, "reject") }
            },
        )
        actions.addView(
            ChatUi.button(context, "Cho phép").apply {
                setOnClickListener { listener.onPermission(row.request, "once") }
            },
        )
        actions.addView(
            ChatUi.button(context, "Luôn cho phép", filled = true).apply {
                setOnClickListener { listener.onPermission(row.request, "always") }
            },
        )
        content.addView(actions)
        card.addView(content)
        root.addView(card)
    }

    private fun bindForm(root: LinearLayout, row: ChatRow.Form) {
        val request = row.request
        root.setPadding(dp(context, 4), dp(context, 6), dp(context, 4), dp(context, 6))
        val card = ChatUi.card(context)
        card.strokeWidth = dp(context, 1)
        card.strokeColor = ChatUi.withAlpha(ChatUi.primary(context), 0x88)
        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(context, 12), dp(context, 10), dp(context, 12), dp(context, 10))
        }
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(
            ChatUi.iconBadge(
                context,
                if (request.isQuestion) R.drawable.ic_chat_question else R.drawable.ic_edit,
                ChatUi.primary(context),
                ChatUi.withAlpha(ChatUi.primary(context), 0x18),
            ),
        )
        val titleCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(
            ChatUi.text(
                context,
                if (request.isQuestion) "Câu hỏi từ OpenCode" else "Biểu mẫu từ OpenCode",
                14f,
                ChatUi.primary(context),
            ).apply { setTypeface(typeface, Typeface.BOLD) },
        )
        titleCol.addView(
            ChatUi.text(context, request.title, 13f, ChatUi.onSurface(context)).apply {
                setPadding(0, dp(context, 4), 0, 0)
            },
        )
        header.addView(titleCol)
        content.addView(header)
        // The question tool sends one choice field. Painting its options straight into the card
        // means the user can answer with one tap instead of opening a dialog whose choices are
        // hidden behind a "Trả lời" button first.
        val inline = request.fields.singleOrNull()
            ?.takeIf { request.isQuestion && it.options.isNotEmpty() }
        if (inline != null) {
            bindInlineQuestion(content, request, inline)
        } else {
            request.fields.forEach { field ->
                val title = field.title ?: field.key
                content.addView(
                    ChatUi.text(
                        context,
                        "• $title" + if (field.required) " *" else "",
                        13f,
                        ChatUi.onSurfaceVariant(context),
                    ).apply { setPadding(0, dp(context, 2), 0, 0) },
                )
                if (!field.description.isNullOrBlank()) {
                    content.addView(
                        ChatUi.text(
                            context,
                            field.description.orEmpty(),
                            11f,
                            ChatUi.onSurfaceVariant(context),
                        ).apply { setPadding(dp(context, 10), 0, 0, dp(context, 2)) },
                    )
                }
            }
            val actions = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END
            }
            actions.addView(
                ChatUi.button(context, "Bỏ qua").apply {
                    setOnClickListener { listener.onDismissForm(request) }
                },
            )
            actions.addView(
                ChatUi.button(context, "Trả lời", filled = true).apply {
                    setOnClickListener { listener.onForm(request) }
                },
            )
            content.addView(actions)
        }
        card.addView(content)
        root.addView(card)
    }

    /**
     * A one-field question, answered in place. Single choice options submit on tap; a multiselect
     * or a "Khác…" answer gathers its values and submits through the same reply route.
     */
    private fun bindInlineQuestion(
        content: LinearLayout,
        request: FormRequest,
        field: FormField,
    ) {
        if (!field.title.isNullOrBlank() && field.title != request.title) {
            content.addView(
                ChatUi.text(context, field.title.orEmpty(), 13f, ChatUi.onSurfaceVariant(context)).apply {
                    setPadding(0, 0, 0, dp(context, 2))
                },
            )
        }
        if (!field.description.isNullOrBlank()) {
            content.addView(
                ChatUi.text(context, field.description.orEmpty(), 11f, ChatUi.onSurfaceVariant(context)).apply {
                    setPadding(0, 0, 0, dp(context, 2))
                },
            )
        }
        val multi = field.type == "multiselect"
        val checks = ArrayList<Pair<String, CheckBox>>()
        if (multi) {
            field.options.forEach { option ->
                checks += option.value to CheckBox(context).apply {
                    text = option.label
                    tag = option.value
                    setPadding(0, dp(context, 2), 0, dp(context, 2))
                }
                content.addView(checks.last().second)
                if (!option.description.isNullOrBlank()) {
                    content.addView(
                        ChatUi.text(context, option.description.orEmpty(), 11f, ChatUi.onSurfaceVariant(context))
                            .apply { setPadding(dp(context, 28), 0, 0, dp(context, 4)) },
                    )
                }
            }
        } else {
            val choices = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
            field.options.forEach { option ->
                val button = ChatUi.button(context, option.label).apply {
                    gravity = Gravity.START or Gravity.CENTER_VERTICAL
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { topMargin = dp(context, 4) }
                    setOnClickListener {
                        val answer = JSONObject().put(field.key, option.value)
                        listener.onFormAnswer(request, answer)
                    }
                }
                choices.addView(button)
                if (!option.description.isNullOrBlank()) {
                    choices.addView(
                        ChatUi.text(context, option.description.orEmpty(), 11f, ChatUi.onSurfaceVariant(context))
                            .apply { setPadding(dp(context, 12), 0, dp(context, 12), dp(context, 2)) },
                    )
                }
            }
            content.addView(choices)
        }
        val custom = if (field.custom) {
            EditText(context).apply {
                hint = "Khác…"
                setSingleLine()
            }.also { content.addView(it) }
        } else {
            null
        }
        val actions = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        actions.addView(
            ChatUi.button(context, "Bỏ qua").apply {
                setOnClickListener { listener.onDismissForm(request) }
            },
        )
        // A single-choice field already submits when an option is tapped; the explicit button is
        // only needed for a multiselect or for the free-form "Khác…" answer.
        if (multi || custom != null) {
            actions.addView(
                ChatUi.button(context, "Gửi", filled = true).apply {
                    setOnClickListener {
                        val answer = JSONObject()
                        if (multi) {
                            val array = JSONArray()
                            checks.forEach { (value, check) ->
                                if (check.isChecked) array.put(value)
                            }
                            custom?.text?.toString()?.trim()
                                ?.takeIf { it.isNotEmpty() }
                                ?.let { array.put(it) }
                            answer.put(field.key, array)
                        } else {
                            val text = custom?.text?.toString()?.trim().orEmpty()
                            if (text.isEmpty()) return@setOnClickListener
                            answer.put(field.key, text)
                        }
                        listener.onFormAnswer(request, answer)
                    }
                },
            )
        }
        content.addView(actions)
    }

    private fun bindEarlier(root: LinearLayout) {
        root.setPadding(dp(context, 4), dp(context, 8), dp(context, 4), dp(context, 8))
        root.gravity = Gravity.CENTER
        root.addView(
            ChatUi.button(context, "Tải tin nhắn cũ hơn").apply {
                setOnClickListener { listener.onLoadEarlier() }
            },
        )
    }

    private fun attachmentChip(name: String): View {
        val chip = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = androidx.core.content.ContextCompat.getDrawable(context, R.drawable.bg_chip)
            setPadding(dp(context, 8), dp(context, 4), dp(context, 8), dp(context, 4))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(context, 4) }
        }
        chip.addView(
            ChatUi.text(context, "📎", 11f, ChatUi.onSurfaceVariant(context)).apply {
                setPadding(0, 0, dp(context, 6), 0)
            },
        )
        chip.addView(
            ChatUi.text(context, name, 12f, ChatUi.onSurface(context)).apply {
                typeface = Typeface.MONOSPACE
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.MIDDLE
            },
        )
        return chip
    }

    /**
     * A soft repeating fade for a live indicator. The animator is tied to the view's attachment:
     * rebinding the row (a streaming refresh or a scroll) cancels it and restores the alpha.
     */
    private fun pulse(view: View) {
        view.alpha = 1f
        val animator = ObjectAnimator.ofFloat(view, View.ALPHA, 1f, 0.35f).apply {
            duration = 700L
            repeatMode = ValueAnimator.REVERSE
            repeatCount = ValueAnimator.INFINITE
            interpolator = DecelerateInterpolator()
            start()
        }
        view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                if (!animator.isStarted) animator.start()
            }

            override fun onViewDetachedFromWindow(v: View) {
                animator.cancel()
                v.alpha = 1f
            }
        })
    }

    private fun formatDuration(millis: Long): String = when {
        millis < 1_000L -> "$millis ms"
        millis < 60_000L -> String.format(Locale.US, "%.1f giây", millis / 1000.0)
        else -> "${millis / 60_000L} phút"
    }

    private fun formatCount(value: Long): String = when {
        value < 1_000L -> value.toString()
        value < 1_000_000L -> String.format(Locale.US, "%.1fk", value / 1_000.0)
        else -> String.format(Locale.US, "%.1fM", value / 1_000_000.0)
    }

    private fun formatCost(value: Double): String =
        if (value >= 1.0) String.format(Locale.US, "$%.2f", value)
        else String.format(Locale.US, "$%.4f", value)

    private fun dp(context: Context, value: Int): Int = ChatUi.dp(context, value)

    companion object {
        private const val TYPE_USER = 0
        private const val TYPE_ASSISTANT = 1
        private const val TYPE_REASONING = 2
        private const val TYPE_TOOL = 3
        private const val TYPE_NOTE = 4
        private const val TYPE_PERMISSION = 5
        private const val TYPE_FORM = 6
        private const val TYPE_EARLIER = 7

        /** Payload of a row that was rebound only because its header was tapped. */
        private const val PAYLOAD_TOGGLE = 1
        private const val TOGGLE_DURATION = 180L
        private const val CHEVRON_DURATION = 180L
    }
}
