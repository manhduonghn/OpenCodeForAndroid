package com.opencode.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RuntimeStateMachineTest {

    @Test
    fun bootReachesHealthyThroughStarting() {
        val machine = RuntimeStateMachine()
        assertEquals(RuntimePhase.ABSENT, machine.state.phase)

        machine.transition(RuntimeEvent.BOOTSTRAP_STARTED)
        assertEquals(RuntimePhase.PREPARING, machine.state.phase)

        machine.transition(RuntimeEvent.RUNTIME_READY)
        assertEquals(RuntimePhase.STARTING, machine.state.phase)

        val spawned = machine.transition(RuntimeEvent.SERVER_SPAWNED)
        assertEquals(RuntimePhase.STARTING, spawned.phase)
        assertEquals(1, spawned.generation)

        val healthy = machine.transition(RuntimeEvent.HEALTH_OK)
        assertEquals(RuntimePhase.HEALTHY, healthy.phase)
        assertEquals(1, healthy.generation)
        assertTrue(healthy.isRevealable(1))
    }

    @Test
    fun healthLossIsDegradedAndRecoveryIsHealthy() {
        val machine = RuntimeStateMachine(RuntimeState(RuntimePhase.HEALTHY, 4))
        machine.transition(RuntimeEvent.HEALTH_LOST)
        assertEquals(RuntimePhase.DEGRADED, machine.state.phase)
        assertEquals(4, machine.state.generation)

        machine.transition(RuntimeEvent.HEALTH_OK)
        assertEquals(RuntimePhase.HEALTHY, machine.state.phase)
        assertEquals(4, machine.state.generation)
    }

    @Test
    fun healthLossWhileStartingMovesToDegraded() {
        val machine = RuntimeStateMachine(RuntimeState(RuntimePhase.STARTING, 2))
        machine.transition(RuntimeEvent.HEALTH_LOST)
        assertEquals(RuntimePhase.DEGRADED, machine.state.phase)
        assertEquals(2, machine.state.generation)
    }

    @Test
    fun restartIncrementsGenerationExactlyOnce() {
        val machine = RuntimeStateMachine(RuntimeState(RuntimePhase.HEALTHY, 7))
        machine.transition(RuntimeEvent.RESTART_REQUESTED)
        assertEquals(RuntimePhase.RESTARTING, machine.state.phase)
        assertEquals(8, machine.state.generation)

        machine.transition(RuntimeEvent.RESTART_REQUESTED)
        assertEquals(8, machine.state.generation)

        // The spawn that follows the restart keeps the identity the request minted.
        machine.transition(RuntimeEvent.SERVER_SPAWNED)
        assertEquals(RuntimePhase.STARTING, machine.state.phase)
        assertEquals(8, machine.state.generation)

        machine.transition(RuntimeEvent.HEALTH_OK)
        assertEquals(RuntimePhase.HEALTHY, machine.state.phase)
        assertEquals(8, machine.state.generation)
    }

    @Test
    fun spontaneousSpawnMintsANewIdentity() {
        val machine = RuntimeStateMachine(RuntimeState(RuntimePhase.HEALTHY, 3))
        machine.transition(RuntimeEvent.SERVER_SPAWNED)
        assertEquals(RuntimePhase.STARTING, machine.state.phase)
        assertEquals(4, machine.state.generation)
    }

    @Test
    fun adoptedOrphanMintsANewIdentity() {
        val machine = RuntimeStateMachine(RuntimeState(RuntimePhase.ABSENT, 0))
        machine.transition(RuntimeEvent.SERVER_ADOPTED)
        assertEquals(RuntimePhase.STARTING, machine.state.phase)
        assertEquals(1, machine.state.generation)
        assertEquals("adopted", machine.state.reason)
    }

    @Test
    fun stoppedWinsOverEveryAutomaticEvent() {
        val machine = RuntimeStateMachine(RuntimeState(RuntimePhase.HEALTHY, 2))
        machine.transition(RuntimeEvent.STOP_REQUESTED)
        assertEquals(RuntimePhase.STOPPED, machine.state.phase)

        for (event in listOf(
            RuntimeEvent.HEALTH_LOST,
            RuntimeEvent.HEALTH_OK,
            RuntimeEvent.SERVER_SPAWNED,
            RuntimeEvent.SERVER_ADOPTED,
            RuntimeEvent.RESTART_REQUESTED,
            RuntimeEvent.RUNTIME_READY,
            RuntimeEvent.BOOTSTRAP_STARTED,
            RuntimeEvent.BOOTSTRAP_FAILED,
        )) {
            machine.transition(event)
            assertEquals(RuntimePhase.STOPPED, machine.state.phase)
            assertEquals(2, machine.state.generation)
        }
    }

    @Test
    fun startFromStoppedGoesToPreparing() {
        val machine = RuntimeStateMachine(RuntimeState(RuntimePhase.STOPPED, 3))
        machine.transition(RuntimeEvent.START_REQUESTED)
        assertEquals(RuntimePhase.PREPARING, machine.state.phase)
        assertEquals(3, machine.state.generation)
    }

    @Test
    fun startFromAbsentGoesToPreparing() {
        val machine = RuntimeStateMachine()
        machine.transition(RuntimeEvent.START_REQUESTED)
        assertEquals(RuntimePhase.PREPARING, machine.state.phase)
    }

    @Test
    fun healthOfTheOldProcessCannotLeakIntoARestart() {
        val machine = RuntimeStateMachine(RuntimeState(RuntimePhase.RESTARTING, 5))
        machine.transition(RuntimeEvent.HEALTH_OK)
        assertEquals(RuntimePhase.RESTARTING, machine.state.phase)
        assertEquals(5, machine.state.generation)

        machine.transition(RuntimeEvent.SERVER_SPAWNED)
        machine.transition(RuntimeEvent.HEALTH_OK)
        assertEquals(RuntimePhase.HEALTHY, machine.state.phase)
        assertEquals(5, machine.state.generation)
    }

    @Test
    fun healthOkIsIgnoredBeforeAServerExists() {
        val machine = RuntimeStateMachine()
        machine.transition(RuntimeEvent.HEALTH_OK)
        assertEquals(RuntimePhase.ABSENT, machine.state.phase)
        assertEquals(0, machine.state.generation)
    }

    @Test
    fun failedBootstrapStaysPreparingUntilTheNextStart() {
        val machine = RuntimeStateMachine(RuntimeState(RuntimePhase.PREPARING, 1))
        val failed = machine.transition(RuntimeEvent.BOOTSTRAP_FAILED)
        assertEquals(RuntimePhase.PREPARING, failed.phase)
        assertEquals("incomplete", failed.reason)
        assertEquals(1, failed.generation)
    }

    @Test
    fun lateBootstrapFailureCannotStopARunningServer() {
        val machine = RuntimeStateMachine(RuntimeState(RuntimePhase.HEALTHY, 3))
        machine.transition(RuntimeEvent.BOOTSTRAP_FAILED)
        assertEquals(RuntimePhase.HEALTHY, machine.state.phase)
        assertEquals(3, machine.state.generation)
    }

    @Test
    fun sessionRefKeepsIdButDropsCredentialOnGenerationChange() {
        val ref = SessionRef(1, "ses_abc", "Chat", "token")
        val rebound = ref.onGenerationChanged(2)
        assertEquals(1, ref.generation)
        assertEquals("token", ref.token)
        assertEquals(2, rebound.generation)
        assertEquals("ses_abc", rebound.id)
        assertNull(rebound.token)
        assertTrue(rebound.matches(2, "ses_abc"))
        assertTrue(!rebound.matches(1, "ses_abc"))
    }
}
