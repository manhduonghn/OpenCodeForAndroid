package com.opencode.android

/**
 * Human labels for the composer's model and agent chips.
 *
 * A session only stores `providerID/modelID` and an agent id. The pickers fetch the server's
 * catalog once per directory, so the chip can show the proper name ("Big Pickle", "Build") while
 * still falling back to a readable form of the id before the catalog arrives.
 */
internal object ComposerLabels {

    /** `deepseek-v4.1-flash-free` → `Deepseek V4.1 Flash Free`. */
    fun fromIdentifier(value: String): String {
        val words = value
            .replace('-', ' ')
            .replace('_', ' ')
            .split(' ')
            .filter { it.isNotBlank() }
        if (words.isEmpty()) return ""
        return words.joinToString(" ") { word ->
            word.replaceFirstChar { it.uppercase() }
        }
    }

    fun modelName(
        modelId: String,
        providerId: String,
        models: List<ChatClient.ModelOption>,
        default: ChatClient.ModelOption?,
    ): String {
        val known = modelId
            .takeIf { it.isNotBlank() }
            ?.let { id ->
                models.firstOrNull { model ->
                    model.modelId == id &&
                        (providerId.isBlank() || model.providerId == providerId)
                }
            }
        val fallback = if (modelId.isBlank()) default else null
        val model = known ?: fallback
        return model?.label?.takeIf { it.isNotBlank() }
            ?: fromIdentifier(modelId).takeIf { it.isNotBlank() }
            ?: "Mặc định"
    }

    fun modelValue(
        session: ChatSession?,
        models: List<ChatClient.ModelOption>,
        default: ChatClient.ModelOption?,
    ): String {
        if (session == null) return "Mặc định"
        val name = modelName(session.modelId, session.providerId, models, default)
        val variant = session.variant?.takeIf { it.isNotBlank() && it != "default" }
        return if (variant == null) name else "$name · $variant"
    }

    fun modelProvider(
        session: ChatSession?,
        models: List<ChatClient.ModelOption>,
        default: ChatClient.ModelOption?,
    ): String {
        if (session == null) return ""
        val known = models.firstOrNull { model ->
            model.modelId == session.modelId &&
                (session.providerId.isBlank() || model.providerId == session.providerId)
        }
        return known?.providerId
            ?: session.providerId.takeIf { it.isNotBlank() }
            ?: default?.providerId
            ?: ""
    }

    fun agentName(agentId: String, agents: List<ChatClient.AgentOption>): String {
        val id = agentId.ifBlank { "build" }
        return agents.firstOrNull { it.id == id }?.name?.takeIf { it.isNotBlank() }
            ?: fromIdentifier(id).takeIf { it.isNotBlank() }
            ?: "Mặc định"
    }

    fun agentValue(session: ChatSession?, agents: List<ChatClient.AgentOption>): String =
        if (session == null) "Mặc định" else agentName(session.agent, agents)

    fun agentDescription(agentId: String, agents: List<ChatClient.AgentOption>): String {
        val id = agentId.ifBlank { "build" }
        return agents.firstOrNull { it.id == id }?.description.orEmpty()
    }
}
