package com.opencode.android

import android.content.Context
import android.graphics.Typeface
import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.text.style.LeadingMarginSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StrikethroughSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import android.text.style.URLSpan

/**
 * Markdown -> [Spanned] for the native transcript.
 *
 * The HTML pipeline (`MarkdownRenderer.render` + `Html.fromHtml`) is fine for the editor preview,
 * but the chat needs tighter control: headings that actually grow, paragraphs with breathing room,
 * hanging list indents, a coloured quote rail, inline-code chips, clickable links and tables that
 * keep their columns. This renderer writes spans directly, so every one of those survives in a
 * single selectable-by-long-press TextView without a WebView.
 *
 * The parser is deliberately small. It follows the subset the server actually emits (headings,
 * paragraphs, lists, quotes, rules, fenced/inline code, links and pipe tables) instead of pulling a
 * full CommonMark dependency into the APK.
 */
object ChatMarkdownRenderer {

    private val fence = Regex("""^\s*(`{3,}|~{3,})\s*([\w+#.\-]*)""")
    private val heading = Regex("""^\s{0,3}(#{1,6})\s+(.*?)(?:\s+#+)?\s*$""")
    private val rule = Regex("""^\s{0,3}((\*\s*){3,}|(-\s*){3,}|(_\s*){3,})\s*$""")
    private val unordered = Regex("""^(\s*)[-*+]\s+(.*)$""")
    private val ordered = Regex("""^(\s*)(\d{1,9})[.)]\s+(.*)$""")
    private val taskItem = Regex("""^\[([ xX])]\s+(.*)$""")
    private val tableDivider = Regex("""^:?-{1,}:?$""")
    private val imageLink = Regex("""!\[([^\]]*)]\([^)]*\)""")
    private val inlineLink = Regex("""\[([^\]]*)]\([^)]*\)""")

    private const val SPAN = Spannable.SPAN_EXCLUSIVE_EXCLUSIVE

    /**
     * Tables are painted as a monospace grid. When the grid cannot fit a phone screen it is folded
     * into labelled rows instead of being cut or wrapped into an unreadable pattern.
     */
    private const val MAX_TABLE_COLUMNS = 3
    private const val MAX_TABLE_WIDTH = 38

    fun render(context: Context, markdown: String, color: Int): Spanned {
        val style = Style(
            context = context,
            text = color,
            muted = ChatUi.withAlpha(color, 0xB3),
            outline = ChatUi.withAlpha(color, 0x66),
            primary = ChatUi.primary(context),
            codeBackground = ChatUi.withAlpha(color, 0x16),
            codeText = color,
        )
        return render(markdown, style)
    }

    private fun render(markdown: String, style: Style): Spanned {
        val out = SpannableStringBuilder()
        val lines = markdown.replace("\r\n", "\n").replace('\r', '\n').split('\n')
        var index = 0
        while (index < lines.size) {
            val raw = lines[index]
            if (raw.isBlank()) {
                index++
                continue
            }

            val fenceMatch = fence.find(raw)
            if (fenceMatch != null) {
                index = appendFence(out, lines, index, fenceMatch, style)
                continue
            }

            val headingMatch = heading.find(raw)
            if (headingMatch != null) {
                appendHeading(out, headingMatch, style)
                index++
                continue
            }

            if (rule.matches(raw)) {
                appendRule(out, style)
                index++
                continue
            }

            if (raw.trimStart().startsWith(">")) {
                index = appendQuote(out, lines, index, style)
                continue
            }

            if (isTableStart(lines, index)) {
                index = appendTable(out, lines, index, style)
                continue
            }

            if (unordered.matches(raw) || ordered.matches(raw)) {
                index = appendList(out, lines, index, style)
                continue
            }

            index = appendParagraph(out, lines, index, style)
        }
        while (out.length > 0 && out[out.length - 1] == '\n') {
            out.delete(out.length - 1, out.length)
        }
        return out
    }

    // ------------------------------------------------------------------ blocks

