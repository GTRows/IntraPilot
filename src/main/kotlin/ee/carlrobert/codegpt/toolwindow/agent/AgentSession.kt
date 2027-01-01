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

    @Volatile internal var delegation = ee.carlrobert.codegpt.agent.Delegation()
    internal val contextBudget = ee.carlrobert.codegpt.agent.context.ContextRequestBudget()
    @Transient internal val searchContinuation = ee.carlrobert.codegpt.agent.strategy.SearchContinuation()
    internal var manuallyNamed = false
    internal var awaitingTitle = displayName.isBlank() || mode == AgentRunMode.PLAN
    @Volatile internal var verification = ""
    @Volatile internal var scheduled = false
    @Volatile internal var initialCategory = ""
    @Volatile internal var recentTurns = 2
    @Volatile internal var compactReason = "No compaction in this tab."
    @Volatile internal var pinnedContext: String? = null
    @Volatile private var recentAnswers: List<ee.carlrobert.codegpt.agent.NextPrompt.Turn>? = null

    internal fun suggestionHistory() = recentAnswers ?: ee.carlrobert.codegpt.agent.NextPrompt.history(conversation)

    internal fun rememberAnswer(question: String, answer: String) {
        val turn = ee.carlrobert.codegpt.agent.NextPrompt.turn(question, answer) ?: return
        recentAnswers = suggestionHistory().takeLast(2) + turn
    }

    @Volatile internal var taskGoal: String? = null
    internal val childCheckpoints = ee.carlrobert.codegpt.agent.ChildCheckpoints()
    internal val modelChoice = SessionModelChoice()

    internal fun fork(
        project: com.intellij.openapi.project.Project,
        target: Conversation = Conversation(),
        history: List<PromptMessage>? = null,
        targetMode: AgentRunMode = mode
    ): AgentSession {
        val next = AgentSession(
            java.util.UUID.randomUUID().toString(),
            target.apply { isTemporary = isTemporary || this@AgentSession.conversation.isTemporary || targetMode == AgentRunMode.PLAN },
            seededMessageHistory = history,
            mode = targetMode,
            ruleSource = ruleSource
        )
        next.modelChoice.selectionId = modelChoice.selectionId
        next.delegation = delegation
        next.recentTurns = recentTurns
        val files = ee.carlrobert.codegpt.agent.tools.SessionWriteScope.get(project, sessionId)
        if (files != null) ee.carlrobert.codegpt.agent.tools.SessionWriteScope.set(project, next.sessionId, files)
        return next
    }

    internal val temporaryCheckpointStorage =
        if (conversation.isTemporary) InMemoryPersistenceStorageProvider() else null

    internal val temporaryAgentId =
        if (temporaryCheckpointStorage != null) TEMPORARY_AGENT_PREFIX + sessionId else null

    internal companion object {
        const val TEMPORARY_AGENT_PREFIX = "temporary-"
    }
}
