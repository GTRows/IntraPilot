// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.toolwindow.agent

import ai.koog.agents.snapshot.providers.InMemoryPersistenceStorageProvider
import com.intellij.openapi.vfs.VirtualFile
import ee.carlrobert.codegpt.agent.AgentRunMode
import ee.carlrobert.codegpt.agent.AgentProjectRuleSource
import ee.carlrobert.codegpt.conversations.Conversation
import ee.carlrobert.codegpt.agent.history.CheckpointRef
import ee.carlrobert.codegpt.settings.models.SessionModelChoice
import ee.carlrobert.codegpt.settings.service.ServiceType
import ai.koog.prompt.message.Message as PromptMessage

data class AgentSession(
    val sessionId: String,
    val conversation: Conversation,
    var agentId: String? = null,
    var displayName: String = "",
    var serviceType: ServiceType? = null,
    var modelCode: String? = null,
    var resumeCheckpointRef: CheckpointRef? = null,
    var seededMessageHistory: List<PromptMessage>? = null,
    val referencedFiles: List<VirtualFile> = emptyList(),
    val createdAt: Long = System.currentTimeMillis(),
    var lastActiveAt: Long = System.currentTimeMillis(),
    val mode: AgentRunMode = AgentRunMode.BUILD,
    val ruleSource: AgentProjectRuleSource = AgentProjectRuleSource.AGENTS
) {
    init {
        require(mode != AgentRunMode.PLAN || conversation.isTemporary) { "Plan sessions must use temporary history" }
    }

    @Volatile internal var recentTurns = 2
    @Volatile internal var compactReason = "No compaction in this tab."
    @Volatile internal var pinnedContext: String? = null
    internal val modelChoice = SessionModelChoice()

    internal val temporaryCheckpointStorage =
        if (conversation.isTemporary) InMemoryPersistenceStorageProvider() else null

    internal val temporaryAgentId =
        if (temporaryCheckpointStorage != null) TEMPORARY_AGENT_PREFIX + sessionId else null

    internal companion object {
        const val TEMPORARY_AGENT_PREFIX = "temporary-"
    }
}