    private fun appendHeading(out: SpannableStringBuilder, match: MatchResult, style: Style) {
        val level = match.groupValues[1].length
        val value = match.groupValues[2].trim()
        if (value.isEmpty()) return
        gap(out)
        val start = out.length
        renderInline(out, value, style, style.text)
        val end = out.length
        if (end > start) {
            out.setSpan(StyleSpan(Typeface.BOLD), start, end, SPAN)
            val scale = when (level) {
                1 -> 1.55f
                2 -> 1.38f
                3 -> 1.24f
                4 -> 1.14f
                5 -> 1.06f
                else -> 1f
            }
            if (scale != 1f) out.setSpan(RelativeSizeSpan(scale), start, end, SPAN)
        }
    }

    private fun appendParagraph(
        out: SpannableStringBuilder,
        lines: List<String>,
        start: Int,
        style: Style,
    ): Int {
        val text = StringBuilder()
        var index = start
        var previousHardBreak = false
        while (index < lines.size) {
            val line = lines[index]
            if (line.isBlank()) break
            if (index > start && startsBlock(lines, index)) break
            if (text.isNotEmpty()) text.append(if (previousHardBreak) '\n' else ' ')
            val hardBreak = line.endsWith("  ") || line.trimEnd().endsWith("\\")
            val value = if (line.trimEnd().endsWith("\\")) {
                line.trimEnd().dropLast(1).trim()
            } else {
                line.trim()
            }
            text.append(value)
            previousHardBreak = hardBreak
            index++
        }
        if (text.isNotBlank()) {
            gap(out)
            renderInline(out, text.toString(), style, style.text)
        }
        return index
    }

    private fun appendQuote(
        out: SpannableStringBuilder,
        lines: List<String>,
        start: Int,
        style: Style,
    ): Int {
        gap(out)
        var index = start
        while (index < lines.size) {
            val raw = lines[index]
            val trimmed = raw.trimStart()
            if (!trimmed.startsWith(">")) break
            var content = trimmed.removePrefix(">")
            if (content.startsWith(" ")) content = content.removePrefix(" ")
            if (content.isNotBlank()) {
                val lineStart = out.length
                appendStyled(out, "▎ ", style.outline)
                renderInline(out, content, style, style.muted)
                out.append('\n')
                out.setSpan(LeadingMarginSpan.Standard(0, style.dp(14)), lineStart, out.length, SPAN)
            }
            index++
        }
        return index
    }

    private fun appendRule(out: SpannableStringBuilder, style: Style) {
        gap(out)
        val start = out.length
        out.append("─".repeat(28))
        out.setSpan(ForegroundColorSpan(style.outline), start, out.length, SPAN)
    }

