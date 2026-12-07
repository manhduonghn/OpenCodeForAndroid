package com.opencode.android

import android.app.Activity
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.widget.AppCompatImageButton
import androidx.core.content.ContextCompat
import androidx.core.widget.ImageViewCompat
import androidx.core.widget.NestedScrollView
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView

/**
 * The live output of one or more running shells, with the stop action the reference client puts
 * beside the transcript.
 *
 * The sheet tails the server's capture on its own thread instead of reading the tool card's
 * trimmed output, so long commands keep scrolling and the text can be selected. One running shell
 * opens straight into its output; several open as a list, each row with its own stop button. A
 * stop reads whatever the capture still holds, then deletes the shell so a command that ignores
 * its own errors cannot run forever.
 */
class ShellOutputSheet(
    private val activity: Activity,
    private val client: ChatClient,
    private val directory: String,
    private val shells: List<RunningShell>,
    private val onStopped: (String) -> Unit,
    private val onDismissed: () -> Unit,
) {

    private enum class State { RUNNING, STOPPING, STOPPED, ENDED }

    private val dialog = BottomSheetDialog(activity)
    private val content = LinearLayout(activity)
    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    private val stoppedIDs = HashSet<String>()

    private var selected: RunningShell? = shells.singleOrNull()
    private var state = State.RUNNING
    private var endedStatus = "exited"
    private var tailGeneration = 0
    private var tailer: Tailer? = null
    private var outputView: TextView? = null
    private var outputScroll: NestedScrollView? = null
    private var statusView: TextView? = null
    private var stopButton: MaterialButton? = null

    init {
        content.orientation = LinearLayout.VERTICAL
        dialog.setContentView(content)
        dialog.setOnDismissListener {
            tailer?.stop()
            tailer = null
            onDismissed()
        }
        build()
    }

    val isShowing: Boolean get() = dialog.isShowing

    fun show() {
        if (!dialog.isShowing) dialog.show()
    }

    fun dismiss() {
        if (dialog.isShowing) dialog.dismiss()
    }

    // ------------------------------------------------------------------ views

    private fun build() {
        tailGeneration++
        tailer?.stop()
        tailer = null
        outputView = null
        outputScroll = null
        statusView = null
        stopButton = null
        content.removeAllViews()

        val shell = selected
        state = if (shell == null) {
            State.RUNNING
        } else if (shell.shellID in stoppedIDs) {
            State.STOPPED
        } else {
            State.RUNNING
        }
        if (shell == null) buildList() else buildDetail(shell)
    }

    private fun buildList() {
        content.addView(
            header(
                title = "Lệnh đang chạy",
                subtitle = null,
                onBack = null,
                shell = null,
            ),
        )
        val live = shells.filter { it.shellID !in stoppedIDs }
        if (live.isEmpty()) {
            content.addView(
                ChatUi.text(
                    activity,
                    "Không còn lệnh nào đang chạy.",
                    13f,
                    ChatUi.onSurfaceVariant(activity),
                ).apply { setPadding(dp(20), dp(20), dp(20), dp(20)) },
            )
            return
        }
        val scroll = NestedScrollView(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                bodyHeight(),
            )
            clipToPadding = false
        }
        val list = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(16))
        }
        live.forEach { shell ->
            list.addView(shellRow(shell))
        }
        scroll.addView(
            list,
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        content.addView(scroll)
    }

    private fun buildDetail(shell: RunningShell) {
        content.addView(
            header(
                title = "Đầu ra lệnh",
                subtitle = statusLabel(),
                onBack = if (shells.size > 1 || selected == null) {
                    {
                        selected = null
                        build()
                    }
                } else {
                    null
                },
                shell = shell,
            ),
        )
        content.addView(commandBlock(shell.command))

        val scroll = NestedScrollView(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                bodyHeight(),
            )
            clipToPadding = false
            setPadding(dp(16), dp(6), dp(16), dp(16))
        }
        val body = ChatUi.code(activity, "").apply {
            minHeight = dp(120)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }
        scroll.addView(
            body,
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        outputView = body
        outputScroll = scroll
        content.addView(scroll)

        when (state) {
            State.RUNNING -> tailer = Tailer(shell).also { it.start() }
            State.STOPPED -> body.text = "(Đã dừng lệnh. Đầu ra còn lại không còn trên máy chủ.)"
            State.ENDED -> body.text = "(Lệnh đã kết thúc.)"
            State.STOPPING -> Unit
        }
    }

    private fun header(
        title: String,
        subtitle: String?,
        onBack: (() -> Unit)?,
        shell: RunningShell?,
    ): View {
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(10), dp(8), dp(4))
        }
        if (onBack != null) {
            val back = AppCompatImageButton(activity)
            styleIconButton(back, R.drawable.ic_arrow_back, "Quay lại danh sách lệnh")
            back.setOnClickListener { onBack() }
            row.addView(back)
        } else {
            row.addView(View(activity), LinearLayout.LayoutParams(dp(8), 1))
        }

        val titles = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                0,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                1f,
            ).apply { marginStart = dp(4) }
        }
        titles.addView(
            TextView(activity).apply {
                text = title
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(ChatUi.onSurface(activity))
            },
        )
        if (subtitle != null) {
            val status = TextView(activity).apply {
                text = subtitle
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                setTextColor(statusColor())
            }
            statusView = status
            titles.addView(status)
        }
        row.addView(titles)

        if (shell != null && state == State.RUNNING) {
            val stop = buildStopButton(shell)
            stopButton = stop
            row.addView(stop)
        }
        val close = AppCompatImageButton(activity)
        styleIconButton(close, R.drawable.ic_close, "Đóng đầu ra lệnh")
        close.setOnClickListener { dismiss() }
        row.addView(close)
        return row
    }

    private fun shellRow(shell: RunningShell): View {
        val card = MaterialCardView(activity).apply {
            radius = dp(16).toFloat()
            cardElevation = 0f
            setCardBackgroundColor(ChatUi.surfaceContainerLow(activity))
            strokeWidth = dp(1)
            strokeColor = ChatUi.withAlpha(ChatUi.outline(activity), 0x26)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(10) }
            isClickable = true
            isFocusable = true
            setOnClickListener {
                selected = shell
                build()
            }
        }
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(10), dp(4), dp(10))
        }
        row.addView(
            ChatUi.iconBadge(
                activity,
                R.drawable.ic_terminal,
                ChatUi.primary(activity),
                ChatUi.withAlpha(ChatUi.primary(activity), 0x1F),
            ),
        )
        val text = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                0,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                1f,
            )
        }
        text.addView(
            TextView(activity).apply {
                this.text = shell.command.ifBlank { "(không có lệnh)" }
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = Typeface.MONOSPACE
                setTextColor(ChatUi.onSurface(activity))
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            },
        )
        text.addView(ChatUi.label(activity, "Đang chạy", ChatUi.success(activity)))
        row.addView(text)

        val stop = AppCompatImageButton(activity)
        styleIconButton(stop, R.drawable.ic_stop, "Dừng lệnh")
        ImageViewCompat.setImageTintList(
            stop,
            ColorStateList.valueOf(ChatUi.error(activity)),
        )
        stop.setOnClickListener { confirmStop(shell) }
        row.addView(stop)
        card.addView(
            row,
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        return card
    }

    private fun commandBlock(command: String): View = TextView(activity).apply {
        text = command.ifBlank { "(không có lệnh)" }
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        typeface = Typeface.MONOSPACE
        setTextColor(ChatUi.onSurfaceVariant(activity))
        setBackgroundColor(ChatUi.surfaceContainerHighest(activity))
        setPadding(dp(12), dp(8), dp(12), dp(8))
        maxLines = 5
        ellipsize = TextUtils.TruncateAt.END
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply {
            marginStart = dp(16)
            marginEnd = dp(16)
            topMargin = dp(6)
            bottomMargin = dp(6)
        }
    }

    private fun buildStopButton(shell: RunningShell): MaterialButton =
        ChatUi.button(activity, "Dừng", filled = false).apply {
            ChatUi.applyPill(activity, this)
            val error = ChatUi.error(activity)
            setTextColor(error)
            strokeColor = ColorStateList.valueOf(error)
            setIconResource(R.drawable.ic_stop)
            iconTint = ColorStateList.valueOf(error)
            iconGravity = MaterialButton.ICON_GRAVITY_TEXT_START
            iconSize = dp(16)
            iconPadding = dp(4)
            contentDescription = "Dừng lệnh đang chạy"
            setOnClickListener { confirmStop(shell) }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = dp(2) }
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

    // ------------------------------------------------------------------ status

    private fun statusLabel(): String = when (state) {
        State.RUNNING -> "Đang chạy · đầu ra cập nhật trực tiếp"
        State.STOPPING -> "Đang dừng…"
        State.STOPPED -> "Đã dừng"
        State.ENDED -> when (endedStatus) {
            "killed" -> "Đã dừng"
            "timeout" -> "Hết thời gian"
            else -> "Đã kết thúc"
        }
    }

    private fun statusColor(): Int = when (state) {
        State.RUNNING -> ChatUi.success(activity)
        State.STOPPED, State.ENDED -> ChatUi.onSurfaceVariant(activity)
        State.STOPPING -> ChatUi.warning(activity)
    }

    private fun updateStatus() {
        statusView?.text = statusLabel()
        statusView?.setTextColor(statusColor())
    }

    // ------------------------------------------------------------------ stop

    private fun confirmStop(shell: RunningShell) {
        com.google.android.material.dialog.MaterialAlertDialogBuilder(activity)
            .setTitle("Dừng lệnh?")
            .setMessage(
                "Tiến trình sẽ bị huỷ ngay. Đầu ra còn lại được đọc trước khi máy chủ xoá phần đã lưu.",
            )
            .setNegativeButton("Huỷ", null)
            .setPositiveButton("Dừng") { _, _ -> stop(shell) }
            .show()
    }

    private fun stop(shell: RunningShell) {
        if (state != State.RUNNING) return
        state = State.STOPPING
        updateStatus()
        stopButton?.isEnabled = false
        val cursor = tailer?.cursor
        val generation = tailGeneration
        tailer?.stop()
        tailer = null
        Thread({
            var error: String? = null
            try {
                drain(shell, cursor, generation)
                try {
                    client.stopShell(shell.shellID, directory)
                } catch (failure: ChatClient.ChatApiException) {
                    // The shell already left the server: the command is stopped either way.
                    if (failure.statusCode != 404) throw failure
                }
            } catch (failure: Exception) {
                error = failure.message ?: "Không dừng được lệnh"
            }
            main.post {
                if (generation != tailGeneration) {
                    // The sheet moved to another view; the shell is still stopped for the chat.
                    if (error == null) onStopped(shell.shellID)
                    return@post
                }
                if (error == null) {
                    state = State.STOPPED
                    stoppedIDs += shell.shellID
                    if (selected?.shellID == shell.shellID && outputView?.text.isNullOrEmpty()) {
                        outputView?.text = "(Lệnh chưa tạo ra đầu ra.)"
                    }
                    updateStatus()
                    stopButton?.visibility = View.GONE
                    onStopped(shell.shellID)
                    if (selected == null) build()
                } else {
                    state = State.RUNNING
                    updateStatus()
                    stopButton?.isEnabled = true
                    statusView?.text = error
                    statusView?.setTextColor(ChatUi.error(activity))
                }
            }
        }, "opencode-shell-stop-${shell.shellID}").apply { isDaemon = true }.start()
    }

    /** Reads what the capture still holds before DELETE discards it. */
    private fun drain(shell: RunningShell, cursor: Int?, generation: Int) {
        val start = cursor ?: run {
            val probe = client.shellOutput(shell.shellID, directory, Int.MAX_VALUE, 1)
            maxOf(0, probe.size - INITIAL_TAIL)
        }
        val page = client.shellOutput(shell.shellID, directory, start, SHELL_PAGE_BYTES)
        if (page.output.isNotEmpty()) {
            val text = page.output
            val replace = cursor == null
            main.post {
                if (generation == tailGeneration) appendOutput(shell.shellID, text, replace)
            }
        }
    }

    // ------------------------------------------------------------------ tail

    private fun appendOutput(shellID: String, text: String, replace: Boolean) {
        if (selected?.shellID != shellID) return
        val view = outputView ?: return
        val scroll = outputScroll ?: return
        val wasAtBottom = !scroll.canScrollVertically(1)
        val current = if (replace) "" else view.text?.toString().orEmpty()
        var combined = current + text
        if (combined.length > MAX_OUTPUT_CHARS) {
            combined = "…\n" + combined.takeLast(MAX_OUTPUT_CHARS)
        }
        view.text = ChatUi.stripTerminalControl(combined)
        if (wasAtBottom) {
            scroll.post { outputScroll?.fullScroll(View.FOCUS_DOWN) }
        }
    }

    private inner class Tailer(private val shell: RunningShell) {

        private val generation = tailGeneration

        @Volatile
        var cursor: Int? = null

        @Volatile
        private var stopped = false

        private val thread = Thread({ run() }, "opencode-shell-sheet-${shell.shellID}").apply {
            isDaemon = true
        }

        fun start() {
            thread.start()
        }

        fun stop() {
            stopped = true
            thread.interrupt()
        }

        private fun run() {
            var initial = true
            var startedMidCapture = false
            var failures = 0
            try {
                while (!stopped) {
                    try {
                        if (cursor == null) {
                            val probe = client.shellOutput(shell.shellID, directory, Int.MAX_VALUE, 1)
                            cursor = maxOf(0, probe.size - INITIAL_TAIL)
                            startedMidCapture = cursor!! > 0
                        }
                        while (!stopped) {
                            val current = cursor ?: 0
                            val page = client.shellOutput(
                                shell.shellID,
                                directory,
                                current,
                                SHELL_PAGE_BYTES,
                            )
                            if (page.cursor <= current) break
                            if (page.output.isNotEmpty()) {
                                val text = if (initial && startedMidCapture) {
                                    "…\n${page.output}"
                                } else {
                                    page.output
                                }
                                val replace = initial
                                initial = false
                                postOutput(shell.shellID, text, replace)
                            }
                            cursor = page.cursor
                            if (page.cursor >= page.size) break
                        }
                        val info = client.shellInfo(shell.shellID, directory)
                        failures = 0
                        if (info.status != "running") {
                            drainRemaining()
                            postFinish(shell.shellID, info.status)
                            return
                        }
                        Thread.sleep(POLL_MS)
                    } catch (_: InterruptedException) {
                        return
                    } catch (failure: ChatClient.ChatApiException) {
                        if (failure.statusCode == 404) {
                            postFinish(shell.shellID, "gone")
                            return
                        }
                        if (!retry(++failures)) return
                    } catch (_: Exception) {
                        if (!retry(++failures)) return
                    }
                }
            } finally {
                // A dismissed sheet leaves nothing to clean up: the thread is a daemon.
            }
        }

        /** The status and the last page can race; take what was written after the page. */
        private fun drainRemaining() {
            try {
                while (!stopped) {
                    val current = cursor ?: 0
                    val page = client.shellOutput(
                        shell.shellID,
                        directory,
                        current,
                        SHELL_PAGE_BYTES,
                    )
                    if (page.cursor <= current) break
                    if (page.output.isNotEmpty()) {
                        postOutput(shell.shellID, page.output, false)
                    }
                    cursor = page.cursor
                    if (page.cursor >= page.size) break
                }
            } catch (_: Exception) {
                // The capture is gone; the output shown so far is still the useful part.
            }
        }

        private fun postOutput(shellID: String, text: String, replace: Boolean) {
            main.post {
                if (generation == tailGeneration) appendOutput(shellID, text, replace)
            }
        }

        private fun postFinish(shellID: String, status: String) {
            main.post {
                if (generation != tailGeneration) return@post
                if (selected?.shellID != shellID) return@post
                state = State.ENDED
                endedStatus = status
                updateStatus()
                stopButton?.visibility = View.GONE
                if (outputView?.text.isNullOrBlank()) {
                    outputView?.text = "(Lệnh không tạo ra đầu ra.)"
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

    private fun dp(value: Int): Int = ChatUi.dp(activity, value)

    /** The scrolling output takes the same share of the screen whatever the sheet's contents. */
    private fun bodyHeight(): Int =
        (activity.resources.displayMetrics.heightPixels * 0.55f).toInt()

    private companion object {
        /** Shell capture pages, and how much of an existing capture the first read shows. */
        const val SHELL_PAGE_BYTES = 64 * 1024
        const val INITIAL_TAIL = 32 * 1024
        const val POLL_MS = 800L

        /** The sheet keeps the newest text, as a transcript card would. */
        const val MAX_OUTPUT_CHARS = 220_000
    }
}
