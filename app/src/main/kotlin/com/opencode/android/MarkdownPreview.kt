package com.opencode.android

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.text.method.LinkMovementMethod
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/**
 * Small, dependency-free Markdown renderer used by the editor preview and chat.
 *
 * The output is escaped before any markup is added, and images are rendered as their alt text.
 */
object MarkdownRenderer {

    private val fence = Regex("""^\s*(`{3,}|~{3,})\s*([\w+#.-]*)""")
    private val heading = Regex("""^(#{1,6})\s+(.*)$""")
    private val rule = Regex("""^\s*((\*\s*){3,}|(-\s*){3,}|(_\s*){3,})\s*$""")
    private val unordered = Regex("""^\s*[-*+]\s+(.*)$""")
    private val ordered = Regex("""^\s*\d+[.)]\s+(.*)$""")
    private const val HARD_BREAK = '\u0000'

    /** Body HTML only; useful for tests and for embedding in another page. */
    fun render(markdown: String): String {
        val lines = markdown.replace("\r\n", "\n").replace('\r', '\n').split('\n')
        return renderBlocks(lines)
    }

    /**
     * One piece of a reply: either plain Markdown or a fenced code block.
     *
     * The chat paints fenced code as its own card so the language and a copy action sit next to
     * the code. Rendering everything as one HTML string, as [render] does for previews, loses
     * that boundary and the copy target.
     */
    sealed class Segment {
        data class Text(val markdown: String) : Segment()
        data class Code(val language: String, val code: String) : Segment()
    }

    private fun normalizedLines(markdown: String): List<String> =
        markdown.replace("\r\n", "\n").replace('\r', '\n').split('\n')

    /** Split a reply into text and fenced-code segments, preserving the original order. */
    fun segments(markdown: String): List<Segment> {
        val lines = normalizedLines(markdown)
        val out = ArrayList<Segment>()
        var index = 0
        var textStart = 0

        fun flushText(endExclusive: Int) {
            if (endExclusive <= textStart) return
            val text = lines.subList(textStart, endExclusive)
                .joinToString("\n")
                .trim('\n')
            if (text.isNotBlank()) out += Segment.Text(text)
        }

        while (index < lines.size) {
            val fenceMatch = fence.find(lines[index])
            if (fenceMatch == null) {
                index++
                continue
            }
            flushText(index)
            val marker = fenceMatch.groupValues[1]
            val language = fenceMatch.groupValues[2]
            index++
            val code = StringBuilder()
            while (index < lines.size) {
                val closing = lines[index].trim()
                if (closing.startsWith(marker.take(1).repeat(marker.length)) &&
                    closing.all { it == marker[0] }
                ) {
                    index++
                    break
                }
                if (code.isNotEmpty()) code.append('\n')
                code.append(lines[index])
                index++
            }
            out += Segment.Code(language, code.toString())
            textStart = index
        }
        flushText(lines.size)
        return out
    }

