package com.opencode.android

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import android.view.animation.LinearInterpolator
import com.google.android.material.color.MaterialColors
import kotlin.math.max
import kotlin.math.sin

/**
 * The three-dot "assistant is writing" indicator.
 *
 * A plain `TextView` with a pulsing alpha only tells the eye that *something* moves. Three dots
 * with a staggered lift and fade read as typing and make the wait for the first streamed token
 * feel intentional instead of frozen. The view stops its animator when detached, so a long
 * transcript with many historical rows never burns frames on invisible dots.
 */
class TypingDotsView(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {

    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    private val density = resources.displayMetrics.density
    private val dotRadius = 2.6f * density
    private val dotGap = 5.6f * density
    private val labelGap = 8f * density
    private var phase = 0f
    private var label: String = ""

    private val animator = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 1200L
        repeatCount = ValueAnimator.INFINITE
        interpolator = LinearInterpolator()
        addUpdateListener {
            // Use the wall clock instead of the animator's own value. A streaming refresh rebinds
            // the assistant row (and builds a new dots view) every few hundred milliseconds; if
            // each instance started at zero the dots would restart and visibly stutter. Deriving
            // the phase from uptime makes every recreated view continue the same wave.
            phase = ((SystemClock.uptimeMillis() % 1200L) / 1200f)
            invalidate()
        }
    }

    init {
        dotPaint.color = MaterialColors.getColor(
            context,
            androidx.appcompat.R.attr.colorPrimary,
            ChatUi.primary(context),
        )
        labelPaint.color = ChatUi.primary(context)
        labelPaint.textSize = 11f * resources.displayMetrics.scaledDensity
    }

    fun bind(text: CharSequence) {
        label = text.toString()
        requestLayout()
        invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (ChatMotion.enabled()) {
            phase = ((SystemClock.uptimeMillis() % 1200L) / 1200f)
            if (!animator.isStarted) animator.start()
        } else {
            // Keep the three dots readable but still when the system asks for reduced motion.
            phase = 0.25f
        }
        invalidate()
    }

    override fun onDetachedFromWindow() {
        animator.cancel()
        super.onDetachedFromWindow()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val dotsWidth = dotRadius * 6f + dotGap * 2f
        val labelWidth = if (label.isEmpty()) 0f else labelGap + labelPaint.measureText(label)
        val desiredWidth = (dotsWidth + labelWidth).toInt() + paddingLeft + paddingRight
        val height = max(
            (dotRadius * 2 + 2f * density).toInt() + paddingTop + paddingBottom,
            (labelPaint.descent() - labelPaint.ascent()).toInt() + paddingTop + paddingBottom,
        )
        setMeasuredDimension(
            View.resolveSize(desiredWidth, widthMeasureSpec),
            View.resolveSize(height, heightMeasureSpec),
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cy = height / 2f
        val startX = paddingLeft + dotRadius
        for (index in 0 until 3) {
            val wave = sin((phase * 2f * Math.PI.toFloat()) - index * 0.85f)
            val lift = wave * 1.6f * density
            dotPaint.alpha = (110 + 145 * ((wave + 1f) / 2f)).toInt().coerceIn(0, 255)
            canvas.drawCircle(startX + index * (dotRadius * 2f + dotGap), cy + lift, dotRadius, dotPaint)
        }
        dotPaint.alpha = 255
        if (label.isNotEmpty()) {
            val y = cy - (labelPaint.ascent() + labelPaint.descent()) / 2f
            canvas.drawText(label, paddingLeft + dotRadius * 6f + dotGap * 2f + labelGap, y, labelPaint)
        }
    }
}
