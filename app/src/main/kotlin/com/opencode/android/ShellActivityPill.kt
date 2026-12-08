package com.opencode.android

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.app.Activity
import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.widget.ImageViewCompat
import com.google.android.material.card.MaterialCardView

/**
 * The floating capsule that names the shell(s) the server is still running.
 *
 * A shell can outlive the tool row it started from: a background command keeps writing after the
 * assistant moved on, and the row may be scrolled away or grouped under "Đã dùng N công cụ". The
 * capsule keeps that command one tap away, opens the output sheet and carries the stop action.
 * The green dot pulses so a long command never looks stalled.
 */
class ShellActivityPill(
    private val activity: Activity,
    private val onOpen: () -> Unit,
) : MaterialCardView(activity) {

    private val dot = View(activity)
    private val label = TextView(activity)
    private var pulse: ObjectAnimator? = null
    private var shown = false
    private var shells: List<RunningShell> = emptyList()

    init {
        radius = dp(24).toFloat()
        cardElevation = dp(6).toFloat()
        strokeWidth = 0
        setCardBackgroundColor(ChatUi.secondaryContainer(activity))
        isClickable = true
        isFocusable = true
        setOnClickListener { if (shells.isNotEmpty()) onOpen() }

        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(8), dp(14), dp(8))
        }
        dot.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(ChatUi.success(activity))
        }
        row.addView(dot, LinearLayout.LayoutParams(dp(8), dp(8)).apply { marginEnd = dp(8) })

        val icon = ImageView(activity).apply {
            setImageResource(R.drawable.ic_terminal)
            ImageViewCompat.setImageTintList(
                this,
                ColorStateList.valueOf(ChatUi.onSecondaryContainer(activity)),
            )
            scaleType = ImageView.ScaleType.CENTER_INSIDE
        }
        row.addView(icon, LinearLayout.LayoutParams(dp(16), dp(16)).apply { marginEnd = dp(6) })

        label.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(ChatUi.onSecondaryContainer(activity))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            maxWidth = dp(150)
        }
        row.addView(label)
        addView(row)
        visibility = View.GONE
    }

    /** Shows the running shells, or hides the capsule when none is left. */
    fun bind(shells: List<RunningShell>) {
        this.shells = shells
        if (shells.isEmpty()) {
            fadeOut()
            return
        }
        val command = shells.firstOrNull()?.command.orEmpty()
        val nextLabel = when {
            shells.size > 1 -> "${shells.size} lệnh đang chạy"
            command.isNotBlank() -> command
            else -> "Lệnh đang chạy"
        }
        // This bind runs on every transcript refresh; TextView.setText() would rebuild the
        // capsule's layout each time even when the command has not changed.
        if (label.text?.toString() != nextLabel) label.text = nextLabel
        contentDescription = when {
            shells.size > 1 -> "${shells.size} lệnh đang chạy. Mở để xem đầu ra hoặc dừng."
            command.isNotBlank() -> "Đang chạy: $command. Mở đầu ra và nút dừng."
            else -> "Một lệnh đang chạy. Mở đầu ra và nút dừng."
        }
        if (!shown) {
            shown = true
            animate().cancel()
            visibility = View.VISIBLE
            alpha = 0f
            translationY = dp(10).toFloat()
            animate().alpha(1f).translationY(0f).setDuration(180L).start()
        } else if (visibility != View.VISIBLE) {
            visibility = View.VISIBLE
        }
        startPulse()
    }

    private fun fadeOut() {
        if (!shown) return
        shown = false
        stopPulse()
        animate().cancel()
        animate().alpha(0f).translationY(dp(6).toFloat()).setDuration(140L).withEndAction {
            visibility = View.GONE
        }.start()
    }

    private fun startPulse() {
        if (pulse != null) return
        pulse = ObjectAnimator.ofFloat(dot, View.ALPHA, 1f, 0.25f).apply {
            duration = 650L
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            start()
        }
    }

    private fun stopPulse() {
        pulse?.cancel()
        pulse = null
        dot.alpha = 1f
    }

    private fun dp(value: Int): Int = ChatUi.dp(activity, value)
}