    /** A complete, offline preview document with the current Material You palette. */
    fun toHtml(markdown: String, theme: EditorTheme): String {
        val background = theme.colors["background"] ?: "#fffbfe"
        val foreground = theme.colors["foreground"] ?: "#1c1b1f"
        val surface = theme.colors["surface"] ?: background
        val gutter = theme.colors["gutter"] ?: surface
        val link = theme.markdown["link"] ?: theme.syntax["keyword"] ?: foreground
        val code = theme.markdown["code"] ?: foreground
        val quote = theme.markdown["quote"] ?: foreground
        val ruleColor = theme.markdown["rule"] ?: theme.colors["gutterText"] ?: foreground
        return buildString {
            append("<!doctype html><html><head><meta charset=\"utf-8\">")
            append(
                "<meta http-equiv=\"Content-Security-Policy\" content=\"" +
                    "default-src 'none'; img-src data:; style-src 'unsafe-inline'\">",
            )
            append("<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">")
            append("<style>")
            append(":root{color-scheme:")
            append(if (theme.dark) "dark" else "light")
            append("}")
            append("body{margin:0;padding:20px 20px 40px;background:")
            append(background)
            append(";color:")
            append(foreground)
            append(";font:16px/1.6 -apple-system,Roboto,sans-serif;word-wrap:break-word}")
            append("h1,h2,h3,h4,h5,h6{line-height:1.25;margin:1.4em 0 .5em;font-weight:600}")
            append("h1{font-size:1.8em}h2{font-size:1.45em}h3{font-size:1.2em}")
            append("p{margin:.6em 0}ul,ol{margin:.5em 0;padding-inline-start:1.6em}")
            append("li{margin:.25em 0}")
            append("a{color:")
            append(link)
            append(";text-decoration:none}a:hover{text-decoration:underline}")
            append("code{font-family:monospace;background:")
            append(gutter)
            append(";color:")
            append(code)
            append(";border-radius:4px;padding:.1em .3em}")
            append("pre{background:")
            append(gutter)
            append(";border-radius:8px;padding:12px;overflow:auto}")
            append("pre code{background:none;padding:0;white-space:pre}")
            append("blockquote{margin:.8em 0;padding:.1em 0 .1em 14px;border-inline-start:3px solid ")
            append(ruleColor)
            append(";color:")
            append(quote)
            append("}")
            append("hr{border:0;border-top:1px solid ")
            append(ruleColor)
            append(";margin:1.4em 0}")
            append(".task{font-family:monospace;margin-inline-end:6px}")
            append("</style></head><body>")
            append(render(markdown))
            append("</body></html>")
        }
    }

    private fun renderBlocks(lines: List<String>): String {
        val out = StringBuilder()
        var index = 0
        while (index < lines.size) {
            val raw = lines[index]
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) {
                index++
                continue
            }

            val fenceMatch = fence.find(raw)
            if (fenceMatch != null) {
                val marker = fenceMatch.groupValues[1]
                val language = fenceMatch.groupValues[2]
                index++
                val code = StringBuilder()
                while (index < lines.size) {
                    val closing = lines[index].trim()
                    if (closing.startsWith(marker.take(1).repeat(marker.length)) &&
                        closing.all { it == marker[0] }
                    ) {
                        index++
                        break
                    }
                    if (code.isNotEmpty()) code.append('\n')
                    code.append(lines[index])
                    index++
                }
                out.append("<pre><code")
                if (language.isNotEmpty()) {
                    out.append(" class=\"language-")
                    out.append(escapeAttribute(language))
                    out.append('"')
                }
                out.append('>')
                out.append(escape(code.toString()))
                out.append("</code></pre>")
                continue
            }

            val headingMatch = heading.find(trimmed)
            if (headingMatch != null) {
                val level = headingMatch.groupValues[1].length
                out.append("<h").append(level).append('>')
                out.append(inline(headingMatch.groupValues[2]))
                out.append("</h").append(level).append('>')
                index++
                continue
            }

            if (rule.matches(raw)) {
                out.append("<hr>")
                index++
                continue
            }

            if (trimmed.startsWith(">")) {
                val quote = ArrayList<String>()
                while (index < lines.size && lines[index].trimStart().startsWith(">")) {
                    quote.add(lines[index].trimStart().removePrefix(">").removePrefix(" "))
                    index++
                }
                out.append("<blockquote>")
                out.append(renderBlocks(quote))
                out.append("</blockquote>")
                continue
            }

            val unorderedMatch = unordered.find(raw)
            if (unorderedMatch != null) {
                out.append("<ul>")
                while (index < lines.size) {
                    val item = unordered.find(lines[index]) ?: break
                    out.append("<li>")
                    out.append(renderListItem(item.groupValues[1]))
                    index++
                }
                out.append("</ul>")
                continue
            }

            val orderedMatch = ordered.find(raw)
            if (orderedMatch != null) {
                out.append("<ol>")
                while (index < lines.size) {
                    val item = ordered.find(lines[index]) ?: break
                    out.append("<li>")
                    out.append(renderListItem(item.groupValues[1]))
                    index++
                }
                out.append("</ol>")
                continue
            }

            out.append("<p>")
            var first = true
            while (index < lines.size && isParagraphLine(lines[index])) {
                if (!first) {
                    val previous = lines[index - 1]
                    if (previous.endsWith("  ") || previous.endsWith('\\')) {
                        out.append("<br>")
                    } else {
                        out.append(' ')
                    }
                }
                out.append(inline(paragraphLine(lines[index])))
                first = false
                index++
            }
            out.append("</p>")
        }
        return out.toString()
    }

