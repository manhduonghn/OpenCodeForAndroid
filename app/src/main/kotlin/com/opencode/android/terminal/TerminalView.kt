package com.opencode.android.terminal

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.Typeface
import android.os.Build
import android.text.InputType
import android.util.AttributeSet
import android.util.TypedValue
import android.view.ActionMode
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.Menu
import android.view.MenuItem
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import com.opencode.android.R
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.hypot

/** Colours for one terminal theme, as ARGB ints. [ansi] holds the 16 base colours. */
data class TerminalColors(
    val background: Int,
    val foreground: Int,
    val cursor: Int,
    val cursorText: Int,
    val ansi: IntArray,
) {
    /** The full 256-colour palette: the 16 theme colours, the 6x6x6 cube, then 24 greys. */
    val palette: IntArray = IntArray(256) { index ->
        when {
            index < 16 -> ansi[index]
            index < 232 -> {
                val cube = index - 16
                fun channel(value: Int) = if (value == 0) 0 else 55 + value * 40
                argb(channel(cube / 36), channel((cube / 6) % 6), channel(cube % 6))
            }
            else -> (8 + (index - 232) * 10).let { argb(it, it, it) }
        }
    }

    override fun equals(other: Any?): Boolean = other is TerminalColors &&
        background == other.background &&
        foreground == other.foreground &&
        cursor == other.cursor &&
        cursorText == other.cursorText &&
        ansi.contentEquals(other.ansi)

    override fun hashCode(): Int = (background * 31 + foreground) * 31 + ansi.contentHashCode()

    companion object {
        fun argb(red: Int, green: Int, blue: Int): Int =
            (0xFF shl 24) or (red shl 16) or (green shl 8) or blue
    }
}

/**
 * Draws a [TerminalSession] and turns touches, the soft keyboard and hardware
 * keys into input for it.
 *
 * The view never owns the shell: it attaches to a session, listens for repaints
 * and detaches without changing the process. Drawing happens under the
 * emulator lock because the reader thread appends output at the same time; the
 * lock is never held while writing to the PTY, so a full input buffer cannot
 * freeze the renderer.
 */
class TerminalView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {
    var session: TerminalSession? = null
        private set

    var colors: TerminalColors = TerminalColors(
        background = 0xFF1C1B1F.toInt(),
        foreground = 0xFFE6E1E5.toInt(),
        cursor = 0xFFD0BCFF.toInt(),
        cursorText = 0xFF381E72.toInt(),
        ansi = IntArray(16),
    )
        set(value) {
            if (field == value) return
            field = value
            session?.let { active ->
                synchronized(active.emulator) { applyQueryColors(active.emulator) }
            }
            invalidate()
        }

    /** Grid size in cells and pixels, reported whenever the view or the font size changes. */
    var onGridSize: ((rows: Int, cols: Int, widthPx: Int, heightPx: Int) -> Unit)? = null

    /** Modifiers latched on the extra-keys row; cleared through [onModifiersUsed] after one key. */
    var latchedModifiers: () -> KeyModifiers = { KeyModifiers.NONE }
    var onModifiersUsed: () -> Unit = {}
    var onFontSizeChange: ((Float) -> Unit)? = null
    var onPasteRequest: (() -> Unit)? = null
    var onCopyRequest: (() -> Unit)? = null

    /**
     * Called with the text of the selection when the user taps Copy in the
     * floating action mode. The view does not own the clipboard, so the screen
     * that hosts it can show the usual toast and follow the platform rules.
     */
    var onCopySelection: ((String) -> Unit)? = null

