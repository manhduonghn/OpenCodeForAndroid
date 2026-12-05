package com.opencode.android

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.ImageView
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.google.android.material.color.MaterialColors

/** The three stages of the native boot card, in the order the runtime walks them. */
internal enum class BootStage(val index: Int) {
    ENVIRONMENT(0),
    SERVER(1),
    UI(2),
}

/**
 * Renders the three-step boot stepper of the native status card.
 *
 * It owns only what the stepper itself needs: the current stage, the stage that failed (if any)
 * and the row views. The activity still decides *when* a stage starts or fails; this class only
 * turns those transitions into icons, colors, labels and a short animation. That keeps the boot
 * state machine out of the activity without moving any of its network or install logic.
 */
internal class BootStepper(
    private val context: Context,
    private val stageLabel: TextView,
    private val icons: List<ImageView>,
    private val states: List<TextView>,
) {

    private enum class StepState {
        WAITING,
        ACTIVE,
        DONE,
        ERROR,
    }

    private var stage = BootStage.ENVIRONMENT
    private var failure: BootStage? = null
    private var painted = false
    private val lastStates = arrayOfNulls<StepState>(icons.size)
    private val pulses = HashMap<Int, ObjectAnimator>()

    /** Move to [stage] and repaint the rows with the current failure, if any. */
    fun show(stage: BootStage) {
        val changed = !painted || this.stage != stage
        this.stage = stage
        stageLabel.setText(
            when (stage) {
                BootStage.ENVIRONMENT -> R.string.opencode_stage_runtime
                BootStage.SERVER -> R.string.opencode_stage_server
                BootStage.UI -> R.string.opencode_stage_ui
            },
        )
        if (changed) {
            stageLabel.animate().cancel()
            stageLabel.alpha = 0f
            stageLabel.translationY = -3f * context.resources.displayMetrics.density
            stageLabel.animate()
                .alpha(1f)
                .translationY(0f)
                .setDuration(220L)
                .setInterpolator(DecelerateInterpolator())
                .start()
        }
        render()
    }

    /** Mark [stage] as failed, which also makes it the current stage. */
    fun fail(stage: BootStage) {
        failure = stage
        show(stage)
    }

    /** Forget the previous failure; the next [show] paints every row as healthy again. */
    fun clearFailure() {
        failure = null
    }

    private fun render() {
        val failed = failure
        for (index in 0 until icons.size) {
            val state = when {
                failed != null && index == failed.index -> StepState.ERROR
                failed != null && index > failed.index -> StepState.WAITING
                index < stage.index -> StepState.DONE
                index == stage.index -> StepState.ACTIVE
                else -> StepState.WAITING
            }
            val changed = !painted || lastStates[index] != state
            lastStates[index] = state
            val color = colorFor(state)
            reinforceIcon(index, state, color, changed)
            states[index].setText(
                when (state) {
                    StepState.WAITING -> R.string.opencode_boot_state_waiting
                    StepState.ACTIVE -> R.string.opencode_boot_state_active
                    StepState.DONE -> R.string.opencode_boot_state_done
                    StepState.ERROR -> R.string.opencode_boot_state_error
                },
            )
            states[index].setTextColor(color)
            if (changed) {
                states[index].animate().cancel()
                states[index].alpha = 0f
                states[index].translationX = 6f * context.resources.displayMetrics.density
                states[index].animate()
                    .alpha(1f)
                    .translationX(0f)
                    .setDuration(200L)
                    .setInterpolator(DecelerateInterpolator())
                    .start()
            }
        }
        painted = true
    }

    private fun colorFor(state: StepState): Int = when (state) {
        StepState.WAITING -> MaterialColors.getColor(
            context,
            com.google.android.material.R.attr.colorOnSurfaceVariant,
            ContextCompat.getColor(context, R.color.oc_on_surface_variant),
        )
        StepState.ACTIVE -> MaterialColors.getColor(
            context,
            androidx.appcompat.R.attr.colorPrimary,
            ContextCompat.getColor(context, R.color.oc_primary),
        )
        StepState.DONE -> ContextCompat.getColor(context, R.color.oc_success)
        StepState.ERROR -> MaterialColors.getColor(
            context,
            androidx.appcompat.R.attr.colorError,
            ContextCompat.getColor(context, R.color.oc_error),
        )
    }

    /**
     * Swap the step icon and animate the change: a step that becomes active pops in and keeps a
     * soft breathing pulse until the next step takes over, while the other steps settle at rest.
     */
    private fun reinforceIcon(index: Int, state: StepState, color: Int, changed: Boolean) {
        val icon = icons[index]
        icon.setImageResource(
            when (state) {
                StepState.WAITING -> R.drawable.ic_step_pending
                StepState.ACTIVE -> R.drawable.ic_step_active
                StepState.DONE -> R.drawable.ic_step_done
                StepState.ERROR -> R.drawable.ic_step_error
            },
        )
        icon.imageTintList = ColorStateList.valueOf(color)
        if (changed) {
            icon.animate().cancel()
            icon.scaleX = 0.55f
            icon.scaleY = 0.55f
            icon.animate()
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(260L)
                .setInterpolator(OvershootInterpolator(1.4f))
                .start()
        }
        setPulse(index, state == StepState.ACTIVE)
    }

    private fun setPulse(index: Int, active: Boolean) {
        val current = pulses[index]
        if (active) {
            if (current != null && current.isStarted) return
            val icon = icons[index]
            val animator = ObjectAnimator.ofFloat(icon, View.ALPHA, 1f, 0.4f).apply {
                duration = 850L
                repeatMode = ValueAnimator.REVERSE
                repeatCount = ValueAnimator.INFINITE
                interpolator = DecelerateInterpolator()
                start()
            }
            pulses[index] = animator
        } else if (current != null) {
            current.cancel()
            pulses.remove(index)
            icons[index].alpha = 1f
        }
    }
}