    private fun isParagraphLine(line: String): Boolean {
        val trimmed = line.trim()
        if (trimmed.isEmpty()) return false
        if (fence.containsMatchIn(line)) return false
        if (heading.matches(trimmed)) return false
        if (rule.matches(line)) return false
        if (trimmed.startsWith(">")) return false
        if (unordered.matches(line)) return false
        if (ordered.matches(line)) return false
        return true
    }

    private fun paragraphLine(line: String): String = line
        .trimEnd()
        .removeSuffix("  ")
        .removeSuffix("\\")

    private fun renderListItem(text: String): String {
        val task = Regex("""^\[( |x|X)]\s+(.*)$""").find(text)
        if (task != null) {
            val checked = task.groupValues[1].equals("x", ignoreCase = true)
            val marker = if (checked) "[x]" else "[ ]"
            return "<span class=\"task\">$marker</span>" + inline(task.groupValues[2])
        }
        return inline(text)
    }

    private fun inline(text: String): String {
        val out = StringBuilder()
        var index = 0
        while (index < text.length) {
            when (val char = text[index]) {
                '`' -> {
                    val end = text.indexOf('`', startIndex = index + 1)
                    if (end > index) {
                        out.append("<code>")
                        out.append(escape(text.substring(index + 1, end)))
                        out.append("</code>")
                        index = end + 1
                        continue
                    }
                }
                '!' -> if (index + 1 < text.length && text[index + 1] == '[') {
                    val labelEnd = text.indexOf(']', startIndex = index + 2)
                    if (labelEnd > index && labelEnd + 1 < text.length && text[labelEnd + 1] == '(') {
                        val urlEnd = text.indexOf(')', startIndex = labelEnd + 2)
                        if (urlEnd > labelEnd) {
                            out.append(escape(text.substring(index + 2, labelEnd)))
                            index = urlEnd + 1
                            continue
                        }
                    }
                }
                '[' -> {
                    val labelEnd = text.indexOf(']', startIndex = index + 1)
                    if (labelEnd > index && labelEnd + 1 < text.length && text[labelEnd + 1] == '(') {
                        val urlEnd = text.indexOf(')', startIndex = labelEnd + 2)
                        if (urlEnd > labelEnd) {
                            val label = text.substring(index + 1, labelEnd)
                            val destination = text.substring(labelEnd + 2, urlEnd).trim()
                            out.append(renderLink(label, destination))
                            index = urlEnd + 1
                            continue
                        }
                    }
                }
                '*' , '_' -> {
                    val marker = if (index + 1 < text.length && text[index + 1] == char) {
                        "$char$char"
                    } else {
                        char.toString()
                    }
                    val end = text.indexOf(marker, startIndex = index + marker.length)
                    if (end > index) {
                        val tag = if (marker.length == 2) "strong" else "em"
                        out.append('<').append(tag).append('>')
                        out.append(inline(text.substring(index + marker.length, end)))
                        out.append("</").append(tag).append('>')
                        index = end + marker.length
                        continue
                    }
                }
                '~' -> if (index + 1 < text.length && text[index + 1] == '~') {
                    val end = text.indexOf("~~", startIndex = index + 2)
                    if (end > index) {
                        out.append("<del>")
                        out.append(inline(text.substring(index + 2, end)))
                        out.append("</del>")
                        index = end + 2
                        continue
                    }
                }
                HARD_BREAK -> {
                    out.append("<br>")
                    index++
                    continue
                }
                else -> Unit
            }
            out.append(escape(char.toString()))
            index++
        }
        return out.toString()
    }

    private fun renderLink(label: String, destination: String): String {
        val safe = sanitizeLink(destination)
        if (safe == null) {
            return "<code>${escape(label)}</code>"
        }
        return "<a href=\"${escapeAttribute(safe)}\" rel=\"noreferrer noopener nofollow\">${inline(label)}</a>"
    }

