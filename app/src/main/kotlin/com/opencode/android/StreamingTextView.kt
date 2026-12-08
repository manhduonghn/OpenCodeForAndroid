package com.opencode.android

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import androidx.appcompat.widget.AppCompatTextView

/**
 * Assistant Markdown that is still being streamed.
 *
 * The old transcript appended a static "▍" character to the text, which looked like a typo and
 * never changed. This view draws a blinking caret at the real end of the last line instead, so it
 * follows wrapped text without touching the Markdown string (a copy action still copies clean
 * Markdown). A whole new paragraph fades in at the adapter; the growing paragraph itself is not
 * faded again on every delta, because that made text the reader already read blink. When this view
 * stops being the tail the caret fades out instead of disappearing between two frames, and with
 * "Remove animations" on it stays steady rather than blinking.
 */
class StreamingTextView(context: Context, attrs: AttributeSet? = null) :
    AppCompatTextView(context, attrs) {

    private val caretPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val density = resources.displayMetrics.density
    private val caretWidth = 2.2f * density

    private var streaming = false
    private var caretAlpha = 1f
    private var caretVisible = false
    private var caret: ValueAnimator? = null
    private var caretFade: ValueAnimator? = null

    init {
        caretPaint.style = Paint.Style.FILL
    }

    /** Turns the streaming caret on or off. Safe to call repeatedly. */
    fun setStreaming(value: Boolean) {
        if (streaming == value) return
        streaming = value
        if (streaming) {
            startCaret()
        } else {
            stopCaret()
            fadeCaretOut()
        }
        invalidate()
    }

    override fun setText(text: CharSequence?, type: BufferType?) {
        super.setText(text, type)
        if (streaming) invalidate()
    }

    override fun onTextChanged(text: CharSequence?, start: Int, lengthBefore: Int, lengthAfter: Int) {
        super.onTextChanged(text, start, lengthBefore, lengthAfter)
        // The transcript now updates the growing block in place instead of recreating it. Fading
        // the whole view on every delta would make text the reader already read blink several
        // times a second, so only the caret is redrawn here; a brand new block fades in whole in
        // the adapter, and the caret marks the part that is still growing.
        if (streaming) invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (streaming) startCaret()
    }

    override fun onDetachedFromWindow() {
        stopCaret()
        caretFade?.cancel()
        caretFade = null
        super.onDetachedFromWindow()
    }

    private fun startCaret() {
        caretFade?.cancel()
        caretFade = null
        caretVisible = true
        if (!ChatMotion.enabled()) {
            // With "Remove animations" on, a steady caret still marks the end of the growing
            // text without a blinking line the user asked the system to avoid.
            caretAlpha = 1f
            invalidate()
            return
        }
        if (caret == null) {
            caret = ValueAnimator.ofFloat(1f, 0.15f).apply {
                duration = 560L
                repeatMode = ValueAnimator.REVERSE
                repeatCount = ValueAnimator.INFINITE
                interpolator = LinearInterpolator()
                addUpdateListener {
                    caretAlpha = it.animatedValue as Float
                    invalidate()
                }
            }
        }
        val animator = caret ?: return
        if (!animator.isStarted) animator.start()
    }

    private fun stopCaret() {
        caret?.cancel()
    }

    /**
     * Let the caret fade out when a reply settles instead of disappearing between two frames. This
     * is the visual cue that the stream is done; the adapter fades the footer in at the same time.
     */
    private fun fadeCaretOut() {
        if (!ChatMotion.enabled() || !caretVisible) {
            caretVisible = false
            caretAlpha = 1f
            invalidate()
            return
        }
        caretFade?.cancel()
        caretFade = ValueAnimator.ofFloat(caretAlpha, 0f).apply {
            duration = 150L
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                caretAlpha = it.animatedValue as Float
                invalidate()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    caretVisible = false
                    caretAlpha = 1f
                    invalidate()
                }
            })
        }
        caretFade?.start()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!caretVisible) return
        val layout = layout ?: return
        val line = layout.lineCount - 1
        if (line < 0) return

        val barLeft = (totalPaddingLeft + layout.getLineRight(line) + dp(2f))
            .coerceAtMost(width - totalPaddingRight - caretWidth)
            .coerceAtLeast(0f)
        val lineTop = totalPaddingTop + layout.getLineTop(line)
        val lineBottom = totalPaddingTop + layout.getLineBottom(line)
        val inset = (lineBottom - lineTop) * 0.18f
        caretPaint.color = currentTextColor
        caretPaint.alpha = (caretAlpha * 255f).toInt().coerceIn(0, 255)
        canvas.drawRoundRect(
            barLeft,
            lineTop + inset,
            barLeft + caretWidth,
            lineBottom - inset,
            caretWidth / 2f,
            caretWidth / 2f,
            caretPaint,
        )
    }

    private fun dp(value: Float): Float = value * density
}
