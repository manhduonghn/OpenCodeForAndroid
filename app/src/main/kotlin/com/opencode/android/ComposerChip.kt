package com.opencode.android

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.widget.ImageViewCompat

/**
 * The composer's context chip for the active agent or model.
 *
 * Unlike the old outlined [com.google.android.material.button.MaterialButton] with a `Model:` or
 * `Agent:` prefix, this lays the role and the current value on two lines and puts the role's icon
 * in its own tinted badge. That makes the two controls read as different kinds of choice at a
 * glance, while the chevron on the right says a picker opens.
 */
class ComposerChip(
    context: Context,
    iconRes: Int,
    private val role: String,
    accent: Int,
    private val accentContainer: Int,
) : LinearLayout(context) {

    private val valueView = TextView(context)
    private var currentValue: CharSequence = ""
    private var currentDetail: String? = null

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        isClickable = true
        isFocusable = true
        minimumHeight = ChatUi.dp(context, 48)
        setPadding(
            ChatUi.dp(context, 7),
            ChatUi.dp(context, 5),
            ChatUi.dp(context, 9),
            ChatUi.dp(context, 5),
        )
        background = roundedBackground(
            context,
            fill = ChatUi.surfaceContainerHighest(context),
            radiusDp = 16,
            stroke = ChatUi.withAlpha(ChatUi.outline(context), 0x33),
        )

        // The badge is what makes "model" and "agent" different before the text is read.
        val badge = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER
            background = roundedBackground(context, accentContainer, radiusDp = 9)
            addView(
                ImageView(context).apply {
                    setImageResource(iconRes)
                    ImageViewCompat.setImageTintList(
                        this,
                        ColorStateList.valueOf(accent),
                    )
                    scaleType = ImageView.ScaleType.CENTER_INSIDE
                    layoutParams = LinearLayout.LayoutParams(
                        ChatUi.dp(context, 17),
                        ChatUi.dp(context, 17),
                    )
                },
            )
        }
        addView(
            badge,
            LinearLayout.LayoutParams(
                ChatUi.dp(context, 30),
                ChatUi.dp(context, 30),
            ).apply { marginEnd = ChatUi.dp(context, 8) },
        )

        val column = LinearLayout(context).apply {
            orientation = VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            // The chip is sized by its content inside a horizontally scrolling row, so the text
            // column must wrap instead of using a weight (there is no leftover space to share).
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }
        column.addView(
            TextView(context).apply {
                text = role.uppercase(java.util.Locale.getDefault())
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f)
                letterSpacing = 0.12f
                setTextColor(ChatUi.onSurfaceVariant(context))
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                includeFontPadding = false
            },
        )
        valueView.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
            setTextColor(ChatUi.onSurface(context))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            maxWidth = ChatUi.dp(context, 210)
            includeFontPadding = false
            setPadding(0, ChatUi.dp(context, 1), 0, 0)
        }
        column.addView(valueView)
        addView(column)

        addView(
            ImageView(context).apply {
                setImageResource(R.drawable.ic_expand_more)
                ImageViewCompat.setImageTintList(
                    this,
                    ColorStateList.valueOf(ChatUi.onSurfaceVariant(context)),
                )
                scaleType = ImageView.ScaleType.CENTER_INSIDE
            },
            LinearLayout.LayoutParams(
                ChatUi.dp(context, 16),
                ChatUi.dp(context, 16),
            ).apply { marginStart = ChatUi.dp(context, 4) },
        )
    }

    /** Set the active value and the detail (the provider, or the agent description) it belongs to. */
    fun setValue(value: CharSequence, detail: String? = null) {
        currentValue = value
        currentDetail = detail
        valueView.text = value
        refreshDescription()
    }

    /** A session-less composer still shows the control, but the picker cannot open. */
    fun setAvailable(available: Boolean) {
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

    private fun roundedBackground(
        context: Context,
        fill: Int,
        radiusDp: Int,
        stroke: Int? = null,
    ): RippleDrawable {
        val radius = ChatUi.dp(context, radiusDp).toFloat()
        val content = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radius
            setColor(fill)
            if (stroke != null) {
                setStroke(ChatUi.dp(context, 1), stroke)
            }
        }
        val mask = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radius
            setColor(android.graphics.Color.WHITE)
        }
        return RippleDrawable(
            ColorStateList.valueOf(ChatUi.withAlpha(ChatUi.primary(context), 0x33)),
            content,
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
