package com.opencode.android

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.core.widget.ImageViewCompat

/**
 * The composer's icon-only context button for the active agent or model.
 *
 * The text stayed out of the way: on a phone the bottom row already carries dictate, attach,
 * stop and send, so the picker is opened from a compact tinted icon. The role and the current
 * value still live in the content description, which TalkBack reads before opening the dialog.
 */
class ComposerChip(
    context: Context,
    iconRes: Int,
    private val role: String,
    accent: Int,
    private val accentContainer: Int,
) : LinearLayout(context) {

    private var currentValue: CharSequence = ""
    private var currentDetail: String? = null

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER
        isClickable = true
        isFocusable = true
        // The ripple covers the whole 44 dp target above the badge while the tinted face stays a
        // compact 36 dp, so the two context pickers read lighter than Send and do not crowd the
        // toolbar.
        foreground = touchRipple(context)
        addView(
            ImageView(context).apply {
                setImageResource(iconRes)
                ImageViewCompat.setImageTintList(this, ColorStateList.valueOf(accent))
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = ChatUi.dp(context, 12).toFloat()
                    setColor(accentContainer)
                }
                setPadding(
                    ChatUi.dp(context, 8),
                    ChatUi.dp(context, 8),
                    ChatUi.dp(context, 8),
                    ChatUi.dp(context, 8),
                )
            },
            LinearLayout.LayoutParams(
                ChatUi.dp(context, 36),
                ChatUi.dp(context, 36),
            ),
        )
    }

    /** Set the active value and the detail (the provider, or the agent description) it belongs to. */
    fun setValue(value: CharSequence, detail: String? = null) {
        if (currentValue.toString() == value.toString() && currentDetail == detail) return
        currentValue = value
        currentDetail = detail
        refreshDescription()
    }

    /** A session-less composer still shows the control, but the picker cannot open. */
    fun setAvailable(available: Boolean) {
        if (isEnabled == available) return
        isEnabled = available
        isClickable = available
        isFocusable = available
        alpha = if (available) 1f else 0.42f
        refreshDescription()
    }

    private fun refreshDescription() {
        contentDescription = buildString {
            append(role)
            append(": ")
            append(currentValue)
            if (!currentDetail.isNullOrBlank()) {
                append(". ")
                append(currentDetail)
            }
            append(if (isEnabled) ". Nhấn để chọn." else ".")
        }
    }

    private fun touchRipple(context: Context): RippleDrawable {
        val radius = ChatUi.dp(context, 22).toFloat()
        val mask = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radius
            setColor(android.graphics.Color.WHITE)
        }
        return RippleDrawable(
            ColorStateList.valueOf(ChatUi.withAlpha(ChatUi.primary(context), 0x33)),
            null,
            mask,
        )
    }
}

/**
 * A [ScrollView] that never grows past [maxHeightPx]. Material's alert dialog does not scroll a
 * custom view by itself, and a model list can be much taller than a phone.
 */
class MaxHeightScrollView(context: Context, private val maxHeightPx: Int) : ScrollView(context) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val capped = View.MeasureSpec.makeMeasureSpec(maxHeightPx, View.MeasureSpec.AT_MOST)
        super.onMeasure(widthMeasureSpec, capped)
    }
}
