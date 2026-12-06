package com.opencode.android

import android.graphics.Typeface
import android.text.TextUtils
import android.text.format.DateUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import java.io.File

/**
 * The conversation list of the chat drawer.
 *
 * Each row is deliberately short: the title, the folder it belongs to, and a single semantic
 * marker (running, unread or the relative age). The drawer is the app's navigation, so it has to
 * scan quickly; the full directory and the session actions remain in the overflow menu.
 */
class SessionListAdapter(
    private val context: android.content.Context,
    private val onClick: (ChatSession) -> Unit,
) : ListAdapter<ChatSession, SessionListAdapter.Holder>(Diff) {

    private var openId: String? = null

    fun submit(items: List<ChatSession>, openId: String?) {
        val highlightChanged = this.openId != openId
        this.openId = openId
        submitList(items)
        // `openId` is adapter state, not part of the item, so DiffUtil sees an unchanged list after
        // switching sessions. Force a rebind in that case or the old row stays highlighted.
        if (highlightChanged) notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(10), dp(14), dp(10))
            layoutParams = RecyclerView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
            isClickable = true
            isFocusable = true
            background = selectableBackground()
        }
        val title = TextView(context).apply {
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(ChatUi.onSurface(context))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val meta = TextView(context).apply {
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 11f)
            setTextColor(ChatUi.onSurfaceVariant(context))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(2), 0, 0)
        }
        root.addView(title)
        root.addView(meta)
        return Holder(root, title, meta)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val item = getItem(position)
        val open = item.id == openId
        holder.title.text = item.displayTitle
        holder.title.typeface = if (open) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        holder.title.setTextColor(if (open) ChatUi.primary(context) else ChatUi.onSurface(context))
        val unread = sessionUnread(
            item.updated,
            OpenCodeSettings.chatReadAt(context, item.id),
            open,
        )
        val folder = File(item.directory).name.ifBlank { item.directory }
        val age = relativeAge(item.updated)
        val marker = when {
            item.running -> "● đang chạy"
            unread -> "● chưa đọc"
            age.isNotEmpty() -> age
            else -> ""
        }
        holder.meta.text = listOf(folder, marker).filter { it.isNotBlank() }.joinToString("  ·  ")
        holder.meta.setTextColor(
            when {
                item.running -> ChatUi.primary(context)
                unread -> ChatUi.primary(context)
                else -> ChatUi.onSurfaceVariant(context)
            },
        )
        holder.root.background = if (open) {
            roundedContainer(ChatUi.primaryContainer(context))
        } else {
            selectableBackground()
        }
        holder.root.setOnClickListener { onClick(item) }
    }

    class Holder(
        val root: LinearLayout,
        val title: TextView,
        val meta: TextView,
    ) : RecyclerView.ViewHolder(root)

    private fun selectableBackground(): android.graphics.drawable.Drawable? {
        val out = android.util.TypedValue()
        return if (context.theme.resolveAttribute(android.R.attr.selectableItemBackground, out, true)) {
            androidx.core.content.ContextCompat.getDrawable(context, out.resourceId)
        } else {
            null
        }
    }

    private fun roundedContainer(color: Int) = android.graphics.drawable.GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(14).toFloat()
    }

    private fun dp(value: Int): Int = ChatUi.dp(context, value)

    private fun relativeAge(updated: Long): String {
        if (updated <= 0L) return ""
        val now = System.currentTimeMillis()
        val delta = (now - updated).coerceAtLeast(0L)
        return when {
            delta < DateUtils.MINUTE_IN_MILLIS -> "vừa xong"
            delta < DateUtils.HOUR_IN_MILLIS ->
                "${delta / DateUtils.MINUTE_IN_MILLIS} phút trước"
            delta < DateUtils.DAY_IN_MILLIS ->
                "${delta / DateUtils.HOUR_IN_MILLIS} giờ trước"
            delta < 7 * DateUtils.DAY_IN_MILLIS ->
                "${delta / DateUtils.DAY_IN_MILLIS} ngày trước"
            else -> android.text.format.DateFormat.getDateFormat(context).format(updated)
        }
    }

    private object Diff : DiffUtil.ItemCallback<ChatSession>() {
        override fun areItemsTheSame(oldItem: ChatSession, newItem: ChatSession): Boolean =
            oldItem.id == newItem.id

        override fun areContentsTheSame(oldItem: ChatSession, newItem: ChatSession): Boolean =
            oldItem == newItem
    }
}
