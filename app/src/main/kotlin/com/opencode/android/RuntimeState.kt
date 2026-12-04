package com.opencode.android

import java.util.Collections

/**
 * The lifecycle of the OpenCode runtime.
 *
 * This file is the single authority for the lifecycle state. No component is allowed to build a
 * [RuntimeState] and publish it directly: the service, the watchdog and the WebView all drive the
 * same [RuntimeStateMachine] through [RuntimeEvent]s and observe the resulting snapshots.
 *
 * ### Invariants
 *
 * 1. **One new server, one generation bump.** `generation` changes exactly once per server
 *    identity: on the first spawn, on an adopted orphan, and on the first spawn after an explicit
 *    restart. A restart request mints the new identity immediately, and the following spawn keeps
 *    it, so a restart can never bump twice.
 * 2. **STOPPED wins.** Once the user stops the runtime, no automatic event (`HEALTH_*`,
 *    `SERVER_*`, timed retries) can leave `STOPPED`; only an explicit `START_REQUESTED` can.
 * 3. **HEALTHY means verified.** The phase is only entered through `HEALTH_OK`, which the service
 *    emits after `/api/info` answers with the current credential. A TCP socket is never enough.
 * 4. **Transitions are deterministic.** [RuntimeStateMachine.reduce] is a pure function, so every
 *    path is unit-testable without Android, a process or a port.
 */
enum class RuntimePhase {
    /** No runtime has been started in this process yet. */
    ABSENT,

    /** Bootstrap / self-heal is running; the native install card is authoritative. */
    PREPARING,

    /** A process was spawned or adopted, but `/api/info` has not answered yet. */
    STARTING,

    /** `/api/info` answered 200 with the expected credential. Safe to reveal the WebView. */
    HEALTHY,

    /** The server process still exists but the health probe failed. */
    DEGRADED,

    /** A restart is in progress. The next spawn keeps [RuntimeState.generation]. */
    RESTARTING,

    /** The user explicitly stopped the server. Every automatic guard stands down. */
    STOPPED,
}

/** Everything that can move the runtime forward. Only the service/adapter emits these. */
enum class RuntimeEvent {
    BOOTSTRAP_STARTED,
    BOOTSTRAP_FAILED,
    RUNTIME_READY,
    SERVER_SPAWNED,
    SERVER_ADOPTED,
    HEALTH_OK,
    HEALTH_LOST,
    RESTART_REQUESTED,
    STOP_REQUESTED,
    START_REQUESTED,
}

/** Immutable snapshot published to the activity, the notification and the WebView shell. */
data class RuntimeState(
    val phase: RuntimePhase = RuntimePhase.ABSENT,
    val generation: Int = 0,
    val reason: String = "",
) {
    /** True only when the WebView may be revealed for this exact server identity. */
    fun isRevealable(generation: Int): Boolean =
        phase == RuntimePhase.HEALTHY && this.generation == generation
}

/**
 * Pure transition function. Kept free of Android references so it can be unit tested on the JVM
 * and reused by the service without depending on a particular process instance.
 */
class RuntimeStateMachine(initial: RuntimeState = RuntimeState()) {

    @Volatile
    var state: RuntimeState = initial
        private set

    /** Apply [event] and return the resulting snapshot. */
    fun transition(event: RuntimeEvent): RuntimeState = synchronized(this) {
        val next = reduce(state, event)
        state = next
        next
    }

    companion object {
        /**
         * The whole lifecycle in one deterministic function. Every branch documents the phase it
         * accepts; an event that does not apply to the current phase is a no-op instead of a
         * partial write.
         */
        fun reduce(current: RuntimeState, event: RuntimeEvent): RuntimeState = when (event) {
            RuntimeEvent.STOP_REQUESTED -> when (current.phase) {
                RuntimePhase.STOPPED -> current
                else -> RuntimeState(RuntimePhase.STOPPED, current.generation, "user")
            }

            RuntimeEvent.START_REQUESTED -> when (current.phase) {
                RuntimePhase.ABSENT, RuntimePhase.STOPPED -> current.copy(
                    phase = RuntimePhase.PREPARING,
                    reason = "user",
                )
                else -> current
            }

            RuntimeEvent.BOOTSTRAP_STARTED -> when (current.phase) {
                RuntimePhase.ABSENT, RuntimePhase.PREPARING -> current.copy(
                    phase = RuntimePhase.PREPARING,
                    reason = "bootstrap",
                )
                else -> current
            }

            // A late failure report must not pull a started server back to PREPARING. The
            // installer only owns the runtime until the first process exists.
            RuntimeEvent.BOOTSTRAP_FAILED -> when (current.phase) {
                RuntimePhase.ABSENT, RuntimePhase.PREPARING -> current.copy(
                    phase = RuntimePhase.PREPARING,
                    reason = "incomplete",
                )
                else -> current
            }

            RuntimeEvent.RUNTIME_READY -> when (current.phase) {
                RuntimePhase.ABSENT, RuntimePhase.PREPARING -> current.copy(
                    phase = RuntimePhase.STARTING,
                    reason = "runtime-ready",
                )
                else -> current
            }

            // A new process is a new identity, except when a restart already minted it.
            RuntimeEvent.SERVER_SPAWNED, RuntimeEvent.SERVER_ADOPTED -> when (current.phase) {
                RuntimePhase.STOPPED -> current
                RuntimePhase.RESTARTING -> current.copy(
                    phase = RuntimePhase.STARTING,
                    reason = if (event == RuntimeEvent.SERVER_ADOPTED) "adopted" else "spawned",
                )
                else -> RuntimeState(
                    phase = RuntimePhase.STARTING,
                    generation = current.generation + 1,
                    reason = if (event == RuntimeEvent.SERVER_ADOPTED) "adopted" else "spawned",
                )
            }

            // Only a server that this process is actually waiting for can become healthy. A probe
            // that answers while RESTARTING belongs to the process that is being replaced, and a
            // probe before a spawn has no identity to attach the health to.
            RuntimeEvent.HEALTH_OK -> when (current.phase) {
                RuntimePhase.STARTING, RuntimePhase.HEALTHY, RuntimePhase.DEGRADED ->
                    current.copy(phase = RuntimePhase.HEALTHY, reason = "healthy")
                else -> current
            }

            RuntimeEvent.HEALTH_LOST -> when (current.phase) {
                RuntimePhase.STARTING, RuntimePhase.HEALTHY, RuntimePhase.DEGRADED ->
                    current.copy(phase = RuntimePhase.DEGRADED, reason = "health-lost")
                else -> current
            }

            RuntimeEvent.RESTART_REQUESTED -> when (current.phase) {
                RuntimePhase.STOPPED, RuntimePhase.RESTARTING, RuntimePhase.ABSENT,
                RuntimePhase.PREPARING,
                -> current
                else -> RuntimeState(
                    phase = RuntimePhase.RESTARTING,
                    // Mint the new identity now so the WebView can rebind immediately. The
                    // following SERVER_SPAWNED keeps this number instead of bumping again.
                    generation = current.generation + 1,
                    reason = "restart",
                )
            }
        }
    }
}

