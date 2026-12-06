package com.opencode.android

/**
 * Finds the sessions whose run finished between two snapshots of `/api/session/active`.
 *
 * The service owns one instance and feeds it every poll. A null baseline means "the truth was
 * unknown" (service start, a failed poll, a server restart), so the next snapshot only primes the
 * monitor: transitions that happened while nothing could be observed must not be reported as
 * completions, otherwise a restart would notify about every session that was running before.
 */
class ChatRunMonitor {

    /** null until the first authoritative snapshot arrives. */
    private var running: Set<String>? = null

    /** Accept [ids] as the new baseline without reporting anything. */
    fun prime(ids: Set<String>) {
        running = LinkedHashSet(ids)
    }

    /** Forget the baseline; the next [update] only primes. */
    fun reset() {
        running = null
    }

    /**
     * Record [ids] as the sessions that are active now and return the ids that were active in the
     * previous snapshot but are not any more, in the order the previous snapshot listed them.
     */
    fun update(ids: Set<String>): List<String> {
        val previous = running
        running = LinkedHashSet(ids)
        if (previous == null) return emptyList()
        return previous.filter { it !in ids }
    }
}
