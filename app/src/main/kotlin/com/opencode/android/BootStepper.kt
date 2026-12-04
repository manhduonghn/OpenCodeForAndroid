package com.opencode.android

import android.content.Context
import android.content.res.ColorStateList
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
 * turns those transitions into icons, colors and labels. That keeps the boot state machine out of
 * the activity without moving any of its network or install logic.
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

    /** Move to [stage] and repaint the rows with the current failure, if any. */
    fun show(stage: BootStage) {
        this.stage = stage
        stageLabel.setText(
            when (stage) {
                BootStage.ENVIRONMENT -> R.string.opencode_stage_runtime
                BootStage.SERVER -> R.string.opencode_stage_server
                BootStage.UI -> R.string.opencode_stage_ui
            },
        )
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
            icons[index].setImageResource(
                when (state) {
                    StepState.WAITING -> R.drawable.ic_step_pending
                    StepState.ACTIVE -> R.drawable.ic_step_active
                    StepState.DONE -> R.drawable.ic_step_done
                    StepState.ERROR -> R.drawable.ic_step_error
                },
            )
            val color = when (state) {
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
            icons[index].imageTintList = ColorStateList.valueOf(color)
            states[index].setText(
                when (state) {
                    StepState.WAITING -> R.string.opencode_boot_state_waiting
                    StepState.ACTIVE -> R.string.opencode_boot_state_active
                    StepState.DONE -> R.string.opencode_boot_state_done
                    StepState.ERROR -> R.string.opencode_boot_state_error
                },
            )
            states[index].setTextColor(color)
        }
    }
}
