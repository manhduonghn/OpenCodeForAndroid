package com.opencode.android

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View
import android.view.animation.LinearInterpolator
import com.google.android.material.color.MaterialColors
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.sin

/**
 * A small live waveform for the composer's dictation strip.
 *
 * The recognizer reports RMS levels on `onRmsChanged`; rendering them immediately proves the
 * microphone is actually open, which is the part a spinner cannot show. When no level arrives the
 * bars fall back to a slow idle wave, so a quiet room still looks alive.
 */
class DictationWaveView(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val density = resources.displayMetrics.density
    private val bars = 5
    private var level = 0f
    private var phase = 0f
    private var running = false

    private val animator = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 900L
        repeatCount = ValueAnimator.INFINITE
        interpolator = LinearInterpolator()
        addUpdateListener {
            phase = it.animatedValue as Float
            invalidate()
        }
    }

    init {
        paint.color = MaterialColors.getColor(
            context,
            androidx.appcompat.R.attr.colorPrimary,
            ChatUi.primary(context),
        )
        paint.strokeCap = Paint.Cap.ROUND
        paint.strokeWidth = 2.6f * density
    }

    fun start() {
        running = true
        if (!animator.isStarted) animator.start()
        invalidate()
    }

    fun stop() {
        running = false
        animator.cancel()
        level = 0f
        invalidate()
    }

    /** [rms] is the recognizer's dB value; engines report roughly -10 (quiet) to +10 (loud). */
    fun setLevel(rms: Float) {
        val normalized = ((rms + 10f) / 12f).coerceIn(0f, 1f)
        level = (level * 0.45f) + normalized * 0.55f
        invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (running && !animator.isStarted) animator.start()
    }

    override fun onDetachedFromWindow() {
        animator.cancel()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val centerY = height / 2f
        val usable = width - paddingLeft - paddingRight
        if (usable <= 0) return
        val slot = usable.toFloat() / bars
        val maxHalf = (height / 2f - 2f * density).coerceAtLeast(1f)
        for (index in 0 until bars) {
            val wave = if (running) {
                (0.35f + 0.65f * abs(sin(phase * 2f * Math.PI.toFloat() + index * 0.7f)))
            } else {
                0.22f
            }
            val energy = level.coerceAtLeast(0.12f)
            val half = min(maxHalf, (2.2f * density) + maxHalf * wave * energy)
            val x = paddingLeft + slot * index + slot / 2f
            canvas.drawLine(x, centerY - half, x, centerY + half, paint)
        }
    }
}