    private fun appendList(
        out: SpannableStringBuilder,
        lines: List<String>,
        start: Int,
        style: Style,
    ): Int {
        gap(out)
        val baseIndent = leadingSpaces(lines[start])
        val counters = IntArray(6) { 1 }
        var index = start
        while (index < lines.size) {
            val raw = lines[index]
            if (raw.isBlank()) {
                // A blank line between two items is still the same list; keep going only when the
                // next non-blank line is another list item at this level.
                var look = index
                while (look < lines.size && lines[look].isBlank()) look++
                if (look < lines.size &&
                    (unordered.matches(lines[look]) || ordered.matches(lines[look])) &&
                    leadingSpaces(lines[look]) >= baseIndent
                ) {
                    index = look
                    continue
                }
                break
            }

            val bulletMatch = unordered.find(raw)
            val orderedMatch = ordered.find(raw)
            if (bulletMatch == null && orderedMatch == null) break
            val indent = leadingSpaces(raw)
            if (indent < baseIndent) break
            val depth = ((indent - baseIndent) / 2).coerceIn(0, 5)
            for (level in depth + 1 until counters.size) counters[level] = 1

            var content = if (bulletMatch != null) {
                bulletMatch.groupValues[2]
            } else {
                orderedMatch!!.groupValues[3]
            }

            if (orderedMatch != null && depth == 0 && index == start) {
                counters[0] = orderedMatch.groupValues[2].toIntOrNull() ?: 1
            }

            val task = taskItem.find(content)
            val marker: String
            val markerColor: Int
            if (task != null) {
                marker = if (task.groupValues[1].isBlank()) "☐" else "☑"
                markerColor = if (task.groupValues[1].isBlank()) style.muted else style.primary
                content = task.groupValues[2]
                if (orderedMatch != null) counters[depth]++
            } else if (orderedMatch != null) {
                marker = "${counters[depth]}."
                counters[depth]++
                markerColor = style.muted
            } else {
                marker = if (depth == 0) "•" else "◦"
                markerColor = style.primary
            }

            // Markdown wraps long items over indented continuation lines. Fold them into the item
            // so the hanging indent can align the whole paragraph.
            var look = index + 1
            val body = StringBuilder(content)
            while (look < lines.size) {
                val next = lines[look]
                if (next.isBlank()) break
                if (unordered.matches(next) || ordered.matches(next)) break
                if (leadingSpaces(next) > indent) {
                    body.append(' ').append(next.trim())
                    look++
                } else {
                    break
                }
            }

            val lineStart = out.length
            appendStyled(out, marker, markerColor)
            out.append(' ')
            renderInline(out, body.toString(), style, style.text)
            out.append('\n')
            val first = style.dp(4) + depth * style.dp(14)
            val rest = first + style.dp(14)
            out.setSpan(LeadingMarginSpan.Standard(first, rest), lineStart, out.length, SPAN)
            index = look
        }
        return index
    }

    private fun appendFence(
        out: SpannableStringBuilder,
        lines: List<String>,
        start: Int,
        match: MatchResult,
        style: Style,
    ): Int {
        val marker = match.groupValues[1]
        val language = match.groupValues[2]
        var index = start + 1
        val code = StringBuilder()
        while (index < lines.size) {
            val closing = lines[index].trim()
            if (closing.length >= marker.length && closing.all { it == marker[0] }) {
                index++
                break
            }
            if (code.isNotEmpty()) code.append('\n')
            code.append(lines[index])
            index++
        }

        gap(out)
        if (language.isNotBlank()) {
            appendStyled(out, language, style.muted)
            out.append('\n')
        }
        val body = code.toString()
        if (body.isNotEmpty()) {
            val bodyStart = out.length
            out.append(body)
            val bodyEnd = out.length
            out.setSpan(TypefaceSpan("monospace"), bodyStart, bodyEnd, SPAN)
            out.setSpan(RelativeSizeSpan(0.9f), bodyStart, bodyEnd, SPAN)
            out.setSpan(ForegroundColorSpan(style.codeText), bodyStart, bodyEnd, SPAN)
            out.setSpan(BackgroundColorSpan(style.codeBackground), bodyStart, bodyEnd, SPAN)
            out.setSpan(LeadingMarginSpan.Standard(style.dp(8), style.dp(8)), bodyStart, bodyEnd, SPAN)
        }
        return index
    }

    // ------------------------------------------------------------------ tables

    private fun isTableStart(lines: List<String>, index: Int): Boolean {
        if (index + 1 >= lines.size) return false
        val header = lines[index]
        if (!header.contains('|')) return false
        val divider = lines[index + 1]
        if (!divider.contains('|') && !divider.contains('-')) return false
        val headerCells = splitRow(header)
        val cells = splitRow(divider)
        // GFM requires the delimiter row to describe exactly the header's columns. Anything else
        // (for example a "---" setext underline) is not a table.
        return headerCells.size > 1 && cells.size == headerCells.size &&
            cells.all { tableDivider.matches(it.trim()) }
    }

