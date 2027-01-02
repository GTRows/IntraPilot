// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.agent

import ee.carlrobert.codegpt.agent.history.CheckpointRef
import ee.carlrobert.codegpt.agent.tools.AskUserQuestionTool
import ee.carlrobert.codegpt.settings.service.ServiceType
import ee.carlrobert.codegpt.toolwindow.agent.ui.approval.ToolApprovalRequest
import java.util.UUID

interface AgentEvents {
    suspend fun projectGuidance(): String? = null
    fun onModelRequestStarted() {}
    fun onModelOutputDelta() {}
    fun onModelRequestFinished(outputTokens: Int?, completed: Boolean) {}
    fun cacheSample(input: Int?, cached: Int?) {}
    fun currentTaskGoal(): String? = null
    fun onTextReceived(text: String) {}
    fun onThinkingReceived(text: String) {}
    fun onThinkingDelta(text: String) {}
    fun onAgentCompleted(agentId: String) {}
    fun onAgentIncomplete(agentId: String) = onAgentCompleted(agentId)
    fun onPlanReady(messageId: UUID, answer: String) {}
    fun onToolStarting(id: String, toolName: String, args: Any?) {}
    fun onToolCompleted(id: String?, toolName: String, result: Any?) {}
    fun onSubAgentStarted(parentId: String) {}
    fun onSubAgentControl(parentId: String, stop: (() -> Unit)?, tokens: () -> Long) {}
    suspend fun checkToolAccess(request: ToolApprovalRequest): Boolean =
        if (request.operation?.default == ee.carlrobert.codegpt.settings.agents.AgentChoice.ALLOW) true
        else approveToolCall(request)

    fun onSubAgentToolStarting(parentId: String, toolName: String, args: Any?): String? = null
    fun onSubAgentToolCompleted(
        parentId: String,
        childId: String?,
        toolName: String,
        result: Any?
    ) {
    }

    fun onRetry(attempt: Int, maxAttempts: Int) {}
    fun onRetrySucceeded() {}
    fun onRunCheckpointUpdated(runMessageId: UUID, ref: CheckpointRef?) {}
    fun onSteeringAccepted(prompts: List<String>) {}
    fun onQueuedMessagesResolved(message: MessageWithContext? = null)
    fun onTokenUsageAvailable(tokenUsage: Long) {}
    fun onUsageAvailable(event: AgentUsageEvent) {
        onTokenUsageAvailable(event.usedTokens)
    }
    fun onAgentException(provider: ServiceType, throwable: Throwable) {}
    fun onHistoryCompressionStateChanged(isCompressing: Boolean) {}

    suspend fun approveFileSet(files: List<ee.carlrobert.codegpt.agent.rollback.RollbackDiffData>): Set<Int> = emptySet()

    suspend fun approveToolCall(request: ToolApprovalRequest): Boolean = false

    suspend fun askUserQuestions(model: AskUserQuestionTool.AskUserQuestionsModel): Map<String, String> =
        emptyMap()
}
