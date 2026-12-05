package com.opencode.android

import android.content.Context
import android.graphics.Paint
import android.text.TextUtils
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.color.MaterialColors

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
        fun onDismissForm(request: FormRequest)
        fun onLoadEarlier()
        fun onOpenPath(path: String)
    }

    class RowHolder(val root: LinearLayout) : RecyclerView.ViewHolder(root)

    private var rows: List<ChatRow> = emptyList()
    private val expanded = HashSet<String>()

    fun submit(newRows: List<ChatRow>) {
        rows = newRows
        notifyDataSetChanged()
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
        content.addView(
            ChatUi.text(context, row.text, 15f, ChatUi.onSurface(context)).apply {
                setTextIsSelectable(true)
                setPadding(0, dp(context, 4), 0, 0)
            },
        )
        if (row.attachments.isNotEmpty()) {
            content.addView(
                ChatUi.label(
                    context,
                    "Đính kèm: ${row.attachments.joinToString(", ")}",
                    ChatUi.onSurfaceVariant(context),
                ).apply { setPadding(0, dp(context, 6), 0, 0) },
            )
        }
        card.addView(content)
        root.addView(card)
    }

    // ------------------------------------------------------------------ assistant

    private fun bindAssistant(root: LinearLayout, row: ChatRow.Assistant) {
        root.setPadding(dp(context, 4), dp(context, 8), dp(context, 4), dp(context, 4))
        val body = ChatUi.markdown(context, row.text)
        if (row.inProgress) {
            body.append(" ▍")
        }
        root.addView(body)
        val age = OpenCodeApi.relativeAge(row.time)
        if (age.isNotEmpty()) {
            root.addView(
                ChatUi.label(context, age, ChatUi.outline(context)).apply {
                    setPadding(0, dp(context, 4), 0, dp(context, 2))
                },
            )
        }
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
            setPadding(dp(context, 12), dp(context, 8), dp(context, 12), dp(context, 10))
        }
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(ChatUi.label(context, if (row.inProgress) "Đang suy luận" else "Suy luận"))
        header.addView(ChatUi.weightSpacer(context))
        header.addView(ChatUi.label(context, if (open) "▾" else "▸", ChatUi.outline(context)))
        header.setOnClickListener {
            if (expanded.contains(row.key)) expanded.remove(row.key) else expanded.add(row.key)
            // The expansion state is global to the adapter, so repaint the whole list: a stale
            // holder position must never repaint an unrelated row.
            notifyDataSetChanged()
        }
        content.addView(header)
        if (open) {
            content.addView(
                ChatUi.text(context, row.text, 13f, ChatUi.onSurfaceVariant(context)).apply {
                    setTextIsSelectable(true)
                    setPadding(0, dp(context, 6), 0, 0)
                },
            )
        } else {
            val preview = row.text.lineSequence().firstOrNull().orEmpty().take(120)
            content.addView(
                ChatUi.text(context, preview, 12f, ChatUi.outline(context)).apply {
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(0, dp(context, 4), 0, 0)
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
            card.setStrokeWidth(dp(context, 1))
            card.setStrokeColor(ChatUi.error(context))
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
            ChatUi.text(context, "●", 10f, statusColor(call)).apply {
                setPadding(0, 0, dp(context, 8), 0)
            },
        )
        header.addView(ChatUi.text(context, call.displayName, 14f, ChatUi.onSurface(context)))
        if (call.subject != null && call.subject.isNotBlank()) {
            header.addView(ChatUi.weightSpacer(context))
            header.addView(
                ChatUi.label(context, call.subject, ChatUi.outline(context)).apply {
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(dp(context, 8), 0, 0, 0)
                },
            )
        }
        header.addView(
            ChatUi.label(context, if (open) "▾" else "▸", ChatUi.outline(context)).apply {
                setPadding(dp(context, 8), 0, 0, 0)
            },
        )
        header.setOnClickListener {
            if (expanded.contains(row.key)) expanded.remove(row.key) else expanded.add(row.key)
            notifyDataSetChanged()
        }
        content.addView(header)

        val statusText = when {
            call.running -> "Đang chạy…"
            call.failed -> "Thất bại"
            else -> ""
        }
        if (statusText.isNotEmpty() || call.startedAt > 0L) {
            val line = listOf(
                statusText.takeIf { it.isNotEmpty() },
                OpenCodeApi.relativeAge(call.startedAt).takeIf { it.isNotEmpty() },
            ).filterNotNull().joinToString(" · ")
            if (line.isNotEmpty()) {
                content.addView(
                    ChatUi.label(context, line, statusColor(call)).apply {
                        setPadding(0, dp(context, 2), 0, 0)
                    },
                )
            }
        }

        if (open) {
            if (call.patches.isNotEmpty()) {
                call.patches.forEach { patch ->
                    if (patch.file.isNotBlank()) {
                        content.addView(
                            ChatUi.label(context, patch.file, ChatUi.primary(context)).apply {
                                setPadding(0, dp(context, 8), 0, dp(context, 2))
                                setOnClickListener { listener.onOpenPath(patch.file) }
                            },
                        )
                    }
                    if (patch.patch.isNotBlank()) {
                        content.addView(
                            ChatUi.code(context, patch.patch).apply {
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
                content.addView(
                    ChatUi.text(context, call.error, 13f, ChatUi.error(context)).apply {
                        setTextIsSelectable(true)
                        setPadding(0, dp(context, 8), 0, 0)
                    },
                )
            }
            if (call.output.isNotBlank()) {
                content.addView(
                    ChatUi.code(context, call.output).apply {
                        setPadding(dp(context, 8), dp(context, 6), dp(context, 8), dp(context, 6))
                    },
                )
            }
            if (call.output.isBlank() && call.patches.isEmpty() && call.todos.isEmpty() &&
                call.inputJson.isNotBlank()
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

    // ------------------------------------------------------------------ notes

    private fun bindNote(root: LinearLayout, row: ChatRow.Note) {
        root.setPadding(dp(context, 4), dp(context, 4), dp(context, 4), dp(context, 4))
        if (row.title == null) {
            root.addView(
                ChatUi.text(context, row.text, 12f, ChatUi.outline(context)).apply {
                    gravity = Gravity.CENTER
                    setPadding(dp(context, 8), dp(context, 6), dp(context, 8), dp(context, 6))
                },
            )
            return
        }
        val card = ChatUi.card(context)
        if (row.isError) {
            card.setCardBackgroundColor(
                MaterialColors.getColor(
                    context,
                    com.google.android.material.R.attr.colorErrorContainer,
                    ChatUi.surfaceContainerLow(context),
                ),
            )
        }
        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(context, 12), dp(context, 10), dp(context, 12), dp(context, 10))
        }
        content.addView(
            ChatUi.label(
                context,
                row.title.orEmpty(),
                if (row.isError) {
                    MaterialColors.getColor(
                        context,
                        com.google.android.material.R.attr.colorOnErrorContainer,
                        ChatUi.error(context),
                    )
                } else {
                    ChatUi.primary(context)
                },
            ),
        )
        content.addView(
            ChatUi.text(
                context,
                row.text,
                13f,
                if (row.isError) {
                    MaterialColors.getColor(
                        context,
                        com.google.android.material.R.attr.colorOnErrorContainer,
                        ChatUi.error(context),
                    )
                } else {
                    ChatUi.onSurface(context)
                },
            ).apply {
                setTextIsSelectable(true)
                setPadding(0, dp(context, 4), 0, 0)
            },
        )
        card.addView(content)
        root.addView(card)
    }

    // ------------------------------------------------------------------ attention

    private fun bindPermission(root: LinearLayout, row: ChatRow.Permission) {
        root.setPadding(dp(context, 4), dp(context, 6), dp(context, 4), dp(context, 6))
        val card = ChatUi.card(context)
        card.setStrokeWidth(dp(context, 1))
        card.setStrokeColor(ChatUi.warning(context))
        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(context, 12), dp(context, 10), dp(context, 12), dp(context, 10))
        }
        content.addView(ChatUi.label(context, "Cần quyền truy cập", ChatUi.warning(context)))
        content.addView(
            ChatUi.text(context, row.request.summary, 14f, ChatUi.onSurface(context)).apply {
                setPadding(0, dp(context, 4), 0, dp(context, 8))
            },
        )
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
        root.setPadding(dp(context, 4), dp(context, 6), dp(context, 4), dp(context, 6))
        val card = ChatUi.card(context)
        card.setStrokeWidth(dp(context, 1))
        card.setStrokeColor(ChatUi.primary(context))
        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(context, 12), dp(context, 10), dp(context, 12), dp(context, 10))
        }
        content.addView(ChatUi.label(context, "Câu hỏi từ OpenCode", ChatUi.primary(context)))
        content.addView(
            ChatUi.text(context, row.request.title, 15f, ChatUi.onSurface(context)).apply {
                setPadding(0, dp(context, 4), 0, dp(context, 6))
            },
        )
        row.request.fields.forEach { field ->
            val title = field.title ?: field.key
            content.addView(
                ChatUi.text(
                    context,
                    "• $title" + if (field.required) " *" else "",
                    13f,
                    ChatUi.onSurfaceVariant(context),
                ).apply { setPadding(0, dp(context, 2), 0, 0) },
            )
        }
        val actions = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        actions.addView(
            ChatUi.button(context, "Bỏ qua").apply {
                setOnClickListener { listener.onDismissForm(row.request) }
            },
        )
        actions.addView(
            ChatUi.button(context, "Trả lời", filled = true).apply {
                setOnClickListener { listener.onForm(row.request) }
            },
        )
        content.addView(actions)
        card.addView(content)
        root.addView(card)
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
    }
}