    private val density = resources.displayMetrics.density
    private val baseTypeface: Typeface = Typeface.MONOSPACE
    private val boldTypeface: Typeface = if (Build.VERSION.SDK_INT >= 28) {
        Typeface.create(baseTypeface, 700, false)
    } else {
        Typeface.create(baseTypeface, Typeface.BOLD)
    }
    private val italicTypeface: Typeface = if (Build.VERSION.SDK_INT >= 28) {
        Typeface.create(baseTypeface, 400, true)
    } else {
        Typeface.create(baseTypeface, Typeface.ITALIC)
    }
    private val boldItalicTypeface: Typeface = if (Build.VERSION.SDK_INT >= 28) {
        Typeface.create(baseTypeface, 700, true)
    } else {
        Typeface.create(baseTypeface, Typeface.BOLD_ITALIC)
    }

    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = baseTypeface }
    private val fillPaint = Paint()

    var fontSizeSp = 13f
        set(value) {
            val clamped = value.coerceIn(MIN_FONT_SP, MAX_FONT_SP)
            if (abs(field - clamped) < 0.01f) return
            field = clamped
            measureGlyphs()
            reportGrid()
            invalidate()
        }

    private var cellWidth = 0f
    private var lineHeight = 0
    private var baselineOffset = 0
    private var gridRows = 0
    private var gridCols = 0
    private val padding = (4 * density).toInt()

    /** Rows scrolled back into history; 0 shows the live screen. */
    private var scrollOffset = 0
    private var seenHistoryPushes = 0L
    private var scrollRemainder = 0f

    /**
     * A cell of the terminal content. The line is a content index rather than a
     * screen row: scrollback and the live screen share the numbering, so a
     * selection stays on the same text while output scrolls below it.
     */
    private data class Cell(val line: Int, val col: Int)

    /** Inclusive endpoints of the selection, in touch order. */
    private var selectionStart: Cell? = null
    private var selectionEnd: Cell? = null

    /** True while the tap that dismissed a selection is still down. */
    private var dismissingSelection = false

    /** Which end of the selection the current drag moves. */
    private enum class DragTarget { NONE, START, END }
    private var dragTarget = DragTarget.NONE
    private var selectionMode: ActionMode? = null
    private val selectionPaint = Paint()
    private val handleRadius = 9 * density
    private val handleHitRadius = 24 * density

    /** True while this view is registered with [session]. */
    private var listening = false

    /** Cursor and SGR-5 text are drawn during the visible half of the blink cycle. */
    private var blinkOn = true
    private var blinkScheduled = false

    /**
     * Set by the session's reader thread when output arrives. The next draw runs on the UI thread
     * and restarts the blink phase there, so the reader never touches view state directly.
     */
    @Volatile
    private var contentChanged = false

    /**
     * Toggles the blink phase. A delayed runnable is used instead of a frame animator so an idle
     * terminal only wakes up twice a second and never turns the cursor into a flickering fade.
     */
    private val blink = object : Runnable {
        override fun run() {
            if (!blinkScheduled) return
            blinkOn = !blinkOn
            invalidate()
            if (blinkScheduled) postDelayed(this, BLINK_INTERVAL_MS)
        }
    }

    private val repaint: () -> Unit = {
        // New output should always start with a visible cursor so typing never makes it vanish.
        contentChanged = true
        postInvalidateOnAnimation()
    }

    init {
        isFocusable = true
        isFocusableInTouchMode = true
        measureGlyphs()
        contentDescription = context.getString(R.string.opencode_terminal_view_description)
    }

    fun attach(next: TerminalSession?) {
        if (session === next) return
        endSelection()
        stopListening()
        session = next
        scrollOffset = 0
        if (next != null) {
            startListening(next)
            synchronized(next.emulator) {
                seenHistoryPushes = next.emulator.historyPushes
                applyQueryColors(next.emulator)
            }
            if (gridRows > 0) reportGrid()
        }
        invalidate()
    }

    private fun startListening(target: TerminalSession) {
        target.addListener(repaint)
        target.onBell = { post { performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP) } }
        listening = true
    }

    private fun stopListening() {
        if (!listening) return
        session?.removeListener(repaint)
        session?.onBell = null
        listening = false
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        val current = session
        if (current != null && !listening) {
            startListening(current)
            invalidate()
        }
        resetBlinkPhase()
    }

    override fun onDetachedFromWindow() {
        endSelection()
        stopListening()
        stopBlink()
        super.onDetachedFromWindow()
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        resetBlinkPhase()
        invalidate()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (isShown) {
            resetBlinkPhase()
            invalidate()
        } else {
            stopBlink()
        }
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility == VISIBLE && isShown) {
            resetBlinkPhase()
            invalidate()
        } else {
            stopBlink()
        }
    }

    // ---------------------------------------------------------------- blink

    /**
     * Resets the phase so the cursor is solid right after a keypress or an output burst, then
     * lets the blink timer take over again. Starting the timer here is harmless when the terminal
     * has no blinking cells: the next draw stops it.
     */
    private fun resetBlinkPhase() {
        blinkOn = true
        if (!blinkScheduled) return
        removeCallbacks(blink)
        postDelayed(blink, BLINK_INTERVAL_MS)
    }

    private fun startBlink() {
        if (blinkScheduled) return
        blinkScheduled = true
        blinkOn = true
        postDelayed(blink, BLINK_INTERVAL_MS)
    }

    private fun stopBlink() {
        if (!blinkScheduled) return
        blinkScheduled = false
        removeCallbacks(blink)
        // The frame that stopped the cycle may have been the hidden half; repaint once so a
        // steady cursor or blinking text cannot stay invisible until the next output.
        val wasHidden = !blinkOn
        blinkOn = true
        if (wasHidden) invalidate()
    }

    /**
     * Runs the blink timer only while something on screen actually blinks: a focused blinking
     * cursor, or at least one SGR-5 cell. A steady cursor or a plain transcript costs nothing.
     */
    private fun syncBlink(blinkingText: Boolean, emulator: TerminalEmulator) {
        val cursorBlinks = isShown &&
            hasFocus() &&
            hasWindowFocus() &&
            scrollOffset == 0 &&
            session?.running == true &&
            emulator.cursorVisible &&
            emulator.cursorBlink
        if (isShown && (cursorBlinks || blinkingText)) {
            startBlink()
        } else {
            stopBlink()
        }
    }

    private fun applyQueryColors(emulator: TerminalEmulator) {
        emulator.defaultForegroundRgb = colors.foreground and 0xFFFFFF
        emulator.defaultBackgroundRgb = colors.background and 0xFFFFFF
    }

    private fun measureGlyphs() {
        textPaint.textSize = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_SP,
            fontSizeSp,
            resources.displayMetrics,
        )
        textPaint.typeface = baseTypeface
        cellWidth = textPaint.measureText("M")
        val metrics = textPaint.fontMetricsInt
        lineHeight = (metrics.descent - metrics.ascent).coerceAtLeast(1)
        baselineOffset = -metrics.ascent
    }

    override fun onSizeChanged(width: Int, height: Int, oldWidth: Int, oldHeight: Int) {
        super.onSizeChanged(width, height, oldWidth, oldHeight)
        reportGrid()
    }

    private fun reportGrid() {
        if (width <= 0 || height <= 0 || cellWidth <= 0f) return
        val columns = floor((width - 2 * padding) / cellWidth).toInt().coerceAtLeast(4)
        val lines = ((height - 2 * padding) / lineHeight).coerceAtLeast(2)
        gridRows = lines
        gridCols = columns
        onGridSize?.invoke(lines, columns, width, height)
    }

    // ---------------------------------------------------------------- drawing

    override fun onDraw(canvas: Canvas) {
        val theme = colors
        val active = session
        if (active == null) {
            canvas.drawColor(theme.background)
            return
        }
        if (contentChanged) {
            contentChanged = false
            resetBlinkPhase()
        }
        val blinkingText = synchronized(active.emulator) {
            val blinking = drawScreen(canvas, active, theme)
            // Read the cursor flags under the same lock as the draw that used them.
            syncBlink(blinking, active.emulator)
            blinking
        }
    }

    /** Draws the screen and reports whether any visible cell uses the SGR-5 blink attribute. */
    private fun drawScreen(canvas: Canvas, active: TerminalSession, theme: TerminalColors): Boolean {
        val emulator = active.emulator
        val inverse = emulator.reverseVideo
        canvas.drawColor(if (inverse) theme.foreground else theme.background)
        var blinkingText = false

        // Keep the visible text still while output continues below the fold.
        if (scrollOffset > 0) {
            scrollOffset += (emulator.historyPushes - seenHistoryPushes).toInt()
        }
        seenHistoryPushes = emulator.historyPushes
        scrollOffset = scrollOffset.coerceIn(0, emulator.historySize)

        val cursorBlinks = emulator.cursorBlink && hasFocus() && hasWindowFocus()
        val showCursor = scrollOffset == 0 && emulator.cursorVisible && active.running &&
            (!cursorBlinks || blinkOn)
        val selection = normalizedSelection()
        val history = emulator.historySize
        for (line in 0 until emulator.rows) {
            val row = emulator.lineAt(line - scrollOffset) ?: continue
            val top = padding + line * lineHeight
            val cursor = if (showCursor && line == emulator.cursorRow) emulator.cursorCol else NO_CURSOR
            blinkingText = drawLine(
                canvas,
                row,
                top,
                emulator.cols,
                inverse,
                cursor,
                emulator.cursorShape,
            ) || blinkingText
            if (selection != null) {
                val contentLine = history + line - scrollOffset
                if (contentLine in selection.first.line..selection.last.line) {
                    val from = if (contentLine == selection.first.line) {
                        row.glyphStart(selection.first.col)
                    } else {
                        0
                    }
                    val to = if (contentLine == selection.last.line) {
                        selection.last.col + 1
                    } else {
                        row.size
                    }
                    drawSelection(canvas, top, from, minOf(to, row.size))
                }
            }
        }
        if (selection != null) drawHandles(canvas, emulator, selection)
        if (scrollOffset > 0) drawScrollIndicator(canvas, emulator)
        return blinkingText
    }

    private fun drawSelection(canvas: Canvas, top: Int, from: Int, to: Int) {
        if (to <= from) return
        selectionPaint.color = (colors.cursor and 0x00FFFFFF) or (0x55 shl 24)
        val left = padding + from * cellWidth
        val right = padding + to * cellWidth
        canvas.drawRect(left, top.toFloat(), right, (top + lineHeight).toFloat(), selectionPaint)
    }

    private fun drawHandles(canvas: Canvas, emulator: TerminalEmulator, selection: Selection) {
        drawHandle(canvas, handleCenter(selection, true, emulator))
        drawHandle(canvas, handleCenter(selection, false, emulator))
    }

    /** A round grab handle with a contrasting ring so it shows on any theme. */
    private fun drawHandle(canvas: Canvas, center: PointF?) {
        if (center == null) return
        fillPaint.color = colors.background
        canvas.drawCircle(center.x, center.y, handleRadius + 1.5f * density, fillPaint)
        fillPaint.color = colors.cursor
        canvas.drawCircle(center.x, center.y, handleRadius, fillPaint)
    }

    private fun resolveColor(index: Int, foreground: Boolean, inverse: Boolean): Int {
        val theme = colors
        return when {
            index == CellStyle.DEFAULT_FG -> if (inverse) theme.background else theme.foreground
            index == CellStyle.DEFAULT_BG -> if (inverse) theme.foreground else theme.background
            CellStyle.isTrueColor(index) -> (0xFF shl 24) or (index and 0xFFFFFF)
            index in 0..255 -> theme.palette[index]
            else -> if (foreground) theme.foreground else theme.background
        }
    }

    private val run = CharArray(1024)

    private fun drawLine(
        canvas: Canvas,
        row: TerminalRow,
        top: Int,
        columns: Int,
        inverse: Boolean,
        cursorColumn: Int,
        cursorShape: CursorShape,
    ): Boolean {
        val width = minOf(columns, row.size)
        val baseline = (top + baselineOffset).toFloat()
        var anyBlink = false
        var column = 0
        while (column < width) {
            val style = row.styles[column]
            val attributes = CellStyle.attrs(style)
            val blinking = attributes and CellStyle.BLINK != 0
            if (blinking) anyBlink = true
            var foreground = resolveColor(CellStyle.fg(style), foreground = true, inverse = inverse)
            var background = resolveColor(CellStyle.bg(style), foreground = false, inverse = inverse)
            if (attributes and CellStyle.INVERSE != 0) {
                val swap = foreground
                foreground = background
                background = swap
            }
            if (attributes and CellStyle.DIM != 0) {
                foreground = (foreground and 0x00FFFFFF) or (0x99 shl 24)
            }

            // One paint run shares a style. The cursor cell is always its own run
            // because its background and text colour can differ from the cell style.
            var end = column + 1
            if (column != cursorColumn) {
                while (
                    end < width &&
                    end != cursorColumn &&
                    row.styles[end] == style &&
                    end - column < run.size
                ) {
                    end++
                }
            }

            var plainAscii = true
            for (index in column until end) {
                val glyph = row.glyphs[index]
                if (glyph > 0x7E || glyph == TerminalEmulator.WIDE_TAIL) {
                    plainAscii = false
                    break
                }
            }

            val left = padding + column * cellWidth
            val right = padding + end * cellWidth
            val themeBackground = if (inverse) colors.foreground else colors.background
            if (background != themeBackground) {
                fillPaint.color = background
                canvas.drawRect(left, top.toFloat(), right, (top + lineHeight).toFloat(), fillPaint)
            }

            val cursorInRun = cursorColumn in column until end
            if (cursorInRun) {
                drawCursor(canvas, top, cursorColumn, cursorShape)
                if (hasFocus() && cursorShape == CursorShape.BLOCK) {
                    foreground = colors.cursorText
                }
            }

            val hidden = attributes and CellStyle.INVISIBLE != 0 || (blinking && !blinkOn)
            if (!hidden) {
                textPaint.color = foreground
                textPaint.typeface = typefaceFor(attributes)
                textPaint.isUnderlineText = attributes and CellStyle.UNDERLINE != 0
                textPaint.isStrikeThruText = attributes and CellStyle.STRIKE != 0
                if (plainAscii) {
                    drawAsciiRun(canvas, row, column, end, left, baseline)
                } else {
                    drawGlyphRun(canvas, row, column, end, baseline)
                }
                textPaint.isUnderlineText = false
                textPaint.isStrikeThruText = false
            }
            column = end
        }
        return anyBlink
    }

    private fun typefaceFor(attributes: Int): Typeface {
        val bold = attributes and CellStyle.BOLD != 0
        val italic = attributes and CellStyle.ITALIC != 0
        return when {
            bold && italic -> boldItalicTypeface
            bold -> boldTypeface
            italic -> italicTypeface
            else -> baseTypeface
        }
    }

    private fun drawAsciiRun(
        canvas: Canvas,
        row: TerminalRow,
        from: Int,
        to: Int,
        left: Float,
        baseline: Float,
    ) {
        var count = 0
        for (index in from until to) {
            val glyph = row.glyphs[index]
            run[count++] = if (glyph == 0) ' ' else glyph.toChar()
        }
        // Underlines and strike-throughs are meaningful on blank cells, text is not.
        if (textPaint.isUnderlineText || textPaint.isStrikeThruText || run.any { it != ' ' }) {
            canvas.drawText(run, 0, count, left, baseline, textPaint)
        }
    }

    private fun drawGlyphRun(
        canvas: Canvas,
        row: TerminalRow,
        from: Int,
        to: Int,
        baseline: Float,
    ) {
        for (index in from until to) {
            val glyph = row.glyphs[index]
            if (glyph == 0 || glyph == TerminalEmulator.WIDE_TAIL || glyph == ' '.code) continue
            val text = String(Character.toChars(glyph))
            val cells = if (index + 1 < row.size && row.glyphs[index + 1] == TerminalEmulator.WIDE_TAIL) 2 else 1
            val left = padding + index * cellWidth
            val room = cells * cellWidth
            val glyphWidth = textPaint.measureText(text)
            if (glyphWidth > room * 1.05f) {
                // A fallback font can be wider than the cells it owns. Squeeze it
                // rather than letting one glyph push the rest of the line aside.
                canvas.save()
                canvas.scale(room / glyphWidth, 1f, left, baseline)
                canvas.drawText(text, left, baseline, textPaint)
                canvas.restore()
            } else {
                canvas.drawText(text, left + (room - glyphWidth) / 2, baseline, textPaint)
            }
        }
    }

    private fun drawCursor(canvas: Canvas, top: Int, column: Int, shape: CursorShape) {
        val left = padding + column * cellWidth
        val right = left + cellWidth
        val bottom = (top + lineHeight).toFloat()
        fillPaint.color = colors.cursor
        when {
            !hasFocus() -> {
                fillPaint.style = Paint.Style.STROKE
                fillPaint.strokeWidth = density
                canvas.drawRect(
                    left + density / 2,
                    top + density / 2,
                    right - density / 2,
                    bottom - density / 2,
                    fillPaint,
                )
                fillPaint.style = Paint.Style.FILL
            }
            shape == CursorShape.BLOCK -> canvas.drawRect(left, top.toFloat(), right, bottom, fillPaint)
            shape == CursorShape.UNDERLINE -> {
                canvas.drawRect(left, top + lineHeight - 2 * density, right, bottom, fillPaint)
            }
            else -> canvas.drawRect(left, top.toFloat(), left + 2 * density, bottom, fillPaint)
        }
    }

    private fun drawScrollIndicator(canvas: Canvas, emulator: TerminalEmulator) {
        val total = emulator.historySize + emulator.rows
        val track = height - 2 * padding
        val thumb = (track * emulator.rows.toFloat() / total).coerceAtLeast(24 * density)
        val progress = (emulator.historySize - scrollOffset).toFloat() /
            emulator.historySize.coerceAtLeast(1)
        val y = padding + (track - thumb) * progress
        fillPaint.color = (colors.cursor and 0x00FFFFFF) or (0xAA shl 24)
        val right = width - 3 * density
        canvas.drawRoundRect(
            right - 3 * density,
            y,
            right,
            y + thumb,
            2 * density,
            2 * density,
            fillPaint,
        )
    }

    // ---------------------------------------------------------------- touch

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(event: MotionEvent): Boolean = true

        override fun onSingleTapUp(event: MotionEvent): Boolean {
            showKeyboard()
            sendClick(event)
            return true
        }

        override fun onScroll(
            first: MotionEvent?,
            last: MotionEvent,
            distanceX: Float,
            distanceY: Float,
        ): Boolean {
            if (scaling) return true
            scrollRemainder += distanceY
            val steps = (scrollRemainder / lineHeight).toInt()
            if (steps != 0) {
                scrollRemainder -= steps * lineHeight
                scroll(steps, last)
            }
            return true
        }

        override fun onLongPress(event: MotionEvent) {
            if (selectWordAt(event)) performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        }
    })

    private var scaling = false

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                scaling = true
                return true
            }

            override fun onScale(detector: ScaleGestureDetector): Boolean {
                fontSizeSp *= detector.scaleFactor
                onFontSizeChange?.invoke(fontSizeSp)
                return true
            }

            override fun onScaleEnd(detector: ScaleGestureDetector) {
                scaling = false
            }
        },
    )

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (dragTarget != DragTarget.NONE || hasSelection || dismissingSelection) {
            handleSelectionTouch(event)
            return true
        }
        scaleDetector.onTouchEvent(event)
        gestures.onTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
            scrollRemainder = 0f
        }
        return true
    }

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        val pointer = event.isFromSource(android.view.InputDevice.SOURCE_CLASS_POINTER)
        if (pointer && event.actionMasked == MotionEvent.ACTION_SCROLL) {
            val wheel = event.getAxisValue(MotionEvent.AXIS_VSCROLL)
            if (wheel != 0f) {
                scroll(if (wheel > 0) -3 else 3, event)
                return true
            }
        }
        return super.onGenericMotionEvent(event)
    }

    /** Positive [steps] scrolls towards newer output. */
    private fun scroll(steps: Int, event: MotionEvent) {
        val active = session ?: return
        val emulator = active.emulator
        val (alternate, mouse, cursorKeys) = synchronized(emulator) {
            Triple(
                emulator.isAltScreen,
                emulator.mouseMode != MouseMode.NONE,
                emulator.applicationCursorKeys,
            )
        }
        when {
            mouse -> {
                val (column, row) = cellAt(event)
                val button = if (steps < 0) 64 else 65
                repeat(abs(steps)) {
                    val report = synchronized(emulator) { emulator.mouseReport(button, column, row, true) }
                    report?.let(active::write)
                }
            }
            alternate -> {
                // A full-screen program without mouse support gets arrow keys,
                // which is what a wheel does in most terminal emulators.
                val key = if (steps < 0) TermKey.UP else TermKey.DOWN
                repeat(abs(steps)) {
                    active.write(KeyEncoder.key(key, KeyModifiers.NONE, cursorKeys))
                }
            }
            else -> {
                val maximum = synchronized(emulator) { emulator.historySize }
                scrollOffset = (scrollOffset - steps).coerceIn(0, maximum)
                invalidate()
            }
        }
    }

    private fun cellAt(event: MotionEvent): Pair<Int, Int> {
        val column = ((event.x - padding) / cellWidth).toInt()
            .coerceIn(0, (gridCols - 1).coerceAtLeast(0))
        val row = ((event.y - padding) / lineHeight).toInt()
            .coerceIn(0, (gridRows - 1).coerceAtLeast(0))
        return column to row
    }

    private fun sendClick(event: MotionEvent) {
        val active = session ?: return
        val (column, row) = cellAt(event)
        val emulator = active.emulator
        val press = synchronized(emulator) { emulator.mouseReport(0, column, row, true) } ?: return
        val release = synchronized(emulator) { emulator.mouseReport(0, column, row, false) }
        active.write(press)
        release?.let(active::write)
    }

    // ------------------------------------------------------------ selection

    private data class Selection(val first: Cell, val last: Cell)

    private val hasSelection: Boolean get() = selectionStart != null

    private fun normalizedSelection(): Selection? {
        val start = selectionStart ?: return null
        val end = selectionEnd ?: return null
        return if (start.line < end.line || (start.line == end.line && start.col <= end.col)) {
            Selection(start, end)
        } else {
            Selection(end, start)
        }
    }

    /** Long press: select the word under the finger and start the drag. */
    private fun selectWordAt(event: MotionEvent): Boolean {
        val active = session ?: return false
        val emulator = active.emulator
        val (column, row) = cellAt(event)
        val (line, word) = synchronized(emulator) {
            val lineRow = emulator.lineAt(row - scrollOffset) ?: return false
            val bounds = if (lineRow.hasTextAt(column)) {
                lineRow.wordBounds(column)
            } else {
                lineRow.textBounds() ?: return false
            }
            (emulator.historySize + row - scrollOffset) to bounds
        }
        selectionStart = Cell(line, word.first)
        selectionEnd = Cell(line, word.last)
        dragTarget = DragTarget.END
        dismissingSelection = false
        invalidate()
        startSelectionActionMode()
        return true
    }

    /** Drag a handle: move the chosen endpoint, scrolling at the view edges. */
    private fun dragSelection(event: MotionEvent) {
        val target = dragTarget
        if (target == DragTarget.NONE) return
        val active = session ?: return
        val emulator = active.emulator
        val rawRow = floor((event.y - padding) / lineHeight).toInt()
        val selected = synchronized(emulator) {
            val maximum = emulator.historySize
            when {
                rawRow < 0 -> scrollOffset = (scrollOffset + 1).coerceAtMost(maximum)
                rawRow >= gridRows && scrollOffset > 0 -> scrollOffset--
            }
            val (column, row) = cellAt(event)
            Cell(emulator.historySize + row - scrollOffset, column)
        }
        when (target) {
            DragTarget.START -> {
                selectionStart = selected
                // Keep the grabbed handle under the finger when the ends cross.
                if (selectionEnd?.let { compareCells(selected, it) > 0 } == true) {
                    dragTarget = DragTarget.END
                }
            }
            DragTarget.END -> {
                selectionEnd = selected
                if (selectionStart?.let { compareCells(selected, it) < 0 } == true) {
                    dragTarget = DragTarget.START
                }
            }
            DragTarget.NONE -> Unit
        }
        invalidate()
    }

    private fun compareCells(a: Cell, b: Cell): Int =
        if (a.line != b.line) a.line.compareTo(b.line) else a.col.compareTo(b.col)

    private fun handleSelectionTouch(event: MotionEvent) {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                // A handle always wins: it stays grabbable after the finger that
                // made the selection was lifted. Dragging from inside the
                // highlight moves the focus end, and a tap anywhere else ends
                // the selection instead of typing into the shell. The rest of a
                // dismissing gesture is swallowed so it cannot also click.
                val handle = handleAt(event)
                if (handle != DragTarget.NONE) {
                    dragTarget = handle
                } else {
                    val selection = normalizedSelection()
                    val cell = selectionCellAt(event)
                    if (selection != null && cell != null && contains(selection, cell)) {
                        dragTarget = DragTarget.END
                    } else {
                        endSelection()
                        dismissingSelection = true
                    }
                }
            }
            MotionEvent.ACTION_MOVE -> if (dragTarget != DragTarget.NONE) dragSelection(event)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                dragTarget = DragTarget.NONE
                dismissingSelection = false
                scrollRemainder = 0f
                invalidate()
                selectionMode?.invalidateContentRect()
            }
        }
    }

    /** Picks the endpoint handle under the finger, if any. */
    private fun handleAt(event: MotionEvent): DragTarget {
        val active = session ?: return DragTarget.NONE
        val selection = normalizedSelection() ?: return DragTarget.NONE
        val emulator = active.emulator
        val (start, end) = synchronized(emulator) {
            handleCenter(selection, true, emulator) to handleCenter(selection, false, emulator)
        }
        val startDistance = start?.let { hypot(event.x - it.x, event.y - it.y) } ?: Float.MAX_VALUE
        val endDistance = end?.let { hypot(event.x - it.x, event.y - it.y) } ?: Float.MAX_VALUE
        return when {
            minOf(startDistance, endDistance) > handleHitRadius -> DragTarget.NONE
            startDistance <= endDistance -> DragTarget.START
            else -> DragTarget.END
        }
    }

    /**
     * Screen position of a selection handle: the bottom outer corner of the
     * first or last selected cell. Null when that line is scrolled off screen.
     */
    private fun handleCenter(selection: Selection, start: Boolean, emulator: TerminalEmulator): PointF? {
        val contentLine = if (start) selection.first.line else selection.last.line
        val screenLine = contentLine - emulator.historySize + scrollOffset
        if (screenLine !in 0 until emulator.rows) return null
        val row = emulator.lineAt(screenLine - scrollOffset) ?: return null
        val column = if (start) {
            row.glyphStart(selection.first.col)
        } else {
            (selection.last.col + 1).coerceAtMost(row.size)
        }
        val maxX = (width - handleRadius).coerceAtLeast(handleRadius)
        val maxY = (height - 2 * handleRadius).coerceAtLeast(2 * handleRadius)
        return PointF(
            (padding + column * cellWidth).coerceIn(handleRadius, maxX),
            (padding + screenLine * lineHeight + lineHeight).toFloat()
                .coerceIn(2 * handleRadius, maxY),
        )
    }

    private fun selectionCellAt(event: MotionEvent): Cell? {
        val active = session ?: return null
        val (column, row) = cellAt(event)
        return synchronized(active.emulator) {
            Cell(active.emulator.historySize + row - scrollOffset, column)
        }
    }

    private fun contains(selection: Selection, cell: Cell): Boolean {
        if (cell.line < selection.first.line || cell.line > selection.last.line) return false
        val from = if (cell.line == selection.first.line) selection.first.col else 0
        val to = if (cell.line == selection.last.line) selection.last.col else Int.MAX_VALUE
        return cell.col in from..to
    }

    private fun startSelectionActionMode() {
        if (selectionMode != null) return
        selectionMode = startActionMode(selectionActionMode, ActionMode.TYPE_FLOATING)
    }

    /** Ends the selection and closes the floating Copy action. */
    private fun endSelection() {
        dragTarget = DragTarget.NONE
        dismissingSelection = false
        selectionStart = null
        selectionEnd = null
        val mode = selectionMode
        selectionMode = null
        mode?.finish()
        invalidate()
    }

    private fun copySelectedText() {
        val active = session ?: return
        val selection = normalizedSelection() ?: return
        val text = synchronized(active.emulator) {
            val history = active.emulator.historySize
            active.emulator.textInRange(
                selection.first.line - history,
                selection.first.col,
                selection.last.line - history,
                selection.last.col,
            )
        }
        onCopySelection?.invoke(text)
    }

    private val selectionActionMode = object : ActionMode.Callback2() {
        override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean {
            menu.add(Menu.NONE, COPY_ACTION, Menu.NONE, R.string.opencode_terminal_copy_selection)
                .setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM)
            return true
        }

        override fun onPrepareActionMode(mode: ActionMode, menu: Menu): Boolean = false

        override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean {
            if (item.itemId != COPY_ACTION) return false
            copySelectedText()
            mode.finish()
            return true
        }

        override fun onDestroyActionMode(mode: ActionMode) {
            if (selectionMode === mode) selectionMode = null
            dragTarget = DragTarget.NONE
            selectionStart = null
            selectionEnd = null
            invalidate()
        }

        /** Anchor the floating toolbar to the highlighted cells. */
        override fun onGetContentRect(mode: ActionMode, view: View, outRect: Rect) {
            val selection = normalizedSelection()
            if (selection == null) {
                outRect.set(0, 0, width, 0)
                return
            }
            val active = session
            val history = active?.let { synchronized(it.emulator) { it.emulator.historySize } } ?: 0
            val lastRow = (gridRows - 1).coerceAtLeast(0)
            val firstLine = (selection.first.line - history + scrollOffset).coerceIn(0, lastRow)
            val lastLine = (selection.last.line - history + scrollOffset).coerceIn(0, lastRow)
            val left = if (selection.first.line == selection.last.line) selection.first.col else 0
            val right = if (selection.first.line == selection.last.line) {
                selection.last.col + 1
            } else {
                gridCols
            }
            outRect.set(
                (padding + left * cellWidth).toInt(),
                padding + firstLine * lineHeight,
                (padding + right * cellWidth).toInt(),
                padding + (lastLine + 1) * lineHeight,
            )
        }
    }

    fun showKeyboard() {
        requestFocus()
        val manager = context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        manager.showSoftInput(this, InputMethodManager.SHOW_IMPLICIT)
    }

    /** Ends any text selection; called when the panel is hidden. */
    fun clearSelection() = endSelection()

    fun hideKeyboard() {
        val manager = context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        manager.hideSoftInputFromWindow(windowToken, 0)
    }

    override fun onFocusChanged(
        gainFocus: Boolean,
        direction: Int,
        previouslyFocusedRect: android.graphics.Rect?,
    ) {
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect)
        val active = session
        if (active != null && synchronized(active.emulator) { active.emulator.focusReporting }) {
            active.writeText(if (gainFocus) "\u001b[I" else "\u001b[O")
        }
        resetBlinkPhase()
        invalidate()
    }

    // ---------------------------------------------------------------- keyboard

    override fun onCheckIsTextEditor(): Boolean = true

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection {
        // A visible-password field keeps predictive text and autocorrection away
        // from a terminal, so every keystroke reaches the program immediately.
        outAttrs.inputType = InputType.TYPE_CLASS_TEXT or
            InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD or
            InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_FULLSCREEN or
            EditorInfo.IME_FLAG_NO_EXTRACT_UI or
            EditorInfo.IME_ACTION_NONE
        return object : BaseInputConnection(this, true) {
            override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
                super.commitText(text, newCursorPosition)
                flush()
                return true
            }

            override fun finishComposingText(): Boolean {
                super.finishComposingText()
                flush()
                return true
            }

            override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
                val content = editable
                if (content != null && content.isNotEmpty()) {
                    return super.deleteSurroundingText(beforeLength, afterLength)
                }
                // Gesture typing and some keyboards send deletions as text edits
                // instead of key events. Turn them into the keys the shell knows.
                repeat(beforeLength.coerceAtMost(64)) { sendKey(TermKey.BACKSPACE, KeyModifiers.NONE) }
                repeat(afterLength.coerceAtMost(64)) { sendKey(TermKey.DELETE, KeyModifiers.NONE) }
                return true
            }

            private fun flush() {
                val content = editable ?: return
                val text = content.toString()
                content.clear()
                if (text.isEmpty()) return
                var index = 0
                while (index < text.length) {
                    val codePoint = text.codePointAt(index)
                    index += Character.charCount(codePoint)
                    if (codePoint == '\n'.code) {
                        sendKey(TermKey.ENTER, KeyModifiers.NONE)
                    } else {
                        sendChar(codePoint, KeyModifiers.NONE)
                    }
                }
            }
        }
    }

    private fun sendKey(key: TermKey, base: KeyModifiers) {
        val active = session ?: return
        val latched = latchedModifiers()
        val modifiers = KeyModifiers(
            ctrl = base.ctrl || latched.ctrl,
            alt = base.alt || latched.alt,
            shift = base.shift || latched.shift,
        )
        val applicationCursor = synchronized(active.emulator) { active.emulator.applicationCursorKeys }
        active.write(KeyEncoder.key(key, modifiers, applicationCursor))
        if (latched.any) onModifiersUsed()
        jumpToLiveScreen()
    }

    private fun sendChar(codePoint: Int, base: KeyModifiers) {
        val active = session ?: return
        val latched = latchedModifiers()
        val modifiers = KeyModifiers(
            ctrl = base.ctrl || latched.ctrl,
            alt = base.alt || latched.alt,
            shift = false,
        )
        active.write(KeyEncoder.char(codePoint, modifiers))
        if (latched.any) onModifiersUsed()
        jumpToLiveScreen()
    }

    private fun jumpToLiveScreen() {
        if (scrollOffset == 0) return
        scrollOffset = 0
        invalidate()
    }

    /** Sends a key from the extra-keys row. */
    fun pressKey(key: TermKey) = sendKey(key, KeyModifiers.NONE)

    /** Sends a character from the extra-keys row, honouring latched Ctrl and Alt. */
    fun pressChar(codePoint: Int) = sendChar(codePoint, KeyModifiers.NONE)

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (session == null) return super.onKeyDown(keyCode, event)
        when (keyCode) {
            KeyEvent.KEYCODE_BACK,
            KeyEvent.KEYCODE_VOLUME_UP,
            KeyEvent.KEYCODE_VOLUME_DOWN,
            KeyEvent.KEYCODE_VOLUME_MUTE,
            KeyEvent.KEYCODE_HOME,
            KeyEvent.KEYCODE_POWER -> return super.onKeyDown(keyCode, event)
        }
        if (event.isCtrlPressed && event.isShiftPressed) {
            when (keyCode) {
                KeyEvent.KEYCODE_V -> {
                    onPasteRequest?.invoke()
                    return true
                }
                KeyEvent.KEYCODE_C -> {
                    if (hasSelection) copySelectedText() else onCopyRequest?.invoke()
                    return true
                }
            }
        }
        val modifiers = KeyModifiers(event.isCtrlPressed, event.isAltPressed, event.isShiftPressed)
        val special = when (keyCode) {
            KeyEvent.KEYCODE_DPAD_UP -> TermKey.UP
            KeyEvent.KEYCODE_DPAD_DOWN -> TermKey.DOWN
            KeyEvent.KEYCODE_DPAD_LEFT -> TermKey.LEFT
            KeyEvent.KEYCODE_DPAD_RIGHT -> TermKey.RIGHT
            KeyEvent.KEYCODE_MOVE_HOME -> TermKey.HOME
            KeyEvent.KEYCODE_MOVE_END -> TermKey.END
            KeyEvent.KEYCODE_PAGE_UP -> TermKey.PAGE_UP
            KeyEvent.KEYCODE_PAGE_DOWN -> TermKey.PAGE_DOWN
            KeyEvent.KEYCODE_INSERT -> TermKey.INSERT
            KeyEvent.KEYCODE_FORWARD_DEL -> TermKey.DELETE
            KeyEvent.KEYCODE_DEL -> TermKey.BACKSPACE
            KeyEvent.KEYCODE_ENTER,
            KeyEvent.KEYCODE_NUMPAD_ENTER,
            KeyEvent.KEYCODE_DPAD_CENTER -> TermKey.ENTER
            KeyEvent.KEYCODE_TAB -> TermKey.TAB
            KeyEvent.KEYCODE_ESCAPE -> TermKey.ESCAPE
            in KeyEvent.KEYCODE_F1..KeyEvent.KEYCODE_F12 ->
                TermKey.entries[TermKey.F1.ordinal + (keyCode - KeyEvent.KEYCODE_F1)]
            else -> null
        }
        if (special != null) {
            sendKey(special, modifiers)
            return true
        }
        // Ctrl and Alt are folded into the character by the encoder, so ask for
        // the unmodified key and apply the modifiers ourselves.
        val meta = event.metaState and
            (KeyEvent.META_CTRL_MASK or KeyEvent.META_ALT_MASK or KeyEvent.META_META_MASK).inv()
        val codePoint = event.getUnicodeChar(meta)
        if (codePoint == 0 || codePoint and KeyCharacterMap.COMBINING_ACCENT != 0) {
            return super.onKeyDown(keyCode, event)
        }
        sendChar(codePoint, modifiers)
        return true
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (session == null) return super.onKeyUp(keyCode, event)
        return when (keyCode) {
            KeyEvent.KEYCODE_BACK,
            KeyEvent.KEYCODE_VOLUME_UP,
            KeyEvent.KEYCODE_VOLUME_DOWN -> super.onKeyUp(keyCode, event)
            else -> true
        }
    }

    companion object {
        const val MIN_FONT_SP = 7f
        const val MAX_FONT_SP = 30f
        private const val NO_CURSOR = -1
        private const val COPY_ACTION = 1
        private const val BLINK_INTERVAL_MS = 530L
    }
}
