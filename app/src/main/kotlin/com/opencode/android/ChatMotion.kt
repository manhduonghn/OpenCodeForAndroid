package com.opencode.android

import android.animation.ValueAnimator
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator

/**
 * Motion shared by the transcript's assistant surfaces.
 *
 * A streaming reply rebinds its row several times a second, so every animation here is short,
 * interruptible through the view's own `ViewPropertyAnimator`, and skipped when the system asks
 * apps to remove animations. Nothing here changes layout: only alpha, translation and scale move,
 * which keeps the RecyclerView from measuring the transcript again just to play an effect.
 */
internal object ChatMotion {

    /** False when the user turned on "Remove animations" in the accessibility settings. */
    fun enabled(): Boolean = ValueAnimator.areAnimatorsEnabled()

    /**
     * Fade a view in while it rises a few dp into place. Used for a fresh reply, the first
     * streamed paragraph and every completed paragraph that arrives after it. Calling it again
     * cancels the previous run, so a fast append never leaves a block half transparent.
     */
    fun enter(
        view: View,
        distanceDp: Float = 6f,
        durationMs: Long = 200L,
        delayMs: Long = 0L,
        fromScale: Float = 1f,
    ) {
        view.animate().cancel()
        if (!enabled() || durationMs <= 0L) {
            view.alpha = 1f
            view.translationY = 0f
            view.scaleX = 1f
            view.scaleY = 1f
            return
        }
        view.alpha = 0f
        view.translationY = distanceDp * view.resources.displayMetrics.density
        view.scaleX = fromScale
        view.scaleY = fromScale
        view.animate()
            .alpha(1f)
            .translationY(0f)
            .scaleX(1f)
            .scaleY(1f)
            .setStartDelay(delayMs)
            .setDuration(durationMs)
            .setInterpolator(DecelerateInterpolator())
            .start()
    }

    /**
     * A tiny overshoot for the assistant badge when its reply starts streaming or settles. The
     * badge is the only fixed element in the header, so it can move without reflowing the text.
     */
    fun pop(view: View, fromScale: Float = 0.86f, durationMs: Long = 260L) {
        view.animate().cancel()
        if (!enabled() || durationMs <= 0L) {
            view.scaleX = 1f
            view.scaleY = 1f
            return
        }
        view.scaleX = fromScale
        view.scaleY = fromScale
        view.animate()
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(durationMs)
            .setInterpolator(OvershootInterpolator(1.5f))
            .start()
    }
}
