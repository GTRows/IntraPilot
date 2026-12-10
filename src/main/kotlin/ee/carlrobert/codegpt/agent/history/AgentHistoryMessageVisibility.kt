// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.agent.history

import ai.koog.prompt.message.Message as PromptMessage
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

private const val PINNED_CONTEXT_KEY = "intrapilot_pinned_context"
private const val PINNED_CONTEXT_PREFIX = "User-pinned context for this session:\n"
internal const val MAX_PINNED_CONTEXT_CHARS = 4_000

internal fun pinnedAgentContextMessage(text: String): PromptMessage.User? =
    text.takeIf { it.isNotBlank() && it.length <= MAX_PINNED_CONTEXT_CHARS }?.let {
        PromptMessage.User(
            PINNED_CONTEXT_PREFIX + it,
            ai.koog.prompt.message.RequestMetaInfo.Empty.copy(
                metadata = kotlinx.serialization.json.JsonObject(mapOf(PINNED_CONTEXT_KEY to JsonPrimitive(true)))
            )
        )
    }

internal fun isPinnedAgentContext(message: PromptMessage): Boolean =
    message is PromptMessage.User &&
        (message.metaInfo.metadata?.get(PINNED_CONTEXT_KEY) as? JsonPrimitive)?.booleanOrNull == true

internal fun latestPinnedContext(history: List<PromptMessage>): String? =
    history.lastOrNull(::isPinnedAgentContext)?.content?.removePrefix(PINNED_CONTEXT_PREFIX)

internal fun replacePinnedAgentContext(history: List<PromptMessage>, text: String): List<PromptMessage> {
    val remaining = history.filterNot(::isPinnedAgentContext)
    val pinned = pinnedAgentContextMessage(text) ?: return remaining
    val system = remaining.takeWhile { it is PromptMessage.System }
    return system + pinned + remaining.drop(system.size)
}

private const val CACHEABLE_METADATA_KEY = "cacheable"

internal fun shouldHideInAgentToolWindow(
    message: PromptMessage.User,
    projectInstructions: String? = null
): Boolean {
    return isCompactedContextSummary(message) || isPinnedAgentContext(message) ||
            isCacheableInstructionMessage(message) ||
            isProjectInstructionsMessage(message.content, projectInstructions)
}

internal fun isCompactedContextSummary(message: PromptMessage): Boolean =
    message is PromptMessage.User &&
        (message.metaInfo.metadata?.get(COMPACTED_CONTEXT_METADATA_KEY) as? JsonPrimitive)?.booleanOrNull == true

private fun isCacheableInstructionMessage(message: PromptMessage.User): Boolean {
    val cacheable = message.metaInfo.metadata
        ?.get(CACHEABLE_METADATA_KEY)
        ?.jsonPrimitive
        ?: return false

    return cacheable.booleanOrNull ?: (cacheable.contentOrNull?.equals("true", ignoreCase = true) == true)
}

private fun isProjectInstructionsMessage(text: String, projectInstructions: String?): Boolean {
    if (projectInstructions.isNullOrBlank()) {
        return false
    }
    return normalize(text) == normalize(projectInstructions)
}

private fun normalize(value: String): String {
    return value.replace("\\s+".toRegex(), " ").trim()
}