    private fun appendTable(
        out: SpannableStringBuilder,
        lines: List<String>,
        start: Int,
        style: Style,
    ): Int {
        val header = splitRow(lines[start])
        val divider = splitRow(lines[start + 1])
        val columns = maxOf(
            header.size,
            divider.size,
            lines.asSequence()
                .drop(start + 2)
                .takeWhile { it.isNotBlank() && it.contains('|') }
                .map { splitRow(it).size }
                .maxOrNull() ?: 0,
        )
        val aligns = List(columns) { column ->
            val cell = divider.getOrElse(column) { "" }.trim()
            when {
                cell.startsWith(":") && cell.endsWith(":") -> Align.CENTER
                cell.endsWith(":") -> Align.RIGHT
                else -> Align.LEFT
            }
        }

        val rows = ArrayList<List<String>>()
        var index = start + 2
        while (index < lines.size) {
            val line = lines[index]
            if (line.isBlank() || !line.contains('|')) break
            rows += splitRow(line)
            index++
        }

        val widths = IntArray(columns)
        fun fit(row: List<String>): List<String> = List(columns) { row.getOrElse(it) { "" } }
        for (row in listOf(header) + rows) {
            fit(row).forEachIndexed { column, cell ->
                widths[column] = maxOf(widths[column], displayWidth(stripInline(cell)))
            }
        }

        gap(out)
        if (columns > MAX_TABLE_COLUMNS ||
            widths.sum() + (columns - 1) * 3 > MAX_TABLE_WIDTH
        ) {
            appendStackedTable(out, fit(header), rows.map { fit(it) }, style)
            return index
        }
        val tableStart = out.length
        appendTableLine(out, fit(header), widths, aligns, header = true, style = style)
        appendTableDivider(out, widths, style)
        rows.forEach { row -> appendTableLine(out, fit(row), widths, aligns, header = false, style = style) }
        val tableEnd = out.length
        if (tableEnd > tableStart) {
            out.setSpan(TypefaceSpan("monospace"), tableStart, tableEnd, SPAN)
            out.setSpan(RelativeSizeSpan(0.9f), tableStart, tableEnd, SPAN)
        }
        return index
    }

    /**
     * A wide table cannot keep its columns on a phone. Folding each row into "Header: value" lines
     * keeps every value readable, where shrinking or truncating the grid would hide it.
     */
    private fun appendStackedTable(
        out: SpannableStringBuilder,
        header: List<String>,
        rows: List<List<String>>,
        style: Style,
    ) {
        rows.forEachIndexed { rowIndex, cells ->
            if (rowIndex > 0) out.append('\n')
            cells.forEachIndexed { column, cell ->
                if (cell.isNotBlank()) {
                    val label = stripInline(header.getOrElse(column) { "" })
                    val lineStart = out.length
                    if (label.isNotBlank()) {
                        appendStyled(out, "$label: ", style.muted, bold = true)
                    }
                    renderInline(out, cell, style, style.text)
                    out.append('\n')
                    out.setSpan(
                        LeadingMarginSpan.Standard(0, style.dp(10)),
                        lineStart,
                        out.length,
                        SPAN,
                    )
                }
            }
        }
    }

    private fun appendTableLine(
        out: SpannableStringBuilder,
        cells: List<String>,
        widths: IntArray,
        aligns: List<Align>,
        header: Boolean,
        style: Style,
    ) {
        val value = cells.mapIndexed { column, cell ->
            padCell(
                stripInline(cell),
                widths[column],
                aligns.getOrElse(column) { Align.LEFT },
            )
        }.joinToString(" │ ")
        val lineStart = out.length
        out.append(value)
        val lineEnd = out.length
        if (lineEnd > lineStart) {
            out.setSpan(
                ForegroundColorSpan(if (header) style.text else style.muted),
                lineStart,
                lineEnd,
                SPAN,
            )
            if (header) out.setSpan(StyleSpan(Typeface.BOLD), lineStart, lineEnd, SPAN)
        }
        out.append('\n')
    }

    private fun appendTableDivider(out: SpannableStringBuilder, widths: IntArray, style: Style) {
        val lineStart = out.length
        out.append(widths.joinToString("─┼─") { "─".repeat(it.coerceAtLeast(1)) })
        out.setSpan(ForegroundColorSpan(style.outline), lineStart, out.length, SPAN)
        out.append('\n')
    }

