package com.opencode.android

import android.view.View
import android.view.animation.DecelerateInterpolator

/**
 * Small, interruptible fade shared by the native full-screen overlays.
 *
 * The overlays are plain views above the native chat, so the animation only touches alpha and a
 * barely-there scale; it never detaches or reloads the screen below them. A panel that is already
 * fully visible is left alone, which keeps the repeated boot refreshes from flickering.
 */
internal object OverlayMotion {

    private const val REVEAL_MS = 200L
    private const val CONCEAL_MS = 140L
    private const val REVEAL_SCALE = 0.985f
    private const val CONCEAL_SCALE = 0.995f

    fun reveal(view: View) {
        view.animate().cancel()
        val wasVisible = view.visibility == View.VISIBLE
        view.visibility = View.VISIBLE
        if (wasVisible && view.alpha == 1f && view.scaleX == 1f && view.scaleY == 1f) return
        if (!wasVisible) {
            view.alpha = 0f
            view.scaleX = REVEAL_SCALE
            view.scaleY = REVEAL_SCALE
        }
        view.animate()
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(REVEAL_MS)
            .setInterpolator(DecelerateInterpolator())
            .start()
    }

    fun conceal(view: View) {
        view.animate().cancel()
        if (view.visibility != View.VISIBLE) return
        view.animate()
            .alpha(0f)
            .scaleX(CONCEAL_SCALE)
            .scaleY(CONCEAL_SCALE)
            .setDuration(CONCEAL_MS)
            .setInterpolator(DecelerateInterpolator())
            .withEndAction {
                // A reveal may have started again while the hide was running.
                if (view.alpha < 0.01f) {
                    view.visibility = View.GONE
                    view.alpha = 1f
                    view.scaleX = 1f
                    view.scaleY = 1f
                }
            }
            .start()
    }

    /**
     * Cross-fade two panes that share the same parent (the boot panel and the chat). Hiding first
     * means the incoming pane is never drawn underneath a still-opaque outgoing one.
     */
    fun swap(hide: View, show: View) {
        if (hide !== show) conceal(hide)
        reveal(show)
    }
}