    private fun sanitizeLink(destination: String): String? {
        val value = destination.trim()
        if (value.isEmpty()) return null
        if (value.startsWith("#")) {
            return if (value.matches(Regex("#[A-Za-z0-9_\\-:.]+"))) value else null
        }
        val scheme = Regex("^([A-Za-z][A-Za-z0-9+.-]*):").find(value)?.groupValues?.get(1)
            ?.lowercase(Locale.ROOT)
        if (scheme != null) {
            return if (scheme in EditorProtocol.SAFE_LINK_SCHEMES) value else null
        }
        if (value.startsWith("//")) return null
        return value
    }

    private fun escape(text: String): String = buildString(text.length + 16) {
        for (char in text) {
            when (char) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&#39;")
                else -> append(char)
            }
        }
    }

    private fun escapeAttribute(text: String): String = escape(text).replace("\n", " ")
}

/** Full-screen, read-only Markdown preview rendered with native text views (no WebView). */
object MarkdownPreviewDialog {

    fun show(activity: Activity, title: String, markdown: String, theme: EditorTheme) {
        val background = parseColor(theme.colors["background"] ?: "#fffbfe", Color.WHITE)
        val foreground = parseColor(theme.colors["foreground"] ?: "#1c1b1f", Color.BLACK)
        val surface = parseColor(theme.colors["surface"] ?: theme.colors["background"] ?: "#fffbfe", background)
        val codeBg = parseColor(theme.colors["gutter"] ?: theme.colors["surface"] ?: "#f5f5f5", background)

        val density = activity.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density + 0.5f).toInt()

        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(background)
        }
        val toolbar = MaterialToolbar(activity).apply {
            setTitle(title)
            setNavigationIcon(R.drawable.ic_close)
            navigationContentDescription = activity.getString(R.string.opencode_cancel)
            setBackgroundColor(surface)
            setTitleTextColor(foreground)
        }
        val scroll = ScrollView(activity).apply { setBackgroundColor(background) }
        val body = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(24))
        }

        val segments = MarkdownRenderer.segments(markdown)
        if (segments.isEmpty()) {
            body.addView(TextView(activity).apply {
                setTextColor(foreground)
                text = ""
            })
        } else {
            for (segment in segments) {
                when (segment) {
                    is MarkdownRenderer.Segment.Text -> {
                        body.addView(TextView(activity).apply {
                            text = ChatUi.markdown(context, segment.markdown)
                            setTextColor(foreground)
                            textSize = 15f
                            setLineSpacing(dp(4).toFloat(), 1f)
                            movementMethod = LinkMovementMethod.getInstance()
                            setTextIsSelectable(true)
                            layoutParams = LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.WRAP_CONTENT,
                            ).apply { bottomMargin = dp(8) }
                        })
                    }
                    is MarkdownRenderer.Segment.Code -> {
                        val label = segment.language.trim()
                        if (label.isNotEmpty()) {
                            body.addView(TextView(activity).apply {
                                text = label
                                setTextColor(foreground)
                                textSize = 12f
                                typeface = Typeface.MONOSPACE
                                alpha = 0.75f
                                layoutParams = LinearLayout.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                    ViewGroup.LayoutParams.WRAP_CONTENT,
                                ).apply { bottomMargin = dp(4) }
                            })
                        }
                        val codeScroll = HorizontalScrollView(activity).apply {
                            setBackgroundColor(codeBg)
                            isHorizontalScrollBarEnabled = false
                        }
                        codeScroll.addView(TextView(activity).apply {
                            text = segment.code
                            setTextColor(foreground)
                            textSize = 13f
                            typeface = Typeface.MONOSPACE
                            setTextIsSelectable(true)
                            setPadding(dp(12), dp(10), dp(12), dp(10))
                            setHorizontallyScrolling(true)
                        })
                        body.addView(codeScroll, LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                        ).apply { bottomMargin = dp(10) })
                    }
                }
            }
        }

        scroll.addView(body)
        container.addView(toolbar, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            activity.resources.getDimensionPixelSize(R.dimen.toolbar_height),
        ))
        container.addView(scroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            0,
            1f,
        ))

        val dialog = MaterialAlertDialogBuilder(activity)
            .setView(container)
            .create()
        toolbar.setNavigationOnClickListener { dialog.dismiss() }
        dialog.show()
        dialog.window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        dialog.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(background))
    }

    private fun parseColor(value: String, fallback: Int): Int = try {
        Color.parseColor(value)
    } catch (e: Exception) {
        fallback
    }
}