    private fun splitRow(line: String): List<String> {
        var value = line.trim()
        if (value.startsWith("|")) value = value.substring(1)
        if (value.endsWith("|")) value = value.dropLast(1)
        return value.split('|').map { it.trim() }
    }

    private fun stripInline(value: String): String =
        value.replace(imageLink) { it.groupValues[1] }
            .replace(inlineLink) { it.groupValues[1] }
            .replace("**", "")
            .replace("__", "")
            .replace("~~", "")
            .replace("`", "")

    private fun padCell(cell: String, width: Int, align: Align): String {
        val fitted = fittingCell(cell, width)
        val missing = (width - displayWidth(fitted)).coerceAtLeast(0)
        return when (align) {
            Align.RIGHT -> " ".repeat(missing) + fitted
            Align.CENTER -> {
                val left = missing / 2
                " ".repeat(left) + fitted + " ".repeat(missing - left)
            }
            Align.LEFT -> fitted + " ".repeat(missing)
        }
    }

    private fun fittingCell(cell: String, width: Int): String {
        if (displayWidth(cell) <= width) return cell
        if (width <= 1) return ""
        val out = StringBuilder()
        var used = 0
        var index = 0
        while (index < cell.length) {
            val codePoint = cell.codePointAt(index)
            val cellWidth = if (isWide(codePoint)) 2 else 1
            if (used + cellWidth > width - 1) break
            out.appendCodePoint(codePoint)
            used += cellWidth
            index += Character.charCount(codePoint)
        }
        out.append('…')
        return out.toString()
    }

    private enum class Align { LEFT, CENTER, RIGHT }

    private fun displayWidth(value: String): Int {
        var width = 0
        var index = 0
        while (index < value.length) {
            val codePoint = value.codePointAt(index)
            width += if (isWide(codePoint)) 2 else 1
            index += Character.charCount(codePoint)
        }
        return width
    }

    private fun isWide(codePoint: Int): Boolean =
        codePoint in 0x1100..0x115F ||
            codePoint in 0x2E80..0xA4CF ||
            codePoint in 0xAC00..0xD7A3 ||
            codePoint in 0xF900..0xFAFF ||
            codePoint in 0xFE30..0xFE4F ||
            codePoint in 0xFF00..0xFF60 ||
            codePoint in 0xFFE0..0xFFE6 ||
            codePoint in 0x1F300..0x1FAFF

    // ------------------------------------------------------------------ inline

