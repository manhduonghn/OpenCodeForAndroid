package com.opencode.android

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import android.view.animation.LinearInterpolator
import kotlin.math.sin

/**
 * A small breathing dot that marks a reply that is still active.
 *
 * The three-dot indicator already animates the blank "thinking" card, but it disappears as soon
 * as the first token arrives. This dot stays in the header for the whole run, so a long answer
 * still reads as live even when the streaming caret is below the fold. It owns its animator: the
 * pulse starts on attach and stops on detach, so a long transcript with many historical rows never
 * keeps an invisible animation running.
 */
class LivePulseView(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {

    private val corePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ChatUi.primary(context)
    }
    private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ChatUi.primary(context)
    }
    private val density = resources.displayMetrics.density
    private val coreRadius = 2.4f * density
    private val haloRadius = 5.2f * density
    private var phase = 0f

    private val animator = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = PHASE_MS
        repeatCount = ValueAnimator.INFINITE
        interpolator = LinearInterpolator()
        addUpdateListener {
            // As with TypingDotsView, derive the phase from uptime so a view recreated by a
            // streaming rebind continues the same wave instead of restarting from zero.
            phase = ((SystemClock.uptimeMillis() % PHASE_MS) / PHASE_MS.toFloat())
            invalidate()
        }
    }

    init {
        // The pulse is decorative; the surrounding header already announces the state.
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        isFocusable = false
        isClickable = false
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        phase = ((SystemClock.uptimeMillis() % PHASE_MS) / PHASE_MS.toFloat())
        if (ChatMotion.enabled() && !animator.isStarted) animator.start()
        invalidate()
    }

    override fun onDetachedFromWindow() {
        animator.cancel()
        super.onDetachedFromWindow()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val desired = (haloRadius * 2f + 2f * density).toInt()
        setMeasuredDimension(
            View.resolveSize(desired + paddingLeft + paddingRight, widthMeasureSpec),
            View.resolveSize(desired + paddingTop + paddingBottom, heightMeasureSpec),
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = paddingLeft + (width - paddingLeft - paddingRight) / 2f
        val cy = paddingTop + (height - paddingTop - paddingBottom) / 2f
        // The halo expands and fades while the core breathes a little brighter, which reads as
        // "working" without the mechanical on/off of a blinking dot.
        val halo = (phase + 0.5f) % 1f
        haloPaint.alpha = ((1f - halo) * 110f).toInt().coerceIn(0, 255)
        canvas.drawCircle(cx, cy, coreRadius + halo * (haloRadius - coreRadius), haloPaint)
        val breath = (sin(phase * 2f * Math.PI.toFloat()) + 1f) / 2f
        corePaint.alpha = (180f + 75f * breath).toInt().coerceIn(0, 255)
        canvas.drawCircle(cx, cy, coreRadius, corePaint)
    }

    private companion object {
        const val PHASE_MS = 1_500L
    }
}
