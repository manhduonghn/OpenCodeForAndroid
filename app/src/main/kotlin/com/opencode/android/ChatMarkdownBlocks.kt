package com.opencode.android

/**
 * A streamed reply split into the smallest pieces the transcript can repaint on their own.
 *
 * A fenced code block already owns a card, so it stays one piece. The text between fences is split
 * on blank lines, which is where Markdown paragraphs end. The adapter then keeps every earlier
 * piece as it is and only renders and measures the piece that grew, instead of rebuilding the
 * whole reply on each delta.
 */
object ChatMarkdownBlocks {

    enum class Kind { Text, Code }

    data class Block(
        val kind: Kind,
        val markdown: String,
        val language: String = "",
    )

    private val unordered = Regex("""^\s*[-*+]\s+""")
    private val ordered = Regex("""^\s*\d{1,9}[.)]\s+""")

    fun split(markdown: String): List<Block> {
        val out = ArrayList<Block>()
        MarkdownRenderer.segments(markdown).forEach { segment ->
            when (segment) {
                is MarkdownRenderer.Segment.Text -> paragraphs(segment.markdown).forEach { text ->
                    out += Block(Kind.Text, text)
                }
                is MarkdownRenderer.Segment.Code -> out += Block(
                    kind = Kind.Code,
                    markdown = segment.code,
                    language = segment.language,
                )
            }
        }
        return out
    }

    /** Runs of non-blank lines: one paragraph, list or table. */
    private fun paragraphs(text: String): List<String> {
        val out = ArrayList<String>()
        val current = StringBuilder()
        var listBlock = false

        fun flush() {
            if (current.isEmpty()) return
            out += current.toString()
            current.setLength(0)
            listBlock = false
        }

        val lines = text.replace("\r\n", "\n").replace('\r', '\n').split('\n')
        var index = 0
        while (index < lines.size) {
            val line = lines[index]
            if (line.isNotBlank()) {
                // A block that contains a list anywhere may continue that list across a blank
                // line; a heading or prose line above the list does not change that.
                if (!listBlock && isListLine(line)) listBlock = true
                if (current.isNotEmpty()) current.append('\n')
                current.append(line)
                index++
                continue
            }
            // A blank line normally ends a paragraph, but Markdown still treats the next item of
            // a loose list as the same list. Splitting there would restart auto-numbering and
            // drop the hanging indent of the item's continuation lines.
            var look = index
            while (look < lines.size && lines[look].isBlank()) look++
            if (look >= lines.size) {
                flush()
                break
            }
            val next = lines[look]
            val continuesList = current.isNotEmpty() &&
                listBlock &&
                (isListLine(next) || next.startsWith("  "))
            if (continuesList) {
                index = look
            } else {
                flush()
                index = look
            }
        }
        flush()
        return out
    }

    private fun isListLine(line: String): Boolean =
        unordered.containsMatchIn(line) || ordered.containsMatchIn(line)
}