    private fun renderInline(
        out: SpannableStringBuilder,
        text: String,
        style: Style,
        color: Int,
        bold: Boolean = false,
        italic: Boolean = false,
        strike: Boolean = false,
        depth: Int = 0,
    ) {
        // Guard against pathological nesting in model output: beyond a few levels treat the rest
        // as plain text instead of growing the stack.
        if (depth > 8) {
            appendStyled(out, text, color, bold, italic, strike)
            return
        }
        var index = 0
        val plain = StringBuilder()

        fun flush() {
            if (plain.isEmpty()) return
            appendStyled(out, plain.toString(), color, bold, italic, strike)
            plain.setLength(0)
        }

        while (index < text.length) {
            val char = text[index]
            when {
                char == '\\' && index + 1 < text.length -> {
                    plain.append(text[index + 1])
                    index += 2
                }

                char == '`' -> {
                    val end = text.indexOf('`', index + 1)
                    if (end < 0) {
                        plain.append('`')
                        index++
                    } else {
                        flush()
                        appendCode(out, text.substring(index + 1, end), style)
                        index = end + 1
                    }
                }

                text.startsWith("![", index) -> {
                    val parsed = parseLink(text, index + 1)
                    if (parsed == null) {
                        plain.append("![")
                        index += 2
                    } else {
                        flush()
                        appendStyled(out, parsed.label.ifEmpty { "ảnh" }, style.muted, italic = true)
                        index = parsed.end
                    }
                }

                char == '[' -> {
                    val parsed = parseLink(text, index)
                    if (parsed == null) {
                        plain.append('[')
                        index++
                    } else {
                        flush()
                        val labelStart = out.length
                        renderInline(out, parsed.label, style, color, bold, italic, strike, depth + 1)
                        if (EditorProtocol.isSafeLink(parsed.url) && out.length > labelStart) {
                            out.setSpan(URLSpan(parsed.url), labelStart, out.length, SPAN)
                        }
                        index = parsed.end
                    }
                }

                text.startsWith("***", index) -> {
                    val end = text.indexOf("***", index + 3)
                    if (end < 0) {
                        plain.append("***")
                        index += 3
                    } else {
                        flush()
                        renderInline(
                            out,
                            text.substring(index + 3, end),
                            style,
                            color,
                            bold = true,
                            italic = true,
                            strike = strike,
                            depth = depth + 1,
                        )
                        index = end + 3
                    }
                }

                text.startsWith("**", index) -> {
                    val end = text.indexOf("**", index + 2)
                    if (end < 0) {
                        plain.append("**")
                        index += 2
                    } else {
                        flush()
                        renderInline(
                            out,
                            text.substring(index + 2, end),
                            style,
                            color,
                            bold = true,
                            italic = italic,
                            strike = strike,
                            depth = depth + 1,
                        )
                        index = end + 2
                    }
                }

                text.startsWith("__", index) -> {
                    val end = text.indexOf("__", index + 2)
                    if (end < 0) {
                        plain.append("__")
                        index += 2
                    } else {
                        flush()
                        renderInline(
                            out,
                            text.substring(index + 2, end),
                            style,
                            color,
                            bold = true,
                            italic = italic,
                            strike = strike,
                            depth = depth + 1,
                        )
                        index = end + 2
                    }
                }

                text.startsWith("~~", index) -> {
                    val end = text.indexOf("~~", index + 2)
                    if (end < 0) {
                        plain.append("~~")
                        index += 2
                    } else {
                        flush()
                        renderInline(
                            out,
                            text.substring(index + 2, end),
                            style,
                            color,
                            bold,
                            italic,
                            strike = true,
                            depth = depth + 1,
                        )
                        index = end + 2
                    }
                }

                char == '*' && index + 1 < text.length && !text[index + 1].isWhitespace() -> {
                    val end = text.indexOf('*', index + 1)
                    if (end < 0 || end == index + 1 || text[end - 1].isWhitespace()) {
                        plain.append('*')
                        index++
                    } else {
                        flush()
                        renderInline(
                            out,
                            text.substring(index + 1, end),
                            style,
                            color,
                            bold,
                            italic = true,
                            strike = strike,
                            depth = depth + 1,
                        )
                        index = end + 1
                    }
                }

                char == '_' && isWordBoundary(text, index) -> {
                    val end = text.indexOf('_', index + 1)
                    if (end < 0) {
                        plain.append('_')
                        index++
                    } else {
                        flush()
                        renderInline(
                            out,
                            text.substring(index + 1, end),
                            style,
                            color,
                            bold,
                            italic = true,
                            strike = strike,
                            depth = depth + 1,
                        )
                        index = end + 1
                    }
                }

                isAutolinkStart(text, index) -> {
                    val end = autolinkEnd(text, index)
                    if (end <= index) {
                        plain.append(char)
                        index++
                    } else {
                        flush()
                        val url = text.substring(index, end)
                        val start = out.length
                        appendStyled(out, url, style.primary)
                        out.setSpan(URLSpan(url), start, out.length, SPAN)
                        index = end
                    }
                }

                else -> {
                    plain.append(char)
                    index++
                }
            }
        }
        flush()
    }

    private fun appendCode(out: SpannableStringBuilder, value: String, style: Style) {
        if (value.isEmpty()) return
        val start = out.length
        out.append(value)
        val end = out.length
        out.setSpan(TypefaceSpan("monospace"), start, end, SPAN)
        out.setSpan(BackgroundColorSpan(style.codeBackground), start, end, SPAN)
        out.setSpan(ForegroundColorSpan(style.codeText), start, end, SPAN)
    }

