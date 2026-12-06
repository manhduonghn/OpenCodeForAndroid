package com.opencode.android

/**
 * A prompt that the agent is waiting for the user to answer or approve.
 *
 * The background notifier reads the pending forms and permission requests of every known project
 * and posts one notification per request. A question is the `question` tool of the agent; a form
 * is an ordinary input request; a permission asks for a tool/command grant. All three block the
 * session until the user acts, which makes them worth a heads-up even though the run is idle.
 */
data class ChatAttention(
    /** Stable identity of the request across polls, `form:<id>` or `permission:<id>`. */
    val key: String,
    val sessionId: String,
    /** Title of the session the request belongs to, empty for a child or global request. */
    val sessionTitle: String,
    /** The question text, form title or permission action. */
    val headline: String,
    /** Options, field names or resources, one line per item. */
    val detail: String,
    val kind: Kind,
) {
    enum class Kind {
        /** The agent asked a question through the `question` tool and wants a choice. */
        QUESTION,

        /** Any other form that the agent is waiting on. */
        FORM,

        /** A tool or command needs the user's permission. */
        PERMISSION,
    }
}

/**
 * Finds the requests that appeared or disappeared between two snapshots of the pending prompts.
 *
 * The first snapshot only establishes the baseline: at service start an already waiting question
 * was either notified before, or the user is about to open the app anyway, so replaying every
 * request would be noise. A failed read must simply not call [update]; that keeps the baseline and
 * avoids dismissing a notification because the server did not answer.
 */
class ChatAttentionMonitor {

    /** Keys of the requests seen in the last snapshot, null until the first one arrives. */
    private var pending: Set<String>? = null

    data class Change(val added: List<String>, val removed: List<String>)

    /** Accept [keys] as the new baseline without reporting anything. */
    fun prime(keys: Set<String>) {
        pending = LinkedHashSet(keys)
    }

    /** Forget the baseline; the next [update] only primes. */
    fun reset() {
        pending = null
    }

    /** Record the current [keys] and report what is new and what the user already resolved. */
    fun update(keys: Set<String>): Change {
        val previous = pending
        pending = LinkedHashSet(keys)
        if (previous == null) return Change(emptyList(), emptyList())
        return Change(
            added = keys.filter { it !in previous },
            removed = previous.filter { it !in keys },
        )
    }
}
