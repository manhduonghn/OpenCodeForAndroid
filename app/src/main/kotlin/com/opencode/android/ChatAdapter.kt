package com.opencode.android

import android.content.Context
import android.content.Intent
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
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
 * collapsible reasoning, compact inline tool rows grouped under a "Đã dùng N công cụ" header (with
 * the shell output, patch or todo list under the row), a live "assistant is thinking" card, system
 * notices, pending permission requests and server forms. Expansion state stays in the adapter, so a
 * streaming refresh does not close a row the user opened.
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
        fun onOpenPath(path: String)
        fun onOpenSession(id: String)
        fun onCopied(message: String)
        /** Re-send the most recent user prompt after a failed or unsatisfying answer. */
        fun onRetry()
    }

    class RowHolder(val root: LinearLayout) : RecyclerView.ViewHolder(root)

    private var rows: List<ChatRow> = emptyList()
    private val expanded = HashSet<String>()

    /** Rows whose long output the reader asked to see in full, by row key. */
    private val expandedOutput = HashSet<String>()

    /** A run of consecutive ordinary tools, painted as one compact card. */
    private data class ToolGroup(
        val key: String,
        val start: Int,
        val size: Int,
        /** Calls made, counting repeated identical calls in one row. */
        val calls: Int,
        val summary: String,
        val failed: Int,
        val running: Boolean,
    )

    /** Every tool row in a group points at the same [ToolGroup], keyed by the row key. */
    private var toolGroups: Map<String, ToolGroup> = emptyMap()

    /** Groups the reader collapsed, by the first tool's key. Groups start open. */
    private val collapsedToolGroups = HashSet<String>()

    /** True only while a toggled row is being rebound, so streaming refreshes do not re-animate. */
    private var animatingToggle = false

    /**
     * Everything in an assistant card except its Markdown text. While this is unchanged, a streamed
     * delta can repaint the text blocks in place and leave the header, footer and typing dots as
     * they are.
     */
    private data class AssistantShape(
        val key: String,
        val inProgress: Boolean,
        val blank: Boolean,
        val agent: String,
        val model: String,
        val time: Long,
        val durationMs: Long,
        val tokens: TokenUsage?,
        val cost: Double?,
        val retryable: Boolean,
    )

    /** One painted Markdown piece; text blocks can be repainted without touching their neighbours. */
    private class BoundMarkdown(
        val kind: ChatMarkdownBlocks.Kind,
        var markdown: String,
        var language: String,
    ) {
        lateinit var view: View
        var textView: TextView? = null
        var label: TextView? = null
        var codeView: TextView? = null

        fun matches(block: ChatMarkdownBlocks.Block): Boolean =
            kind == block.kind && markdown == block.markdown && language == block.language
    }

    private class AssistantBinding(
        val key: String,
        val shape: AssistantShape,
        val body: LinearLayout,
        val blocks: MutableList<BoundMarkdown>,
        var text: String,
    ) {
        fun matches(row: ChatRow.Assistant, shape: AssistantShape): Boolean =
            row.key == key && this.shape == shape
    }

    /**
     * A reasoning card paints either the open Markdown or a one-line preview. Both can be updated
     * in place while the thought streams; the card only needs a full rebuild when it opens, closes
     * or settles.
     */
    private class ReasoningBinding(
        val key: String,
        val inProgress: Boolean,
        val open: Boolean,
        var textView: TextView?,
        var text: String,
    ) {
        fun matches(row: ChatRow.Reasoning): Boolean =
            row.key == key && row.inProgress == inProgress
    }

    /**
     * What the reader has typed/ticked into an inline question card, keyed by form and field.
     *
     * A streaming refresh can legitimately rebuild that row (the server re-sends the request, a
     * failed reply puts it back). Without this state the field was recreated empty, which looked
     * like the card flashing and lost the answer mid-typing.
     */
    private val inlineDrafts = HashMap<String, String>()
    private val inlineChecks = HashMap<String, MutableSet<String>>()

    private fun inlineKey(formID: String, fieldKey: String): String = formID + "\u0000" + fieldKey

    /**
     * Reconcile instead of `notifyDataSetChanged`: a streaming session refreshes the transcript
     * every few hundred milliseconds, and repainting every row on each tick both loses scroll
     * position and makes selectable text impossible to use. The row keys are stable, so the diff
     * only rebinds the parts that actually changed.
     */
    fun submit(newRows: List<ChatRow>) {
        if (rows === newRows) return
        if (rows.isEmpty() && newRows.isEmpty()) return
        // The same content arrives on most refreshes (the run is blocked, or the change only
        // touched live state). Skip the diff entirely instead of walking the whole transcript.
        if (rows == newRows) return
        val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
            override fun getOldListSize(): Int = rows.size

            override fun getNewListSize(): Int = newRows.size

            override fun areItemsTheSame(oldPosition: Int, newPosition: Int): Boolean {
                val old = rows[oldPosition]
                val new = newRows[newPosition]
                return old.javaClass == new.javaClass && old.key == new.key
            }

            override fun areContentsTheSame(oldPosition: Int, newPosition: Int): Boolean =
                sameContent(rows[oldPosition], newRows[newPosition])
        }, false)
        rows = newRows
        toolGroups = buildToolGroups(newRows)
        diff.dispatchUpdatesTo(this)
    }

    /**
     * The server may serialize a form's metadata object in a different key order between reads.
     * The card itself does not use that JSON, so such a read must not rebuild the question while
     * the user is typing an answer in it.
     */
    private fun sameContent(old: ChatRow, new: ChatRow): Boolean {
        if (old is ChatRow.Form && new is ChatRow.Form) {
            return old.key == new.key &&
                old.request.copy(metadataJson = null) == new.request.copy(metadataJson = null)
        }
        return old == new
    }

    /** Repaint one row after an expansion toggle without disturbing the rest of the list. */
    private fun toggleExpanded(key: String) {
        if (!expanded.add(key)) expanded.remove(key)
        val index = rows.indexOfFirst { it.key == key }
        if (index >= 0) notifyItemChanged(index, PAYLOAD_TOGGLE) else notifyDataSetChanged()
    }

    /** Repaint one row after its output fold toggles, on the same height/fade transition. */
    private fun toggleOutput(key: String) {
        if (!expandedOutput.add(key)) expandedOutput.remove(key)
        val index = rows.indexOfFirst { it.key == key }
        if (index >= 0) notifyItemChanged(index, PAYLOAD_OUTPUT) else notifyDataSetChanged()
    }

    /**
     * Whether the body of [key] is on screen. A running shell writes several times a second; if its
     * row is closed (the usual case) that output is not painted, so the transcript does not need a
     * repaint for every captured chunk.
     */
    fun showsToolOutput(key: String): Boolean {
        if (!expanded.contains(key)) return false
        val group = toolGroups[key] ?: return true
        return group.key !in collapsedToolGroups
    }

    /**
     * Consecutive ordinary tools share one card with a "Đã dùng N công cụ" header. The header
     * summarizes what ran before anything is opened, so a read, an edit and a glob are never
     * mistaken for one shell command.
     */
    private fun buildToolGroups(rows: List<ChatRow>): Map<String, ToolGroup> {
        if (rows.isEmpty()) return emptyMap()
        val groups = HashMap<String, ToolGroup>()
        var index = 0
        while (index < rows.size) {
            val row = rows[index]
            if (row !is ChatRow.Tool || !ChatToolRows.groupable(row.call)) {
                index++
                continue
            }
            var end = index
            while (end + 1 < rows.size) {
                val next = rows[end + 1]
                if (next !is ChatRow.Tool || !ChatToolRows.groupable(next.call)) break
                end++
            }
            val members = rows.subList(index, end + 1).map { it as ChatRow.Tool }
            val group = ToolGroup(
                key = members.first().key,
                start = index,
                size = members.size,
                calls = members.sumOf { it.call.repeatCount },
                summary = ChatToolRows.summary(members),
                failed = members.count { it.call.failed },
                running = members.any { it.call.running },
            )
            for (member in members) groups[member.key] = group
            index = end + 1
        }
        return groups
    }

    private fun toggleToolGroup(key: String) {
        if (!collapsedToolGroups.add(key)) collapsedToolGroups.remove(key)
        // Look the group up again: a streaming refresh may have moved or resized it since the
        // header was bound.
        val group = toolGroups[key]
        if (group != null) {
            notifyItemRangeChanged(group.start, group.size, PAYLOAD_TOGGLE)
        } else {
            notifyDataSetChanged()
        }
    }

    /** Keys that are already expanded, so a new adapter can keep the state across recreation. */
    fun expansionState(): Set<String> = HashSet(expanded)

    fun restoreExpansion(state: Set<String>) {
        expanded.clear()
        expanded.addAll(state)
    }

    /** Key of the row at [position], used to restore the scroll anchor after recreation. */
    fun rowKeyAt(position: Int): String? = rows.getOrNull(position)?.key

    /** Current position of [key], or -1 when the row is no longer in the transcript. */
    fun positionOfKey(key: String): Int = rows.indexOfFirst { it.key == key }

    override fun getItemCount(): Int = rows.size

    override fun getItemViewType(position: Int): Int = when (rows[position]) {
        is ChatRow.User -> TYPE_USER
        is ChatRow.Assistant -> TYPE_ASSISTANT
        is ChatRow.Reasoning -> TYPE_REASONING
        is ChatRow.Tool -> TYPE_TOOL
        is ChatRow.Note -> TYPE_NOTE
        is ChatRow.Live -> TYPE_LIVE
        is ChatRow.Permission -> TYPE_PERMISSION
        is ChatRow.Form -> TYPE_FORM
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
        bindRow(holder, position, allowReuse = true)
    }

    /**
     * A tap on a tool or reasoning header rebinds only that row. The delayed transition turns the
     * height/fade change into an animation instead of a card that snaps open or closed.
     */
    override fun onBindViewHolder(holder: RowHolder, position: Int, payloads: MutableList<Any>) {
        val toggle = payloads.contains(PAYLOAD_TOGGLE)
        if (toggle || payloads.contains(PAYLOAD_OUTPUT)) {
            TransitionManager.beginDelayedTransition(
                holder.root,
                AutoTransition().apply {
                    duration = TOGGLE_DURATION
                    interpolator = DecelerateInterpolator()
                },
            )
        }
        animatingToggle = toggle
        // A payload rebind is a deliberate structure change (open/close, fold/unfold) and must
        // rebuild the row down to the animated height. Streaming refreshes arrive without one.
        bindRow(holder, position, allowReuse = false)
        animatingToggle = false
    }

    private fun bindRow(holder: RowHolder, position: Int, allowReuse: Boolean) {
        val root = holder.root
        val row = rows[position]
        val group = toolGroups[row.key]
        if (group != null &&
            row.key != group.key &&
            group.key in collapsedToolGroups
        ) {
            // The group header already told the reader what ran; a collapsed member takes no room.
            root.removeAllViews()
            root.setTag(null)
            root.setPadding(0, 0, 0, 0)
            root.visibility = View.GONE
            return
        }

        // An assistant reply only ever grows while it streams. Reuse its card and every completed
        // Markdown block instead of rebuilding the whole row for each delta; otherwise the header,
        // footer, typing dots and every paragraph were recreated and re-measured several times a
        // second, which is the hitch that showed up late in long answers.
        if (allowReuse) {
            val assistant = root.getTag() as? AssistantBinding
            if (row is ChatRow.Assistant &&
                assistant != null &&
                assistant.matches(row, assistantShape(row))
            ) {
                root.visibility = View.VISIBLE
                updateAssistant(assistant, row)
                return
            }
            val reasoning = root.getTag() as? ReasoningBinding
            if (row is ChatRow.Reasoning &&
                reasoning != null &&
                reasoning.open == expanded.contains(row.key) &&
                reasoning.matches(row)
            ) {
                root.visibility = View.VISIBLE
                updateReasoning(reasoning, row)
                return
            }
        }

        // Keep the old binding so a full rebuild can tell a brand-new reply from a row that only
        // changed shape (blank card → first token, streaming → finished) and animate the change
        // once instead of replaying the entrance on every rebind.
        val previousAssistant = root.getTag() as? AssistantBinding
        val previousReasoning = root.getTag() as? ReasoningBinding
        root.removeAllViews()
        root.setTag(null)
        // A recycled holder may have been a right-aligned user bubble; every other row starts at
        // the leading edge unless it sets its own gravity (the user bubble).
        root.gravity = Gravity.START
        root.visibility = View.VISIBLE
        root.background = null
        (root.layoutParams as? RecyclerView.LayoutParams)?.let { params ->
            params.topMargin = 0
            params.bottomMargin = 0
            params.marginStart = 0
            params.marginEnd = 0
        }
        when (row) {
            is ChatRow.User -> bindUser(root, row)
            is ChatRow.Assistant -> bindAssistant(root, row, previousAssistant)
            is ChatRow.Reasoning -> bindReasoning(root, row, previousReasoning)
            is ChatRow.Tool -> bindTool(root, row)
            is ChatRow.Note -> bindNote(root, row)
            is ChatRow.Live -> bindLive(root, row)
            is ChatRow.Permission -> bindPermission(root, row)
            is ChatRow.Form -> bindForm(root, row)
        }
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
            val onContainer = MaterialColors.getColor(
                context,
                com.google.android.material.R.attr.colorOnPrimaryContainer,
                ChatUi.onSurface(context),
            )
            content.addView(
                ChatUi.text(context, row.text, 15f, onContainer).apply {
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

    private fun bindAssistant(
        root: LinearLayout,
        row: ChatRow.Assistant,
        prior: AssistantBinding?,
    ) {
        root.setPadding(dp(context, 2), dp(context, 6), dp(context, 8), dp(context, 6))

        // A tag from another row is a recycled holder, not this row's previous state. Only a
        // matching key can tell us that the blank card just received its first token or that a
        // streaming reply just settled.
        val previous = prior?.takeIf { it.key == row.key }
        val firstPaint = previous == null
        val firstText = previous != null && previous.shape.blank && row.text.isNotBlank()
        val justFinished = previous != null && previous.shape.inProgress && !row.inProgress

        val card = ChatUi.card(context).apply {
            setCardBackgroundColor(ChatUi.surfaceContainerLow(context))
            strokeWidth = dp(context, 1)
            strokeColor = ChatUi.withAlpha(ChatUi.outline(context), 0x1E)
            radius = dp(context, 18).toFloat()
        }
        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(context, 14), dp(context, 12), dp(context, 14), dp(context, 10))
        }

        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val tint = if (row.inProgress) ChatUi.primary(context) else ChatUi.secondary(context)
        val badge = ChatUi.iconBadge(
            context,
            R.drawable.ic_chat_bolt,
            tint,
            ChatUi.withAlpha(tint, if (row.inProgress) 0x26 else 0x14),
        )
        header.addView(badge)

        val titleCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val headline = ChatUi.text(context, "OpenCode", 14f, ChatUi.onSurface(context)).apply {
            setTypeface(typeface, Typeface.BOLD)
        }
        titleCol.addView(headline)

        val agentLabel = row.agent.trim()
            .takeIf { it.isNotEmpty() }
            ?.let { name ->
                name.replaceFirstChar { c ->
                    if (c.isLowerCase()) c.titlecase(Locale.getDefault()) else c.toString()
                }
            }
            ?.takeIf { !it.equals("OpenCode", ignoreCase = true) }
        val liveLabel = when {
            !row.inProgress -> null
            row.text.isBlank() -> "đang suy nghĩ"
            else -> "đang viết"
        }
        val subtitle = listOfNotNull(
            agentLabel,
            row.model.takeIf { it.isNotBlank() },
            liveLabel,
        ).joinToString(" · ").ifEmpty {
            if (row.inProgress) "Đang trả lời" else "Trợ lý"
        }
        val subtitleView = ChatUi.label(context, subtitle, ChatUi.onSurfaceVariant(context)).apply {
            setPadding(0, dp(context, 2), 0, 0)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        titleCol.addView(subtitleView)
        header.addView(titleCol)
        if (row.inProgress) {
            // Once the first token arrives the typing dots leave, so this dot carries the
            // "still working" signal for the rest of the reply.
            header.addView(
                LivePulseView(context).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(context, 14), dp(context, 14)).apply {
                        marginStart = dp(context, 4)
                    }
                },
            )
        }
        content.addView(header)

        if (row.inProgress && row.text.isBlank()) {
            content.addView(
                typingIndicator("Đang suy nghĩ").apply {
                    setPadding(0, dp(context, 10), 0, 0)
                },
            )
        }

        val body = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(context, 10), 0, dp(context, 2))
        }
        val binding = AssistantBinding(
            key = row.key,
            shape = assistantShape(row),
            body = body,
            blocks = ArrayList(),
            text = row.text,
        )
        if (row.text.isNotBlank()) {
            val blocks = ChatMarkdownBlocks.split(row.text)
            blocks.forEachIndexed { index, block ->
                val bound = createMarkdownBlock(
                    binding = binding,
                    block = block,
                    streaming = row.inProgress && index == blocks.lastIndex,
                    previous = binding.blocks.lastOrNull()?.kind,
                )
                binding.blocks += bound
                body.addView(bound.view)
            }
            content.addView(body)
        }

        if (row.inProgress && row.text.isNotBlank()) {
            content.addView(
                typingIndicator("Đang viết").apply {
                    setPadding(0, dp(context, 2), 0, 0)
                },
            )
        }

        val details = ArrayList<String>()
        if (row.durationMs > 0L) details += formatDuration(row.durationMs)
        row.tokens?.let { usage ->
            if (usage.total > 0L) details += "${formatCount(usage.total)} token"
        }
        row.cost?.takeIf { it > 0.0 }?.let { details += formatCost(it) }
        val age = OpenCodeApi.relativeAge(row.time)
        if (age.isNotEmpty()) details += age

        val hasActions = row.text.isNotBlank() && !row.inProgress
        val hasRetry = retryable(row)
        var footer: View? = null
        if (details.isNotEmpty() || hasActions || hasRetry) {
            content.addView(
                View(context).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        dp(context, 1),
                    ).apply {
                        topMargin = dp(context, 8)
                        bottomMargin = dp(context, 6)
                    }
                    setBackgroundColor(ChatUi.withAlpha(ChatUi.outline(context), 0x22))
                },
            )
            val footerRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                )
            }
            footer = footerRow
            val meta = if (details.isEmpty()) "" else details.joinToString(" · ")
            footerRow.addView(
                ChatUi.label(context, meta, ChatUi.onSurfaceVariant(context)).apply {
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    alpha = 0.92f
                },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
            )
            if (hasActions) {
                footerRow.addView(copyAction(row.text, "Sao chép câu trả lời", "Đã sao chép câu trả lời."))
                footerRow.addView(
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
            if (hasRetry) {
                footerRow.addView(
                    iconAction(
                        R.drawable.ic_refresh,
                        "Gửi lại tin nhắn trước",
                        ChatUi.primary(context),
                    ) { listener.onRetry() },
                )
            }
            content.addView(footerRow)
        }

        card.addView(content)
        root.addView(card)
        root.setTag(binding)

        // One-shot transitions. Streaming refreshes either reuse the binding in place or rebuild
        // it for a legitimate shape change; in both cases the previous tag tells us what changed,
        // so none of these replays on every token.
        if (firstPaint && row.inProgress) {
            ChatMotion.enter(card, distanceDp = 8f, durationMs = 220L, fromScale = 0.985f)
            ChatMotion.pop(badge, fromScale = 0.86f, durationMs = 280L)
        }
        if (firstText) {
            // The blank "thinking" card has just become a reply: let the text and the new
            // subtitle settle in instead of snapping a full paragraph into the card.
            ChatMotion.enter(body, distanceDp = 4f, durationMs = 220L, fromScale = 0.995f)
            ChatMotion.enter(subtitleView, distanceDp = 2f, durationMs = 180L)
            ChatMotion.pop(badge, fromScale = 0.92f, durationMs = 220L)
        }
        if (justFinished) {
            // The answer stopped streaming. The caret and the live dot are gone with the old
            // binding; the footer with copy/share/retry arrives on the same short rise. A reply
            // that completed before its first text was painted hits both branches, so only the
            // larger first-text pop is kept.
            footer?.let { ChatMotion.enter(it, distanceDp = 3f, durationMs = 220L) }
            if (!firstText) ChatMotion.pop(badge, fromScale = 0.92f, durationMs = 240L)
        }
    }

    /**
     * The live "assistant is working" card shown while a run has no row of its own yet: between
     * tapping send and the first streamed token, or while the model thinks after a tool finished.
     *
     * It mirrors the assistant card's header (same badge, brand and model) so the transcript does
     * not jump when the first real row replaces it. The typing dots under the header and the
     * breathing dot at the end of the header keep the wait readable without an indeterminate bar.
     */
    private fun bindLive(root: LinearLayout, row: ChatRow.Live) {
        root.setPadding(dp(context, 2), dp(context, 6), dp(context, 8), dp(context, 6))

        val card = ChatUi.card(context).apply {
            setCardBackgroundColor(ChatUi.surfaceContainerLow(context))
            strokeWidth = dp(context, 1)
            strokeColor = ChatUi.withAlpha(ChatUi.primary(context), 0x33)
            radius = dp(context, 18).toFloat()
        }
        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(context, 14), dp(context, 12), dp(context, 14), dp(context, 10))
        }

        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val tint = ChatUi.primary(context)
        val badge = ChatUi.iconBadge(
            context,
            R.drawable.ic_chat_bolt,
            tint,
            ChatUi.withAlpha(tint, 0x26),
        )
        header.addView(badge)
        val titleCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(
            ChatUi.text(context, "OpenCode", 14f, ChatUi.onSurface(context)).apply {
                setTypeface(typeface, Typeface.BOLD)
            },
        )
        val meta = listOfNotNull(
            row.agent.takeIf { it.isNotBlank() && !it.equals("OpenCode", ignoreCase = true) && it != "Mặc định" },
            row.model.takeIf { it.isNotBlank() && it != "Mặc định" },
        ).joinToString(" · ").ifEmpty { "Trợ lý" }
        titleCol.addView(
            ChatUi.label(context, meta, ChatUi.onSurfaceVariant(context)).apply {
                setPadding(0, dp(context, 2), 0, 0)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            },
        )
        header.addView(titleCol)
        header.addView(
            LivePulseView(context).apply {
                layoutParams = LinearLayout.LayoutParams(dp(context, 14), dp(context, 14)).apply {
                    marginStart = dp(context, 4)
                }
            },
        )
        content.addView(header)
        content.addView(
            typingIndicator(row.status.ifBlank { "Đang suy nghĩ" }).apply {
                setPadding(0, dp(context, 10), 0, 0)
            },
        )

        card.addView(content)
        root.addView(card)
        // The live row is inserted and removed often around tool calls; the small badge pop makes
        // its return feel like the assistant resumed instead of a card appearing from nowhere.
        ChatMotion.pop(badge, fromScale = 0.88f, durationMs = 260L)
    }

    // ------------------------------------------------------------------ assistant blocks

    private fun assistantShape(row: ChatRow.Assistant): AssistantShape = AssistantShape(
        key = row.key,
        inProgress = row.inProgress,
        blank = row.text.isBlank(),
        agent = row.agent,
        model = row.model,
        time = row.time,
        durationMs = row.durationMs,
        tokens = row.tokens,
        cost = row.cost,
        retryable = retryable(row),
    )

    /**
     * Paint one Markdown piece. Text blocks are separate TextViews so a streamed paragraph only
     * re-lays out itself; a fenced code block keeps its card with a live copy target.
     */
    private fun createMarkdownBlock(
        binding: AssistantBinding,
        block: ChatMarkdownBlocks.Block,
        streaming: Boolean,
        previous: ChatMarkdownBlocks.Kind?,
    ): BoundMarkdown {
        val bound = BoundMarkdown(block.kind, block.markdown, block.language)
        when (block.kind) {
            ChatMarkdownBlocks.Kind.Text -> {
                val view = ChatUi.markdown(
                    context = context,
                    value = block.markdown,
                    streaming = streaming,
                    streamCapable = true,
                )
                view.layoutParams = textBlockParams(previous)
                // Long-press copies the whole reply, including Markdown source, without breaking
                // link taps (a selectable TextView would swallow them).
                view.setOnLongClickListener {
                    ChatUi.copy(context, "OpenCode", binding.text)
                    listener.onCopied("Đã sao chép câu trả lời.")
                    true
                }
                bound.view = view
                bound.textView = view
            }

            ChatMarkdownBlocks.Kind.Code -> {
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
                val label = ChatUi.label(
                    context,
                    codeLabel(block.language, streaming),
                    codeLabelColor(streaming),
                )
                header.addView(
                    label,
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
                )
                header.addView(
                    copyAction(
                        { bound.markdown },
                        "Sao chép mã",
                        "Đã sao chép mã.",
                        sizeDp = 30,
                    ),
                )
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
                    text = ChatUi.stripTerminalControl(block.markdown).trimEnd()
                    setTextIsSelectable(true)
                    setHorizontallyScrolling(true)
                    setPadding(0, dp(context, 4), dp(context, 4), 0)
                    setOnLongClickListener {
                        ChatUi.copy(context, "OpenCode", bound.markdown)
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
                bound.view = card
                bound.label = label
                bound.codeView = code
            }
        }
        return bound
    }

    /**
     * Repaint a reply that is still streaming. Completed blocks stay untouched; the block that grew
     * is updated in place, and a new paragraph or fence is appended with the same motion a fresh
     * paragraph gets.
     */
    private fun updateAssistant(binding: AssistantBinding, row: ChatRow.Assistant) {
        if (row.text == binding.text) return
        binding.text = row.text
        val blocks = ChatMarkdownBlocks.split(row.text)
        val old = binding.blocks
        var shared = 0
        while (shared < old.size && shared < blocks.size && old[shared].matches(blocks[shared])) {
            shared++
        }
        val tail = old.lastOrNull()
        // The common delta grows the last block. Keeping that view avoids recreating a paragraph
        // (and restarting its caret) for every token.
        val grewTail = tail != null &&
            blocks.size >= old.size &&
            shared >= old.lastIndex &&
            tail.kind == blocks[old.lastIndex].kind &&
            blocks[old.lastIndex].markdown.startsWith(tail.markdown)
        var appendFrom = shared
        if (grewTail) {
            val stillLast = old.size == blocks.size
            updateMarkdownBlock(
                bound = tail,
                block = blocks[old.lastIndex],
                streaming = row.inProgress && stillLast,
            )
            appendFrom = old.size
        } else {
            while (old.size > shared) {
                binding.body.removeViewAt(old.lastIndex)
                old.removeAt(old.lastIndex)
            }
        }
        for (index in appendFrom until blocks.size) {
            val previous = old.lastOrNull()?.kind
            val bound = createMarkdownBlock(
                binding = binding,
                block = blocks[index],
                streaming = row.inProgress && index == blocks.lastIndex,
                previous = previous,
            )
            old += bound
            binding.body.addView(bound.view)
            fadeInBlock(bound.view)
        }
        val last = blocks.lastIndex
        binding.blocks.forEachIndexed { index, bound ->
            val streaming = row.inProgress && index == last
            when (bound.kind) {
                ChatMarkdownBlocks.Kind.Text ->
                    (bound.textView as? StreamingTextView)?.setStreaming(streaming)
                ChatMarkdownBlocks.Kind.Code -> updateCodeLabel(bound, streaming)
            }
            applyTextBlockGap(binding, index, bound)
        }
        binding.body.requestLayout()
    }

    private fun updateMarkdownBlock(
        bound: BoundMarkdown,
        block: ChatMarkdownBlocks.Block,
        streaming: Boolean,
    ) {
        val changed = bound.markdown != block.markdown || bound.language != block.language
        bound.markdown = block.markdown
        bound.language = block.language
        when (bound.kind) {
            ChatMarkdownBlocks.Kind.Text -> {
                (bound.textView as? StreamingTextView)?.setStreaming(streaming)
                if (changed) {
                    bound.textView?.text = ChatMarkdown.toSpanned(
                        context,
                        block.markdown,
                        ChatUi.onSurface(context),
                    )
                }
            }

            ChatMarkdownBlocks.Kind.Code -> {
                if (changed) {
                    val value = ChatUi.stripTerminalControl(block.markdown).trimEnd()
                    if (bound.codeView?.text?.toString() != value) bound.codeView?.text = value
                }
                updateCodeLabel(bound, streaming)
            }
        }
    }

    private fun updateCodeLabel(bound: BoundMarkdown, streaming: Boolean) {
        val value = codeLabel(bound.language, streaming)
        if (bound.label?.text?.toString() != value) bound.label?.text = value
        bound.label?.setTextColor(codeLabelColor(streaming))
    }

    private fun codeLabel(language: String, streaming: Boolean): String = buildString {
        append(language.ifBlank { "code" })
        if (streaming) append(" · đang viết")
    }

    private fun codeLabelColor(streaming: Boolean): Int =
        if (streaming) ChatUi.primary(context) else ChatUi.onSurfaceVariant(context)

    private fun textBlockParams(previous: ChatMarkdownBlocks.Kind?): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply {
            if (previous == ChatMarkdownBlocks.Kind.Text) {
                topMargin = dp(context, ASSISTANT_BLOCK_GAP_DP)
            }
        }

    private fun applyTextBlockGap(binding: AssistantBinding, index: Int, bound: BoundMarkdown) {
        if (bound.kind != ChatMarkdownBlocks.Kind.Text) return
        val wanted = if (index > 0 &&
            binding.blocks[index - 1].kind == ChatMarkdownBlocks.Kind.Text
        ) {
            dp(context, ASSISTANT_BLOCK_GAP_DP)
        } else {
            0
        }
        val params = bound.view.layoutParams as? LinearLayout.LayoutParams ?: return
        if (params.topMargin == wanted) return
        params.topMargin = wanted
        bound.view.layoutParams = params
    }

    /** A new paragraph arriving after the reply is already on screen fades in instead of popping. */
    private fun fadeInBlock(view: View) {
        ChatMotion.enter(view, distanceDp = 5f, durationMs = 180L, fromScale = 0.99f)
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
    ): ImageView = copyAction({ text }, description, copiedMessage, sizeDp)

    /**
     * Copy target whose text can grow while the reader watches, such as a code block that is still
     * streaming. The action reads the current text instead of the text at bind time.
     */
    private fun copyAction(
        text: () -> String,
        description: String,
        copiedMessage: String,
        sizeDp: Int = 36,
    ): ImageView =
        iconAction(R.drawable.ic_copy, description, ChatUi.primary(context), sizeDp) { view ->
            ChatUi.copy(context, "OpenCode", text())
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

    private fun bindReasoning(
        root: LinearLayout,
        row: ChatRow.Reasoning,
        prior: ReasoningBinding?,
    ) {
        root.setPadding(dp(context, 4), dp(context, 4), dp(context, 4), dp(context, 4))
        // A streaming reasoning card stays closed like a finished one: it used to open on every
        // delta and snap shut when the thought ended, which resized the transcript twice per
        // thought. The header still says "Đang suy luận", and a tap opens it (and keeps it open).
        val previous = prior?.takeIf { it.key == row.key }
        val firstPaint = previous == null
        val justFinished = previous != null && previous.inProgress && !row.inProgress
        val open = expanded.contains(row.key)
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
        val badge = ChatUi.iconBadge(
            context,
            R.drawable.ic_chat_thinking,
            tint,
            ChatUi.withAlpha(tint, if (row.inProgress) 0x2A else 0x18),
        )
        header.addView(badge)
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
        titleCol.addView(headline)
        titleCol.addView(
            ChatUi.label(
                context,
                if (row.inProgress) "Đang phân tích bước tiếp theo" else "Nhấn để xem chi tiết",
                ChatUi.onSurfaceVariant(context),
            ).apply { setPadding(0, dp(context, 2), 0, 0) },
        )
        header.addView(titleCol)
        if (row.inProgress) {
            header.addView(
                LivePulseView(context).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(context, 14), dp(context, 14)).apply {
                        marginEnd = dp(context, 4)
                    }
                },
            )
        }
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
        val binding = ReasoningBinding(
            key = row.key,
            inProgress = row.inProgress,
            open = open,
            textView = null,
            text = row.text,
        )
        if (open) {
            val body = ChatUi.markdown(context, row.text, 13f, ChatUi.onSurfaceVariant(context)).apply {
                setPadding(0, dp(context, 8), 0, 0)
                setOnLongClickListener {
                    ChatUi.copy(context, "OpenCode", binding.text)
                    listener.onCopied("Đã sao chép suy luận.")
                    true
                }
            }
            binding.textView = body
            content.addView(body)
        } else {
            val preview = reasoningPreview(row.text)
            val line = ChatUi.text(context, preview, 12f, ChatUi.outline(context)).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, dp(context, 6), 0, 0)
            }
            binding.textView = line
            content.addView(line)
        }
        card.addView(content)
        root.addView(card)
        root.setTag(binding)
        when {
            firstPaint && row.inProgress -> {
                ChatMotion.enter(card, distanceDp = 5f, durationMs = 200L, fromScale = 0.99f)
                ChatMotion.pop(badge, fromScale = 0.88f, durationMs = 240L)
            }

            justFinished -> ChatMotion.pop(badge, fromScale = 0.92f, durationMs = 220L)
        }
    }

    private fun updateReasoning(binding: ReasoningBinding, row: ChatRow.Reasoning) {
        if (row.text == binding.text) return
        binding.text = row.text
        val view = binding.textView ?: return
        if (binding.open) {
            view.text = ChatMarkdown.toSpanned(
                context,
                row.text,
                ChatUi.onSurfaceVariant(context),
            )
        } else {
            val preview = reasoningPreview(row.text)
            if (view.text?.toString() != preview) view.text = preview
        }
    }

    private fun reasoningPreview(text: String): String =
        text.lineSequence().firstOrNull().orEmpty().take(120)

    // ------------------------------------------------------------------ tool

    private fun bindTool(root: LinearLayout, row: ChatRow.Tool) {
        // Questions and subagents keep their own rich card: both carry controls a compact row
        // cannot hold. Every other call is a one-line tool row.
        if (!ChatToolRows.groupable(row.call)) {
            bindToolCard(root, row)
        } else {
            bindInlineTool(root, row)
        }
    }

    /**
     * One tool in a run of tools: a glyph, the Vietnamese verb, the target (path, pattern or
     * command) and the call's status. The body opens under it with the diff or output.
     */
    private fun bindInlineTool(root: LinearLayout, row: ChatRow.Tool) {
        val call = row.call
        val group = toolGroups[row.key]
        val first = group == null || row.key == group.key
        val last = group == null || rows[group.start + group.size - 1].key == row.key
        val collapsed = group != null && group.key in collapsedToolGroups

        root.setPadding(0, 0, 0, 0)
        root.background = groupBackground(
            top = first,
            bottom = last || collapsed,
            fill = if (call.failed) {
                ChatUi.withAlpha(ChatUi.error(context), 0x0C)
            } else {
                ChatUi.surfaceContainerLow(context)
            },
        )
        (root.layoutParams as? RecyclerView.LayoutParams)?.let { params ->
            params.topMargin = if (first) dp(context, 5) else 0
            params.bottomMargin = if (last || collapsed) dp(context, 5) else 0
            params.marginStart = dp(context, 4)
            params.marginEnd = dp(context, 4)
        }

        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            if (last) setPadding(0, 0, 0, dp(context, 2))
        }
        val grouped = group?.takeIf { first && it.size > 1 }
        if (grouped != null) {
            content.addView(toolGroupHeader(grouped, collapsed))
        }
        // Collapsing the group leaves only its header: every tool row, including this first one,
        // is told by the group summary rather than repeated underneath it.
        if (grouped == null || !collapsed) {
            if (grouped != null) content.addView(rowDivider())
            content.addView(toolRowHeader(row, call))
            // Only the reader opens a body. Opening while a call ran and closing it the moment the
            // call settled was what made the transcript jump; the header already carries the
            // running/failed state. A row the reader opens stays open after the call settles.
            if (expanded.contains(row.key)) {
                content.addView(toolRowBody(call, row.key))
            }
        }
        root.addView(content)
    }

    /**
     * The group's own line: "Đã dùng 5 công cụ" over what they were ("Đọc 3 · Sửa 2"), so the
     * transcript says which tools ran even when the group is collapsed.
     */
    private fun toolGroupHeader(group: ToolGroup, collapsed: Boolean): View {
        val content = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(context, 12), dp(context, 10), dp(context, 8), dp(context, 8))
            isClickable = true
            isFocusable = true
            background = borderlessBackground()
            setOnClickListener { toggleToolGroup(group.key) }
        }
        val tint = when {
            group.failed > 0 -> ChatUi.error(context)
            group.running -> ChatUi.primary(context)
            else -> ChatUi.onSurfaceVariant(context)
        }
        content.addView(
            ChatUi.text(
                context,
                if (group.running) "Đang dùng ${group.calls} công cụ" else "Đã dùng ${group.calls} công cụ",
                12.5f,
                tint,
            ).apply { setTypeface(typeface, Typeface.BOLD) },
        )
        content.addView(
            ChatUi.text(context, group.summary, 12f, ChatUi.onSurfaceVariant(context)).apply {
                setPadding(dp(context, 8), 0, 0, 0)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        if (group.failed > 0) {
            content.addView(
                ChatUi.text(context, "· ${group.failed} lỗi", 12f, ChatUi.error(context)).apply {
                    setPadding(dp(context, 4), 0, 0, 0)
                },
            )
        }
        content.addView(
            ChatUi.label(context, if (collapsed) "▸" else "▾", ChatUi.outline(context)).apply {
                setPadding(dp(context, 8), 0, dp(context, 4), 0)
            },
        )
        return content
    }

    private fun toolRowHeader(row: ChatRow.Tool, call: ToolCallData): View {
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(context, 12), dp(context, 8), dp(context, 10), dp(context, 8))
        }
        val tint = when {
            call.failed -> ChatUi.error(context)
            call.running -> ChatUi.primary(context)
            else -> ChatUi.onSurfaceVariant(context)
        }
        header.addView(
            ImageView(context).apply {
                setImageResource(toolIcon(call))
                setColorFilter(tint)
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                layoutParams = LinearLayout.LayoutParams(dp(context, 16), dp(context, 16)).apply {
                    marginEnd = dp(context, 10)
                }
            },
        )

        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val titleLine = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleColor = if (call.failed) ChatUi.error(context) else ChatUi.onSurface(context)
        titleLine.addView(
            ChatUi.text(context, toolTitle(call), 13.5f, titleColor).apply {
                setTypeface(typeface, Typeface.BOLD)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            },
        )
        if (call.repeatCount > 1) {
            titleLine.addView(
                ChatUi.text(context, "×${call.repeatCount}", 11f, ChatUi.outline(context)).apply {
                    setPadding(dp(context, 5), 0, 0, 0)
                },
            )
        }
        when {
            call.failed -> titleLine.addView(
                ChatUi.text(context, "· lỗi", 11f, ChatUi.error(context)).apply {
                    setPadding(dp(context, 5), 0, 0, 0)
                },
            )
            call.running -> titleLine.addView(
                ChatUi.text(context, "· đang chạy", 11f, ChatUi.primary(context)).apply {
                    setPadding(dp(context, 5), 0, 0, 0)
                },
            )
        }
        column.addView(titleLine)

        val detail = toolDetail(call)
        if (detail.isNotEmpty()) {
            column.addView(
                ChatUi.text(
                    context,
                    detail,
                    12f,
                    if (call.failed) ChatUi.error(context) else ChatUi.onSurfaceVariant(context),
                    mono = toolKind(call) == ToolKind.SHELL,
                ).apply {
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.MIDDLE
                    setPadding(0, dp(context, 1), 0, 0)
                },
            )
        }
        header.addView(column)

        if (call.running) {
            header.addView(
                LivePulseView(context).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(context, 14), dp(context, 14)).apply {
                        marginStart = dp(context, 2)
                    }
                },
            )
        }

        val hasBody = toolHasBody(call)
        if (hasBody) {
            header.addView(
                ChatUi.label(
                    context,
                    if (expanded.contains(row.key)) "▾" else "▸",
                    ChatUi.outline(context),
                ).apply {
                    setPadding(dp(context, 8), 0, 0, 0)
                },
            )
            header.isClickable = true
            header.isFocusable = true
            header.background = borderlessBackground()
            header.setOnClickListener { toggleExpanded(row.key) }
        }
        return header
    }

    /** A rule between the group header and its first tool, and between stacked tools. */
    private fun rowDivider(): View = View(context).apply {
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            dp(context, 1),
        ).apply { marginStart = dp(context, 12); marginEnd = dp(context, 12) }
        setBackgroundColor(ChatUi.withAlpha(ChatUi.outline(context), 0x1A))
    }

    private fun toolRowBody(call: ToolCallData, key: String): View {
        val body = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(context, 38), 0, dp(context, 12), dp(context, 10))
        }
        val status = toolStatusLine(call)
        if (status.isNotEmpty()) {
            body.addView(
                ChatUi.label(
                    context,
                    status,
                    if (call.failed) ChatUi.error(context) else ChatUi.onSurfaceVariant(context),
                ).apply { setPadding(0, 0, 0, dp(context, 4)) },
            )
        }

        if (call.patches.isNotEmpty()) {
            call.patches.forEach { patch ->
                val stats = ChatUi.diffStats(patch.patch)
                val label = if (stats.isEmpty()) patch.file else "${patch.file}  $stats"
                if (label.isNotBlank()) {
                    body.addView(
                        ChatUi.label(context, label, ChatUi.primary(context)).apply {
                            setPadding(0, dp(context, 6), 0, dp(context, 2))
                            setOnClickListener { listener.onOpenPath(patch.file) }
                        },
                    )
                }
                if (patch.patch.isNotBlank()) {
                    body.addView(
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
                body.addView(line)
            }
        }

        if (call.error != null && call.error.isNotBlank()) {
            val message = call.errorType?.takeIf { it.isNotBlank() }?.let { "$it: ${call.error}" }
                ?: call.error
            body.addView(
                ChatUi.text(context, message, 13f, ChatUi.error(context)).apply {
                    setTextIsSelectable(true)
                    setPadding(0, dp(context, 6), 0, 0)
                },
            )
        }

        val code = ChatTools.codeOf(call)
        if (code != null) {
            body.addView(
                ChatUi.code(context, code).apply {
                    setPadding(dp(context, 8), dp(context, 6), dp(context, 8), dp(context, 6))
                },
            )
        }

        val written = writeContent(call)
        if (written != null) {
            body.addView(
                ChatUi.code(context, written).apply {
                    setPadding(dp(context, 8), dp(context, 6), dp(context, 8), dp(context, 6))
                },
            )
        }

        if (call.output.isNotBlank()) {
            body.addView(toolOutputBlock(call, key))
        }

        // Raw JSON is a last resort. A read's arguments are already the row's detail; painting
        // them again as `{ "path": … }` is the noise this redesign removes.
        val kind = toolKind(call)
        if (call.output.isBlank() && call.patches.isEmpty() && call.todos.isEmpty() &&
            code == null && written == null && call.inputJson.isNotBlank() &&
            (kind == ToolKind.OTHER || kind == ToolKind.DIAGNOSTIC)
        ) {
            body.addView(
                ChatUi.code(context, call.inputJson).apply {
                    setPadding(dp(context, 8), dp(context, 6), dp(context, 8), dp(context, 6))
                },
            )
        }

        if (call.running && !toolHasBody(call)) {
            body.addView(typingIndicator(toolRunningLabel(call)).apply {
                setPadding(0, dp(context, 4), 0, 0)
            })
        }
        return body
    }

    /**
     * The command's output, folded to one screenful until the reader asks for all of it.
     *
     * A shell capture shows its tail — the result the command was run for — while the head of any
     * other tool's output is shown. Either slice has the same bounded height, which is what keeps
     * a streaming capture from resizing the chat while the reader is looking at it.
     */
    private fun toolOutputBlock(call: ToolCallData, key: String): View {
        val showAll = key in expandedOutput
        val folded = ChatToolOutput.fold(
            call.output,
            showAll = showAll,
            preferTail = toolKind(call) == ToolKind.SHELL,
        )
        val block = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        block.addView(
            ChatUi.code(context, folded.text).apply {
                setPadding(dp(context, 8), dp(context, 6), dp(context, 8), dp(context, 6))
            },
        )
        if (folded.totalLines > ChatToolOutput.FOLD_LINES) {
            block.addView(
                ChatUi.text(
                    context,
                    if (showAll) "Thu gọn" else "Hiện tất cả ${folded.totalLines} dòng",
                    12f,
                    ChatUi.primary(context),
                ).apply {
                    setTypeface(typeface, Typeface.BOLD)
                    setPadding(dp(context, 8), dp(context, 6), dp(context, 8), dp(context, 2))
                    isClickable = true
                    isFocusable = true
                    background = borderlessBackground()
                    setOnClickListener { toggleOutput(key) }
                },
            )
        }
        return block
    }

    private fun toolStatusLine(call: ToolCallData): String {
        val bits = ArrayList<String>()
        when {
            call.running -> {
                bits += toolRunningLabel(call).removeSuffix("…")
                if (call.startedAt > 0L) {
                    OpenCodeApi.elapsed(call.startedAt).takeIf { it.isNotEmpty() }?.let(bits::add)
                }
            }
            call.failed -> bits += "Thất bại"
            else -> {
                bits += toolDoneLabel(call)
                val duration = OpenCodeApi.duration(call.startedAt, call.completedAt)
                if (duration.isNotEmpty()) bits += duration
                OpenCodeApi.relativeAge(call.startedAt).takeIf { it.isNotEmpty() }?.let(bits::add)
            }
        }
        return bits.joinToString(" · ")
    }

    private fun toolHasBody(call: ToolCallData): Boolean =
        call.output.isNotBlank() ||
            call.error?.isNotBlank() == true ||
            call.patches.isNotEmpty() ||
            call.todos.isNotEmpty() ||
            ChatTools.codeOf(call) != null ||
            writeContent(call) != null ||
            (call.inputJson.isNotBlank() &&
                (toolKind(call) == ToolKind.OTHER || toolKind(call) == ToolKind.DIAGNOSTIC))

    private fun writeContent(call: ToolCallData): String? {
        if (toolKind(call) != ToolKind.WRITE) return null
        val text = call.inputJson.trim()
        if (text.isEmpty()) return null
        return runCatching { JSONObject(text).optString("content", "") }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
    }

    private fun groupBackground(top: Boolean, bottom: Boolean, fill: Int): GradientDrawable {
        val radius = dp(context, 16).toFloat()
        val topRadius = if (top) radius else 0f
        val bottomRadius = if (bottom) radius else 0f
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadii = floatArrayOf(
                topRadius, topRadius,
                topRadius, topRadius,
                bottomRadius, bottomRadius,
                bottomRadius, bottomRadius,
            )
            setColor(fill)
            setStroke(dp(context, 1), ChatUi.withAlpha(ChatUi.outline(context), 0x1E))
        }
    }

    private fun bindToolCard(root: LinearLayout, row: ChatRow.Tool) {
        root.setPadding(dp(context, 4), dp(context, 4), dp(context, 4), dp(context, 4))
        val call = row.call
        // As with an inline row: the card opens on a tap and stays open. Running a task used to
        // expand the card and collapse it on completion, moving every row below it.
        val open = expanded.contains(row.key)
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
        header.addView(badge)

        val titleCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(
            ChatUi.text(context, toolTitle(call), 14f, ChatUi.onSurface(context)).apply {
                setTypeface(typeface, Typeface.BOLD)
            },
        )
        val subtitle = toolSubtitle(call)
        titleCol.addView(
            ChatUi.text(context, subtitle, 12f, ChatUi.onSurfaceVariant(context)).apply {
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, dp(context, 2), 0, 0)
            },
        )
        header.addView(titleCol)
        if (call.running) {
            header.addView(
                LivePulseView(context).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(context, 14), dp(context, 14)).apply {
                        marginStart = dp(context, 2)
                    }
                },
            )
        }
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
                statusBits += toolRunningLabel(call).removeSuffix("…")
                if (call.startedAt > 0L) {
                    OpenCodeApi.elapsed(call.startedAt).takeIf { it.isNotEmpty() }?.let(statusBits::add)
                }
            }
            call.failed -> statusBits += "Thất bại"
            else -> {
                statusBits += toolDoneLabel(call)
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

        val detail = toolDetail(call)
        if (detail.isNotEmpty() && detail != toolSubtitle(call)) {
            content.addView(
                ChatUi.text(context, detail, 12f, ChatUi.onSurfaceVariant(context)).apply {
                    setPadding(0, dp(context, 6), 0, 0)
                    maxLines = 3
                    ellipsize = TextUtils.TruncateAt.END
                },
            )
        }

        // A task/subagent call names the child session it spawned. The child transcript opens
        // in place, and the header back button returns to this parent.
        val childSession = call.sessionID?.takeIf {
            ChatTools.kindOf(call.name) == ToolKind.TASK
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
                content.addView(toolOutputBlock(call, row.key))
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
        if (call.isQuestion) return R.drawable.ic_chat_question
        if (isPackageInstall(call)) return R.drawable.ic_download
        return when (toolKind(call)) {
            ToolKind.SHELL -> R.drawable.ic_terminal
            ToolKind.CODE -> R.drawable.ic_code
            ToolKind.READ -> R.drawable.ic_file
            ToolKind.GLOB -> R.drawable.ic_folder_open
            ToolKind.SEARCH -> R.drawable.ic_search
            ToolKind.EDIT -> R.drawable.ic_edit
            ToolKind.WRITE -> R.drawable.ic_save
            ToolKind.WEB_SEARCH -> R.drawable.ic_public
            ToolKind.WEB -> R.drawable.ic_chat_link
            ToolKind.TODO -> R.drawable.ic_check_circle
            ToolKind.TASK -> R.drawable.ic_chat_bolt
            ToolKind.QUESTION -> R.drawable.ic_chat_question
            ToolKind.SKILL -> R.drawable.ic_person
            ToolKind.DIAGNOSTIC -> R.drawable.ic_info
            ToolKind.OTHER -> R.drawable.ic_chat_bolt
        }
    }

    private fun toolSubtitle(call: ToolCallData): String {
        val subject = toolSubject(call)
        return when {
            call.running -> when {
                subject.isNotEmpty() -> subject
                else -> toolRunningLabel(call)
            }
            call.failed -> when {
                subject.isNotEmpty() -> "Lỗi · $subject"
                else -> "Có lỗi xảy ra"
            }
            subject.isNotEmpty() -> subject
            else -> toolDoneLabel(call)
        }
    }

    private fun toolTitle(call: ToolCallData): String {
        if (isPackageInstall(call)) return "Cài đặt package"
        return ChatTools.title(toolKind(call), call.displayName)
    }

    private fun toolRunningLabel(call: ToolCallData): String {
        if (isPackageInstall(call)) return "Đang cài đặt package…"
        return when (toolKind(call)) {
            ToolKind.SHELL -> "Đang chạy lệnh…"
            ToolKind.CODE -> "Đang chạy mã…"
            ToolKind.READ -> "Đang đọc tệp…"
            ToolKind.SEARCH -> "Đang tìm trong mã…"
            ToolKind.GLOB -> "Đang tìm tệp…"
            ToolKind.EDIT -> "Đang sửa tệp…"
            ToolKind.WRITE -> "Đang ghi tệp…"
            ToolKind.WEB_SEARCH -> "Đang tìm kiếm web…"
            ToolKind.WEB -> "Đang lấy dữ liệu web…"
            ToolKind.TODO -> "Đang cập nhật việc cần làm…"
            ToolKind.TASK -> "Đang chạy tác vụ con…"
            ToolKind.QUESTION -> "Đang chờ câu trả lời…"
            ToolKind.SKILL -> "Đang dùng kỹ năng…"
            ToolKind.DIAGNOSTIC -> "Đang chẩn đoán…"
            ToolKind.OTHER -> "Đang xử lý…"
        }
    }

    private fun toolDoneLabel(call: ToolCallData): String {
        if (isPackageInstall(call)) return "Đã cài đặt xong"
        return when (toolKind(call)) {
            ToolKind.SHELL -> "Đã chạy xong"
            ToolKind.CODE -> "Đã chạy mã xong"
            ToolKind.READ -> "Đã đọc xong"
            ToolKind.SEARCH -> "Đã tìm xong"
            ToolKind.GLOB -> "Đã tìm tệp xong"
            ToolKind.EDIT -> "Đã sửa xong"
            ToolKind.WRITE -> "Đã ghi xong"
            ToolKind.WEB_SEARCH -> "Đã tìm kiếm web xong"
            ToolKind.WEB -> "Đã lấy dữ liệu xong"
            ToolKind.TODO -> "Đã cập nhật"
            ToolKind.TASK -> "Tác vụ con hoàn tất"
            ToolKind.QUESTION -> "Đã trả lời"
            ToolKind.SKILL -> "Đã dùng kỹ năng"
            ToolKind.DIAGNOSTIC -> "Đã chẩn đoán"
            ToolKind.OTHER -> "Hoàn tất"
        }
    }

    private fun toolName(call: ToolCallData): String =
        ChatTools.bareName(call.name).lowercase(Locale.ROOT)

    private fun toolKind(call: ToolCallData): ToolKind = ChatTools.kindOf(call.name)

    private fun commandText(call: ToolCallData): String {
        val fromSubtitle = call.subtitle.trim()
        if (toolKind(call) == ToolKind.SHELL && fromSubtitle.isNotEmpty()) return fromSubtitle
        // try to extract command from input json quickly
        val m = Regex("\"command\"\\s*:\\s*\"((?:\\\\.|[^\"])*)\"").find(call.inputJson)
        return m?.groupValues?.getOrNull(1)?.replace("\\n", " ")?.replace("\\\"", "\"")?.trim().orEmpty()
    }

    private fun isPackageInstall(call: ToolCallData, cmd: String = commandText(call)): Boolean {
        val hay = (toolName(call) + " " + cmd + " " + call.subtitle).lowercase(Locale.ROOT)
        val managers = listOf(
            "npm ", "pnpm ", "yarn ", "bun ",
            "pip ", "pip3 ", "python -m pip", "python3 -m pip", "uv pip ", "uv add ",
            "apt ", "apt-get ", "pkg ", "brew ",
            "cargo add", "cargo install", "go get", "go install",
            "gem install", "composer require", "composer install", "dotnet add",
        )
        val actions = listOf("install", "add", "upgrade", "update", "uninstall", "remove", "require", "i ")
        val hasManager = managers.any { hay.contains(it) }
        val hasAction = actions.any { hay.contains(it) }
        return (hasManager && hasAction) ||
            hay.contains("npm i ") || hay.contains("pip install") || hay.contains("uv add") || hay.contains("uv pip install")
    }

    private fun toolSubject(call: ToolCallData): String {
        val subject = call.subject?.trim().orEmpty()
        val cmd = commandText(call)
        if (isPackageInstall(call, cmd)) {
            val pkg = extractPackageName(cmd)
            if (pkg.isNotEmpty()) return pkg
        }
        if (subject.isNotEmpty()) return subject
        if (cmd.isNotEmpty()) return cmd.lineSequence().firstOrNull().orEmpty().take(140)
        return ""
    }

    private fun toolDetail(call: ToolCallData): String {
        val cmd = commandText(call)
        val subject = call.subject?.trim().orEmpty()
        val path = firstJsonString(call.inputJson, "path", "filePath", "file_path", "file")
        val url = firstJsonString(call.inputJson, "url", "link")
        if (isPackageInstall(call)) {
            val pkg = extractPackageName(cmd)
            val manager = detectPackageManager(cmd)
            val target = when {
                pkg.isNotEmpty() && manager.isNotEmpty() -> "$manager · $pkg"
                pkg.isNotEmpty() -> pkg
                else -> ""
            }
            return listOf(target, cmd.takeIf { it.isNotBlank() && it != target })
                .filterNotNull()
                .filter { it.isNotBlank() }
                .joinToString("\n")
        }
        return when (toolKind(call)) {
            ToolKind.SHELL -> cmd.ifEmpty { subject }
            ToolKind.CODE -> {
                val code = ChatTools.codeOf(call).orEmpty()
                val tools = ChatTools.calledTools(code)
                val lookup = ChatTools.catalogSearch(code)
                when {
                    tools.isNotEmpty() -> "Gọi: " + tools.joinToString(", ")
                    lookup != null -> "Tìm: $lookup"
                    call.innerCalls.isNotEmpty() ->
                        call.innerCalls.map { ChatTools.title(ChatTools.kindOf(it.name), it.displayName) }
                            .distinct()
                            .joinToString(", ")
                    else -> "Script Code Mode"
                }
            }
            ToolKind.READ -> path ?: subject
            ToolKind.SEARCH, ToolKind.GLOB -> {
                val pattern = firstJsonString(call.inputJson, "pattern", "query", "q", "glob")
                val where = firstJsonString(call.inputJson, "path", "directory", "file")
                listOfNotNull(pattern, where).joinToString(" · ").ifEmpty { path ?: subject }
            }
            ToolKind.EDIT, ToolKind.WRITE -> {
                val stats = call.patches
                    .map { ChatUi.diffStats(it.patch) }
                    .filter { it.isNotEmpty() }
                    .distinct()
                    .joinToString(" ")
                val file = path ?: call.patches.firstOrNull()?.file ?: subject
                listOf(file, stats).filter { it.isNotBlank() }.joinToString("  ")
            }
            ToolKind.WEB_SEARCH ->
                firstJsonString(call.inputJson, "query", "q", "pattern")?.let { "Truy vấn: $it" } ?: subject
            ToolKind.WEB -> url ?: subject
            ToolKind.TODO -> if (call.todos.isNotEmpty()) {
                "${call.todos.count { it.done }}/${call.todos.size} mục"
            } else {
                subject
            }
            ToolKind.QUESTION -> subject
            else -> subject
        }.trim()
    }

    private fun firstJsonString(json: String, vararg keys: String): String? {
        if (json.isBlank()) return null
        for (key in keys) {
            val m = Regex("\"${Regex.escape(key)}\"\\s*:\\s*\"((?:\\\\.|[^\"])*)\"").find(json) ?: continue
            val value = m.groupValues.getOrNull(1)
                ?.replace("\\n", " ")
                ?.replace("\\\"", "\"")
                ?.trim()
            if (!value.isNullOrEmpty()) return value
        }
        return null
    }

    private fun detectPackageManager(cmd: String): String {
        val low = cmd.lowercase(Locale.ROOT)
        return when {
            low.contains("pnpm ") -> "pnpm"
            low.contains("yarn ") -> "yarn"
            low.contains("bun ") -> "bun"
            low.contains("npm ") -> "npm"
            low.contains("pip3 ") || low.contains("pip ") || low.contains("python -m pip") || low.contains("uv pip") -> "pip"
            low.contains("uv add") -> "uv"
            low.contains("apt-get ") -> "apt-get"
            low.contains("apt ") -> "apt"
            low.contains("pkg ") -> "pkg"
            low.contains("brew ") -> "brew"
            low.contains("cargo ") -> "cargo"
            low.contains("go get") -> "go"
            low.contains("gem ") -> "gem"
            low.contains("composer ") -> "composer"
            else -> ""
        }
    }

    private fun extractPackageName(cmd: String): String {
        if (cmd.isBlank()) return ""
        val cleaned = cmd.replace("\\", " ").trim()
        val tokens = cleaned.split(Regex("\\s+")).filter { it.isNotBlank() }
        if (tokens.isEmpty()) return ""
        val skip = setOf("npm", "pnpm", "yarn", "bun", "pip", "pip3", "python", "python3", "-m", "uv", "apt", "apt-get", "pkg", "brew", "cargo", "go", "gem", "composer", "run", "exec", "sudo", "env")
        val action = setOf("install", "add", "i", "upgrade", "update", "remove", "uninstall", "get")
        val flagsWithValue = setOf("-g", "--global", "--save-dev", "-D", "--dev", "--save", "-S", "--registry", "-t", "--target", "--python")
        val pkgs = ArrayList<String>()
        var i = 0
        var seenAction = false
        while (i < tokens.size) {
            val t = tokens[i]
            val low = t.lowercase(Locale.ROOT)
            if (low in skip) { i++; continue }
            if (low in action) { seenAction = true; i++; continue }
            if (!seenAction) { i++; continue }
            if (t.startsWith("-")) {
                if (low in flagsWithValue && i + 1 < tokens.size && !tokens[i + 1].startsWith("-")) i += 2 else i += 1
                continue
            }
            if (t.contains("://") || t.contains("=") || t.endsWith(".txt") || t.endsWith(".lock")) { i++; continue }
            pkgs += t
            if (pkgs.size >= 3) break
            i++
        }
        return pkgs.joinToString(", ")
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
        val bodyColor = if (row.isError) tint else ChatUi.onSurface(context)
        titleCol.addView(
            if (row.isError) {
                // Error text is often a stack trace: keep it plain so partial selection still works.
                ChatUi.text(context, row.text, 13f, bodyColor).apply {
                    setTextIsSelectable(true)
                    setPadding(0, dp(context, 4), 0, 0)
                }
            } else {
                ChatUi.markdown(context, row.text, 13f, bodyColor).apply {
                    setPadding(0, dp(context, 4), 0, 0)
                    setOnLongClickListener {
                        ChatUi.copy(context, "OpenCode", row.text)
                        listener.onCopied("Đã sao chép thông báo.")
                        true
                    }
                }
            },
        )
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
        val fieldKey = inlineKey(request.id, field.key)
        if (multi) {
            val saved = inlineChecks.getOrPut(fieldKey) { HashSet() }
            field.options.forEach { option ->
                val check = CheckBox(context).apply {
                    text = option.label
                    tag = option.value
                    setPadding(0, dp(context, 2), 0, dp(context, 2))
                    isChecked = option.value in saved
                }
                check.setOnCheckedChangeListener { _, checked ->
                    if (checked) saved.add(option.value) else saved.remove(option.value)
                }
                checks += option.value to check
                content.addView(check)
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
                    minHeight = dp(context, 44)
                    minimumHeight = dp(context, 44)
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { topMargin = dp(context, 6) }
                    setOnClickListener {
                        val answer = JSONObject().put(field.key, option.value)
                        listener.onFormAnswer(request, answer)
                    }
                }
                choices.addView(button)
                if (!option.description.isNullOrBlank()) {
                    choices.addView(
                        ChatUi.text(context, option.description.orEmpty(), 11f, ChatUi.onSurfaceVariant(context))
                            .apply {
                                setPadding(dp(context, 12), dp(context, 2), dp(context, 12), dp(context, 4))
                            },
                    )
                }
            }
            content.addView(choices)
        }
        val custom = if (field.custom) {
            EditText(context).apply {
                hint = "Khác…"
                setSingleLine()
                setText(inlineDrafts[fieldKey].orEmpty())
                addTextChangedListener(object : TextWatcher {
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
                    ) = Unit

                    override fun afterTextChanged(text: Editable?) {
                        inlineDrafts[fieldKey] = text?.toString().orEmpty()
                    }
                })
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(context, 6) }
            }.also { content.addView(it) }
        } else {
            null
        }
        val actions = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, dp(context, 6), 0, 0)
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
        private const val TYPE_LIVE = 7

        /** Payload of a row that was rebound only because its header was tapped. */
        private const val PAYLOAD_TOGGLE = 1

        /** Payload of a row whose long output was folded or unfolded. */
        private const val PAYLOAD_OUTPUT = 2
        private const val TOGGLE_DURATION = 220L
        private const val CHEVRON_DURATION = 180L

        /** Roughly the blank line the single-TextView renderer put between paragraphs. */
        private const val ASSISTANT_BLOCK_GAP_DP = 20
    }
}