/**
 * Process-wide source of truth. The service runs in the same app process as the activity, so a
 * single holder lets the notification, the watchdog and the WebView observe the same transitions
 * instead of polling independent flags.
 *
 * The typed helpers below are the only public mutators. Using them keeps every caller from
 * re-implementing (and drifting from) the transition table.
 */
object RuntimeStateHolder {

    private val machine = RuntimeStateMachine()
    private val listeners = Collections.synchronizedList(
        ArrayList<(RuntimeState) -> Unit>(),
    )

    /**
     * Serialises the transition *and* its delivery. If two workers transitioned concurrently and
     * only the state update was locked, a listener could receive the newer snapshot before the
     * older one. Observers (the activity, the notification) would then paint a stale phase last.
     */
    private val deliveryLock = Any()

    /** Current snapshot, safe to read from any thread. */
    val state: RuntimeState get() = machine.state

    /** Apply a raw event. Prefer the typed helpers for readability. */
    fun transition(event: RuntimeEvent): RuntimeState = synchronized(deliveryLock) {
        val next = machine.transition(event)
        notifyListeners(next)
        next
    }

    fun bootstrapStarted(): RuntimeState = transition(RuntimeEvent.BOOTSTRAP_STARTED)
    fun bootstrapFailed(): RuntimeState = transition(RuntimeEvent.BOOTSTRAP_FAILED)
    fun runtimeReady(): RuntimeState = transition(RuntimeEvent.RUNTIME_READY)
    fun startRequested(): RuntimeState = transition(RuntimeEvent.START_REQUESTED)
    fun stopRequested(): RuntimeState = transition(RuntimeEvent.STOP_REQUESTED)
    fun restartRequested(): RuntimeState = transition(RuntimeEvent.RESTART_REQUESTED)
    fun serverSpawned(): RuntimeState = transition(RuntimeEvent.SERVER_SPAWNED)
    fun serverAdopted(): RuntimeState = transition(RuntimeEvent.SERVER_ADOPTED)
    fun healthOk(): RuntimeState = transition(RuntimeEvent.HEALTH_OK)
    fun healthLost(): RuntimeState = transition(RuntimeEvent.HEALTH_LOST)

    fun addListener(listener: (RuntimeState) -> Unit) {
        synchronized(deliveryLock) {
            listeners.add(listener)
            listener(state)
        }
    }

    fun removeListener(listener: (RuntimeState) -> Unit) {
        synchronized(deliveryLock) {
            listeners.remove(listener)
        }
    }

    private fun notifyListeners(snapshot: RuntimeState) {
        listeners.toList().forEach { listener ->
            try {
                listener(snapshot)
            } catch (e: Exception) {
                // One broken observer must not stop the supervisor.
            }
        }
    }
}

/**
 * The identity the WebView needs in order to decide whether a cookie/token is still valid.
 * A generation change keeps the chat the user was reading and drops the stale credential.
 */
data class SessionRef(
    val generation: Int,
    val id: String? = null,
    val title: String = "",
    val token: String? = null,
) {
    /** Rebind the session to a new server without carrying the old credential over. */
    fun onGenerationChanged(newGeneration: Int): SessionRef = copy(
        generation = newGeneration,
        token = null,
    )

    /** True when the session belongs to the generation currently published by the supervisor. */
    fun matches(generation: Int, id: String?): Boolean =
        this.generation == generation && this.id != null && this.id == id
}
