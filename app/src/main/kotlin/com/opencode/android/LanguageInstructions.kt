package com.opencode.android

import java.io.File

/**
 * Keeps the assistant's answer and its reasoning in the language the user wrote in.
 *
 * Reasoning text is produced by the model, not translated by the app, so the instruction has to
 * reach the model before it starts. OpenCode reads `~/.config/opencode/AGENTS.md` for every session
 * in every project; this object owns one marked block in that file and leaves anything the user
 * wrote around it untouched.
 */
internal object LanguageInstructions {

    internal const val BEGIN = "<!-- >>> OpenCode for Android language >>> -->"
    internal const val END = "<!-- <<< OpenCode for Android language <<< -->"

    internal val BLOCK = buildString {
        append(BEGIN).append('\n')
        append("## Language\n")
        append("- Always write your reasoning and your final answer in the same language as the user's most recent message.\n")
        append("- If the user switches language, switch your reasoning and answer to that language too.\n")
        append("- Do not translate code, identifiers, commands, file paths or quoted tool output.\n")
        append(END)
    }

    /** The global instruction file OpenCode loads for every location. */
    internal fun file(home: String = RuntimePaths.HOME): File =
        File(File(home, ".config"), "opencode/AGENTS.md")

    /**
     * Ensure the managed block is present.
     *
     * @return true when the file changed, so a running server knows its watcher will reload it.
     */
    internal fun ensure(target: File = file()): Boolean {
        val current = if (target.isFile) OpenCodeFiles.readText(target) ?: "" else ""
        val updated = withBlock(current)
        if (updated == current) return false
        OpenCodeFiles.writeTextAtomically(target, updated)
        return true
    }

    /** Replace an older managed block, or append one, without duplicating it. */
    internal fun withBlock(current: String): String {
        val start = current.indexOf(BEGIN)
        val base = if (start < 0) {
            current
        } else {
            val end = current.indexOf(END, start)
            val after = if (end < 0) current.length else end + END.length
            current.substring(0, start) + current.substring(after)
        }
        return buildString {
            append(base.trimEnd())
            if (isNotEmpty()) append("\n\n")
            append(BLOCK).append('\n')
        }
    }
}
