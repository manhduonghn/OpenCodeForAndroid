package com.opencode.android

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.method.LinkMovementMethod
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.graphics.Typeface
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.color.MaterialColors

/**
 * Small view helpers shared by the native chat and its adapter.
 *
 * Every colour is read from the Material theme, so the chat follows the Material You palette and
 * the day/night switch without a second stylesheet. The helpers only build plain Views: the
 * transcript never needs a WebView, which is the point of the native client.
 */
object ChatMarkdown {

    /**
     * Markdown to rich text for the chat transcript. The native renderer keeps headings, lists,
     * quotes, tables, inline code and links as real spans, so the result stays crisp in both
     * themes and never needs a WebView.
     */
    fun toSpanned(context: Context, markdown: String, color: Int): Spanned = try {
        ChatMarkdownRenderer.render(context, markdown, color)
    } catch (e: Exception) {
        // A surprising payload should still be readable rather than blank the transcript.
        SpannableStringBuilder(markdown).apply {
            if (isNotEmpty()) {
                setSpan(
                    ForegroundColorSpan(color),
                    0,
                    length,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                )
            }
        }
    }
}

object ChatUi {

    fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density + 0.5f).toInt()

    fun color(context: Context, attr: Int, fallback: Int = android.graphics.Color.GRAY): Int =
        MaterialColors.getColor(context, attr, fallback)

    /** Theme role colour; [attr] is a Material or AppCompat attribute id. */
    fun onSurface(context: Context): Int =
        color(context, com.google.android.material.R.attr.colorOnSurface)

    fun onSurfaceVariant(context: Context): Int =
        color(context, com.google.android.material.R.attr.colorOnSurfaceVariant)

    fun outline(context: Context): Int =
        color(context, com.google.android.material.R.attr.colorOutline)

    // colorPrimary and colorError live in AppCompat; colorSecondary comes from Material.
    fun primary(context: Context): Int =
        color(context, androidx.appcompat.R.attr.colorPrimary)

    fun secondary(context: Context): Int =
        color(context, com.google.android.material.R.attr.colorSecondary)

    fun primaryContainer(context: Context): Int =
        color(context, com.google.android.material.R.attr.colorPrimaryContainer)

    fun onPrimaryContainer(context: Context): Int =
        color(context, com.google.android.material.R.attr.colorOnPrimaryContainer)

    fun onPrimary(context: Context): Int =
        color(context, com.google.android.material.R.attr.colorOnPrimary)

    fun error(context: Context): Int =
        color(context, androidx.appcompat.R.attr.colorError)

    fun surfaceContainerLow(context: Context): Int =
        color(context, com.google.android.material.R.attr.colorSurfaceContainerLow)

    fun surfaceContainerHighest(context: Context): Int =
        color(context, com.google.android.material.R.attr.colorSurfaceContainerHighest)

    fun surfaceContainerHigh(context: Context): Int =
        color(context, com.google.android.material.R.attr.colorSurfaceContainerHigh)

    fun secondaryContainer(context: Context): Int =
        color(context, com.google.android.material.R.attr.colorSecondaryContainer)

    fun onSecondaryContainer(context: Context): Int =
        color(context, com.google.android.material.R.attr.colorOnSecondaryContainer)

    fun success(context: Context): Int =
        ContextCompat.getColor(context, R.color.oc_success)

    fun warning(context: Context): Int =
        ContextCompat.getColor(context, R.color.oc_warning)

    fun text(
        context: Context,
        value: CharSequence,
        sizeSp: Float = 15f,
        color: Int = onSurface(context),
        mono: Boolean = false,
    ): TextView = TextView(context).apply {
        text = value
        setTextColor(color)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
        if (mono) {
            typeface = android.graphics.Typeface.MONOSPACE
        }
        setLineSpacing(dp(context, 2).toFloat(), 1f)
    }

    fun label(context: Context, value: CharSequence, color: Int = onSurfaceVariant(context)): TextView =
        text(context, value, 11f, color).apply {
            letterSpacing = 0.04f
        }

    fun card(context: Context): MaterialCardView = MaterialCardView(context).apply {
        setCardElevation(0f)
        radius = dp(context, 16).toFloat()
        setCardBackgroundColor(surfaceContainerLow(context))
        strokeWidth = dp(context, 1)
        strokeColor = withAlpha(outline(context), 0x26)
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply {
            topMargin = dp(context, 6)
            bottomMargin = dp(context, 6)
            marginStart = dp(context, 2)
            marginEnd = dp(context, 2)
        }
    }

    fun iconBadge(context: Context, iconRes: Int, tint: Int, bg: Int): LinearLayout =
        LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER
            val size = dp(context, 28)
            layoutParams = LinearLayout.LayoutParams(size, size).apply {
                marginEnd = dp(context, 10)
            }
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                cornerRadius = dp(context, 9).toFloat()
                setColor(bg)
            }
            addView(android.widget.ImageView(context).apply {
                layoutParams = LinearLayout.LayoutParams(dp(context, 16), dp(context, 16))
                setImageResource(iconRes)
                setColorFilter(tint)
                scaleType = android.widget.ImageView.ScaleType.CENTER_INSIDE
            })
        }

    fun withAlpha(color: Int, alpha: Int): Int =
        android.graphics.Color.argb(alpha, android.graphics.Color.red(color), android.graphics.Color.green(color), android.graphics.Color.blue(color))

    fun button(
        context: Context,
        value: CharSequence,
        filled: Boolean = false,
    ): MaterialButton = MaterialButton(
        context,
        null,
        // `materialButtonStyle` is the filled button style declared by the Material theme; there is
        // no `materialButtonFilledStyle` attr.
        if (filled) com.google.android.material.R.attr.materialButtonStyle
        else com.google.android.material.R.attr.materialButtonOutlinedStyle,
    ).apply {
        text = value
        isAllCaps = false
        minimumWidth = 0
        setInsetTop(0)
        setInsetBottom(0)
        setPadding(dp(context, 12), dp(context, 6), dp(context, 12), dp(context, 6))
    }

    /**
     * Style a [MaterialButton] as a compact context chip. Outlined and fully rounded so it reads
     * as context, not as a primary action; the height stays under the 48dp touch target only
     * because the surrounding composer row gives the chip its own inset.
     */
    fun applyPill(context: Context, button: MaterialButton) {
        button.apply {
            isAllCaps = false
            minimumWidth = 0
            minWidth = 0
            minHeight = dp(context, 34)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setInsetTop(0)
            setInsetBottom(0)
            setInsetLeft(0)
            setInsetRight(0)
            setPadding(dp(context, 12), 0, dp(context, 12), 0)
            cornerRadius = dp(context, 17)
            strokeWidth = dp(context, 1)
            strokeColor = android.content.res.ColorStateList.valueOf(outline(context))
            backgroundTintList =
                android.content.res.ColorStateList.valueOf(android.graphics.Color.TRANSPARENT)
            setTextColor(onSurfaceVariant(context))
            setOnLongClickListener { false }
        }
    }

    fun row(context: Context, horizontal: Boolean = true): LinearLayout =
        LinearLayout(context).apply {
            orientation = if (horizontal) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
            gravity = android.view.Gravity.CENTER_VERTICAL
        }

    fun spacer(context: Context, heightDp: Int): View = View(context).apply {
        layoutParams = LinearLayout.LayoutParams(1, dp(context, heightDp))
    }

    fun weightSpacer(context: Context): View = View(context).apply {
        layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
    }

    fun markdown(
        context: Context,
        value: String,
        sizeSp: Float = 15f,
        color: Int = onSurface(context),
        streaming: Boolean = false,
        /**
         * Build the view on a class that can start or stop the streamed caret later. A transcript
         * block reused while a reply streams may become the tail (or stop being it) without being
         * recreated, and switching TextView classes after construction is not possible.
         */
        streamCapable: Boolean = false,
    ): TextView {
        val body = if (streaming || streamCapable) StreamingTextView(context) else TextView(context)
        body.text = ChatMarkdown.toSpanned(context, value, color)
        body.setTextColor(color)
        body.setLinkTextColor(primary(context))
        body.setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
        body.movementMethod = LinkMovementMethod.getInstance()
        body.setLineSpacing(dp(context, 4).toFloat(), 1.05f)
        body.breakStrategy = android.text.Layout.BREAK_STRATEGY_HIGH_QUALITY
        body.highlightColor = withAlpha(primary(context), 0x33)
        if (body is StreamingTextView) body.setStreaming(streaming)
        return body
    }

    fun code(context: Context, value: String): TextView = text(
        context,
        stripTerminalControl(value),
        12f,
        onSurfaceVariant(context),
        mono = true,
    ).apply {
        setTextIsSelectable(true)
        autoLinkMask = android.text.util.Linkify.WEB_URLS
        linksClickable = true
        setLinkTextColor(primary(context))
        setBackgroundColor(surfaceContainerHighest(context))
        setPadding(dp(context, 10), dp(context, 8), dp(context, 10), dp(context, 8))
    }

    /**
     * Tool output often carries SGR colour codes from the shell. They are meaningless in a
     * TextView (and render as stray glyphs), so drop CSI/OSC sequences before painting.
     */
    fun stripTerminalControl(value: String): String =
        value.replace(ansiOsc, "").replace(ansiCsi, "")

    private val ansiCsi = Regex("\u001B\\[[0-9;?]*[ -/]*[@-~]")
    private val ansiOsc = Regex("\u001B\\].*?(?:\u0007|\u001B\\\\)")

    /**
     * A unified diff with the lines coloured the way a code review reads them: additions green,
     * deletions red, hunk headers primary and context muted. One TextView keeps the card cheap
     * even when a patch is long.
     */
    fun diff(context: Context, patch: String): TextView {
        val body = SpannableStringBuilder()
        val added = success(context)
        val removed = error(context)
        val hunk = primary(context)
        val contextColor = onSurfaceVariant(context)
        patch.lineSequence().forEach { line ->
            val start = body.length
            body.append(line).append('\n')
            val color = when {
                line.startsWith("@@") -> hunk
                line.startsWith("+") -> added
                line.startsWith("-") -> removed
                else -> contextColor
            }
            body.setSpan(
                ForegroundColorSpan(color),
                start,
                body.length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
            if (line.startsWith("@@")) {
                body.setSpan(
                    StyleSpan(Typeface.BOLD),
                    start,
                    body.length,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                )
            }
        }
        return text(context, body, 12f, contextColor, mono = true).apply {
            setTextIsSelectable(true)
            setBackgroundColor(surfaceContainerHighest(context))
            setPadding(dp(context, 10), dp(context, 8), dp(context, 10), dp(context, 8))
        }
    }

    /** "+12 −3" for a unified diff, or an empty string when the patch has no changed lines. */
    fun diffStats(patch: String): String {
        var added = 0
        var removed = 0
        patch.lineSequence().forEach { line ->
            when {
                line.startsWith("+++") || line.startsWith("---") -> Unit
                line.startsWith("+") -> added++
                line.startsWith("-") -> removed++
            }
        }
        return when {
            added == 0 && removed == 0 -> ""
            removed == 0 -> "+$added"
            added == 0 -> "−$removed"
            else -> "+$added −$removed"
        }
    }

    fun copy(context: Context, label: String, value: String) {
        val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            ?: return
        manager.setPrimaryClip(ClipData.newPlainText(label, value))
    }
}
