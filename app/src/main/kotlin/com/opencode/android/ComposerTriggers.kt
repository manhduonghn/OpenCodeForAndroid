package com.opencode.android

/** The `/` or `@` token the caret sits in, with [query] being the text after the trigger. */
internal data class ComposerTrigger(
    val start: Int,
    val end: Int,
    val query: String,
    val kind: Char,
)

/**
 * Finds the autocomplete trigger at [caret]. A slash command only starts a message, while a file
 * mention may appear anywhere. Whitespace ends a token, so `user@example.com` is not a mention.
 */
internal fun composerTrigger(text: String, caret: Int): ComposerTrigger? {
    if (caret < 0 || caret > text.length) return null
    var start = caret
    while (start > 0 && !text[start - 1].isWhitespace()) start--
    if (start >= caret) return null
    val kind = text[start]
    if (kind != '/' && kind != '@') return null
    if (kind == '/' && text.substring(0, start).isNotBlank()) return null
    return ComposerTrigger(start, caret, text.substring(start + 1, caret), kind)
}

/**
 * Splits text like `/compact keep the summary` into its command name and arguments when the
 * command is known, either [chosen] from autocomplete or listed in [catalog].
 */
internal fun splitSlashCommand(
    text: String,
    chosen: String?,
    catalog: List<ChatClient.CommandOption>,
): Pair<String, String>? {
    if (!text.startsWith("/")) return null
    val body = text.substring(1)
    val name = body.takeWhile { !it.isWhitespace() }
    if (name.isEmpty()) return null
    val known = chosen == name || catalog.any { it.name == name }
    if (!known) return null
    return name to body.substring(name.length).trim()
}