    private fun appendStyled(
        out: SpannableStringBuilder,
        value: String,
        color: Int,
        bold: Boolean = false,
        italic: Boolean = false,
        strike: Boolean = false,
    ) {
        if (value.isEmpty()) return
        val text = decodeEntities(value)
        val start = out.length
        out.append(text)
        val end = out.length
        out.setSpan(ForegroundColorSpan(color), start, end, SPAN)
        if (bold) out.setSpan(StyleSpan(Typeface.BOLD), start, end, SPAN)
        if (italic) out.setSpan(StyleSpan(Typeface.ITALIC), start, end, SPAN)
        if (strike) out.setSpan(StrikethroughSpan(), start, end, SPAN)
    }

    private fun decodeEntities(value: String): String {
        if (!value.contains('&')) return value
        return value
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&apos;", "'")
            .replace("&nbsp;", "\u00A0")
            .replace("&amp;", "&")
    }

    private data class ParsedLink(val label: String, val url: String, val end: Int)

    private fun parseLink(text: String, start: Int): ParsedLink? {
        if (start >= text.length || text[start] != '[') return null
        var index = start + 1
        var depth = 0
        while (index < text.length) {
            when (text[index]) {
                '[' -> depth++
                ']' -> {
                    if (depth == 0) break
                    depth--
                }
            }
            index++
        }
        if (index >= text.length || text[index] != ']') return null
        val label = text.substring(start + 1, index)
        if (index + 1 >= text.length || text[index + 1] != '(') return null
        var end = index + 2
        var parens = 1
        while (end < text.length) {
            when (text[end]) {
                '(' -> parens++
                ')' -> {
                    parens--
                    if (parens == 0) break
                }
            }
            end++
        }
        if (end >= text.length) return null
        val url = text.substring(index + 2, end).trim().substringBefore(' ')
        return ParsedLink(label, url, end + 1)
    }

    private fun isAutolinkStart(text: String, index: Int): Boolean {
        val before = if (index > 0) text[index - 1] else ' '
        if (before.isLetterOrDigit()) return false
        return text.startsWith("http://", index) || text.startsWith("https://", index)
    }

    private fun autolinkEnd(text: String, start: Int): Int {
        var end = start
        while (end < text.length && !text[end].isWhitespace() &&
            text[end] != '<' && text[end] != '>'
        ) {
            end++
        }
        while (end > start && text[end - 1] in ".,;:!?)]}\"'") end--
        return end
    }

    private fun isWordBoundary(text: String, index: Int): Boolean {
        val before = if (index > 0) text[index - 1] else ' '
        val after = if (index + 1 < text.length) text[index + 1] else ' '
        return !before.isLetterOrDigit() && !after.isLetterOrDigit()
    }

    // ------------------------------------------------------------------ helpers

    private fun startsBlock(lines: List<String>, index: Int): Boolean {
        val raw = lines[index]
        return fence.find(raw) != null ||
            heading.find(raw) != null ||
            rule.matches(raw) ||
            raw.trimStart().startsWith(">") ||
            unordered.matches(raw) ||
            ordered.matches(raw) ||
            isTableStart(lines, index)
    }

    private fun leadingSpaces(line: String): Int {
        var count = 0
        for (char in line) {
            when (char) {
                ' ' -> count++
                '\t' -> count += 4
                else -> return count
            }
        }
        return count
    }

    private fun gap(out: SpannableStringBuilder) {
        if (out.isEmpty()) return
        var trailing = 0
        var index = out.length - 1
        while (index >= 0 && out[index] == '\n') {
            trailing++
            index--
        }
        repeat((2 - trailing).coerceAtLeast(0)) { out.append('\n') }
    }

    private class Style(
        val context: Context,
        val text: Int,
        val muted: Int,
        val outline: Int,
        val primary: Int,
        val codeBackground: Int,
        val codeText: Int,
    ) {
        fun dp(value: Int): Int = ChatUi.dp(context, value)
    }
}
