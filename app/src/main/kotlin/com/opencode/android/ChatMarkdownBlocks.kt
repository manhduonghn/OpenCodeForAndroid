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

    /** Runs of non-blank lines: one paragraph, tight list or table. */
    private fun paragraphs(text: String): List<String> {
        val out = ArrayList<String>()
        val current = StringBuilder()

        fun flush() {
            if (current.isEmpty()) return
            out += current.toString()
            current.setLength(0)
        }

        text.replace("\r\n", "\n").replace('\r', '\n').split('\n').forEach { line ->
            if (line.isBlank()) {
                flush()
            } else {
                if (current.isNotEmpty()) current.append('\n')
                current.append(line)
            }
        }
        flush()
        return out
    }
}
