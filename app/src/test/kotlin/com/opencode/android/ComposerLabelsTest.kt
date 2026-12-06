package com.opencode.android

import org.junit.Assert.assertEquals
import org.junit.Test

class ComposerLabelsTest {

    private fun session(
        modelId: String = "big-pickle",
        providerId: String = "opencode",
        variant: String? = null,
        agent: String = "build",
    ) = ChatSession(
        id = "ses_test",
        title = "",
        directory = "/tmp",
        agent = agent,
        modelId = modelId,
        providerId = providerId,
        variant = variant,
        updated = 0,
        busy = 0,
        idle = 0,
        outcome = "",
        parentID = null,
    )

    @Test
    fun anIdBecomesAReadableName() {
        assertEquals("Deepseek V4.1 Flash Free", ComposerLabels.fromIdentifier("deepseek-v4.1-flash-free"))
        assertEquals("Build", ComposerLabels.fromIdentifier("build"))
        assertEquals("", ComposerLabels.fromIdentifier(""))
    }

    @Test
    fun theCatalogNameWinsOverTheId() {
        val models = listOf(
            ChatClient.ModelOption("big-pickle", "big-pickle", "opencode", "Big Pickle", emptyList()),
        )
        assertEquals(
            "Big Pickle",
            ComposerLabels.modelValue(session(), models, null),
        )
    }

    @Test
    fun theDefaultModelNamesASessionWithoutASelection() {
        val default = ChatClient.ModelOption("big-pickle", "big-pickle", "opencode", "Big Pickle", emptyList())
        assertEquals(
            "Big Pickle",
            ComposerLabels.modelValue(session(modelId = "", providerId = ""), emptyList(), default),
        )
    }

    @Test
    fun theVariantSitsBesideTheModelName() {
        val models = listOf(
            ChatClient.ModelOption("big-pickle", "big-pickle", "opencode", "Big Pickle", listOf("high")),
        )
        assertEquals(
            "Big Pickle · high",
            ComposerLabels.modelValue(session(variant = "high"), models, null),
        )
    }

    @Test
    fun theAgentCatalogNameWinsOverTheId() {
        val agents = listOf(
            ChatClient.AgentOption("build", "Build", "The default agent.", "primary"),
        )
        assertEquals("Build", ComposerLabels.agentValue(session(agent = "build"), agents))
    }

    @Test
    fun anUnknownAgentFallsBackToItsReadableId() {
        assertEquals("Plan Mode", ComposerLabels.agentValue(session(agent = "plan-mode"), emptyList()))
    }
}
