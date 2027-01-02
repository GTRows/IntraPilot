// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.agent

import ai.koog.agents.core.agent.AIAgentService
import ai.koog.agents.core.agent.GraphAIAgentService
import ai.koog.agents.core.agent.config.AIAgentConfig
import ai.koog.agents.snapshot.feature.AgentCheckpointData
import ai.koog.agents.core.tools.Tool
import ai.koog.agents.core.tools.ToolRegistry
import ai.koog.agents.ext.tool.ExitTool
import ai.koog.agents.ext.tool.shell.ShellCommandConfirmation
import ai.koog.agents.features.eventHandler.feature.handleEvents
import ai.koog.agents.features.tokenizer.feature.MessageTokenizer
import ai.koog.agents.snapshot.feature.Persistence
import ai.koog.agents.snapshot.providers.PersistenceStorageProvider
import ai.koog.agents.snapshot.providers.filters.AgentCheckpointPredicateFilter
import ai.koog.prompt.dsl.prompt
import ai.koog.prompt.llm.LLModel
import ai.koog.prompt.message.Message
import ai.koog.prompt.message.RequestMetaInfo
import ai.koog.prompt.tokenizer.Tokenizer
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import ee.carlrobert.codegpt.settings.usage.UsageHistory
import ee.carlrobert.codegpt.EncodingManager
import ee.carlrobert.codegpt.agent.strategy.HistoryCompressionConfig
import ee.carlrobert.codegpt.agent.strategy.SingleRunStrategyProvider
import ee.carlrobert.codegpt.agent.strategy.buildHistoryTooBigPredicate
import ee.carlrobert.codegpt.agent.strategy.codeAgentCompression
import ee.carlrobert.codegpt.agent.tools.*
import ee.carlrobert.codegpt.settings.configuration.ConfigurationSettings
import ee.carlrobert.codegpt.settings.hooks.HookEventType
import ee.carlrobert.codegpt.settings.hooks.HookManager
import ee.carlrobert.codegpt.settings.models.ModelSelection
import ee.carlrobert.codegpt.agent.clients.shouldStreamCustomOpenAI
import ee.carlrobert.codegpt.settings.service.ServiceType
import ee.carlrobert.codegpt.toolwindow.agent.ui.approval.BashPayload
import ee.carlrobert.codegpt.toolwindow.agent.ui.approval.ToolApprovalRequest
import ee.carlrobert.codegpt.toolwindow.agent.ui.approval.ToolApprovalType
import ee.carlrobert.codegpt.util.ReasoningFrameTextAdapter
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.util.*
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Clock

data class ToolError(val message: String)

object ProxyAIAgent {
    // Only AgentService restores sanitized history. Never let the graph replay a saved tool node.
    internal class CheckpointSink(private val store: PersistenceStorageProvider<AgentCheckpointPredicateFilter>) :
        PersistenceStorageProvider<AgentCheckpointPredicateFilter> {
        override suspend fun getCheckpoints(sessionId: String, filter: AgentCheckpointPredicateFilter?) =
            emptyList<AgentCheckpointData>()

        override suspend fun getLatestCheckpoint(sessionId: String, filter: AgentCheckpointPredicateFilter?): AgentCheckpointData? = null

        override suspend fun saveCheckpoint(sessionId: String, agentCheckpointData: AgentCheckpointData) =
            store.saveCheckpoint(sessionId, agentCheckpointData)
    }


    // Koog requires an integer ceiling even for open-ended interactive sessions.
    internal fun iterationLimit(scheduled: Boolean?, delegated: Boolean): Int =
        if (scheduled == false && !delegated) Int.MAX_VALUE else 250

    private val logger = KotlinLogging.logger { }

    internal fun loadProjectInstructions(
        projectPath: String?, source: AgentProjectRuleSource = AgentProjectRuleSource.AGENTS
    ): String? {
        return runCatching {
            val access = ProjectFileAccess(projectPath)
            val path = access.resolve(source.fileName, creating = true)
            val snapshot = access.revision(path)
            access.decode(snapshot.bytes).trim().takeIf { it.isNotEmpty() }
        }.getOrNull()
    }

    internal fun createService(
        project: Project,
        checkpointStorage: PersistenceStorageProvider<AgentCheckpointPredicateFilter>,
        provider: ServiceType,
        events: AgentEvents,
        sessionId: String,
        pendingMessages: ConcurrentHashMap<String, ArrayDeque<MessageWithContext>>,
        pendingRunContinuations: ConcurrentHashMap<String, PendingRunContinuation>,
        mode: AgentRunMode,
        modelSelection: ModelSelection,
        ruleSource: AgentProjectRuleSource,
    ): GraphAIAgentService<MessageWithContext, String> {
        val stream = shouldStreamCustomOpenAI(modelSelection)
        val projectInstructions = loadProjectInstructions(project.basePath, ruleSource)
        val pendingMessageQueue = pendingMessages.getOrPut(sessionId) { ArrayDeque() }
        val hookManager = HookManager(project, events)
        val agentModel = modelSelection.llmModel
        val executor = AgentFactory.createExecutor(provider, events, selection = modelSelection)
        val session = project.getService(ee.carlrobert.codegpt.toolwindow.agent.AgentToolWindowContentManager::class.java)
            .getSession(sessionId)
        val primary = session?.delegation?.primary
        val linkReader = if (primary == null && ee.carlrobert.codegpt.integrations.IntegrationReader.agentReadEnabled())
            ReadInternalLinksTool(project, sessionId, hookManager, traversal = { links, options, goal, delivery ->
                project.getService(ee.carlrobert.codegpt.integrations.WikiService::class.java)
                    .traverse(links, modelSelection, session?.conversation?.isTemporary != false, options, goal, delivery) {
                        events.onTextReceived("\n\n" + it + "\n")
                    }
            }, scoped = { links, options ->
                project.getService(ee.carlrobert.codegpt.integrations.WikiService::class.java)
                    .readLinks(links, modelSelection, session?.conversation?.isTemporary != false, options)
            }) else null
        val toolRegistry = createToolRegistry(
            linkReader = linkReader,
            project = project,
            events = events,
            sessionId = sessionId,
            parentModelSelection = modelSelection,
            hookManager = hookManager,
            mode = mode
        )
        return AIAgentService<MessageWithContext, String>(
            promptExecutor = executor,
            strategy = SingleRunStrategyProvider(linkReader).build(
                project,
                executor,
                pendingMessageQueue,
                HistoryCompressionConfig(
                    isLimitExceeded = buildHistoryTooBigPredicate(computeAvailableInput(agentModel)),
                    compressionStrategy = codeAgentCompression(executor, {
                        project.getService(ee.carlrobert.codegpt.toolwindow.agent.AgentToolWindowContentManager::class.java)
                            .getSession(sessionId)?.recentTurns ?: 1
                    }) {
                        project.getService(ee.carlrobert.codegpt.toolwindow.agent.AgentToolWindowContentManager::class.java)
                            .getSession(sessionId)?.compactReason = "Automatic: token count reached the available input limit."
                    }
                ),
                events,
                sessionId,
                provider,
                stream
            ),
            agentConfig = AIAgentConfig(
                prompt = prompt("proxyai-agent") {
                    val defaultPrompt = AgentSystemPrompts.createSystemPrompt(project, provider, modelSelection)
                    system(if (mode == AgentRunMode.PLAN) {
                        defaultPrompt + AgentSystemPrompts.PLAN_INSTRUCTION
                    } else defaultPrompt)

                    if (primary != null) user("Selected specialist instructions. Respect tool permissions.\n" + primary.objective.take(6000))
                    projectInstructions?.let {
                        message(
                            Message.User(
                                content = it,
                                metaInfo = RequestMetaInfo(
                                    Clock.System.now(),
                                    JsonObject(buildMap<String, JsonPrimitive> {
                                        put("cacheable", JsonPrimitive(true))
                                        put(AgentProjectRuleSource.METADATA_KEY, JsonPrimitive(ruleSource.fileName))
                                    })
                                )
                            )
                        )
                    }
                },
                model = agentModel,
                maxAgentIterations = iterationLimit(session?.scheduled, primary != null),
                serializer = koogJsonSerializer
            ),
            toolRegistry = toolRegistry
        ) {

            install(Persistence) {
                storage = CheckpointSink(checkpointStorage)
                enableAutomaticPersistence = true
            }
            install(PendingRunContinuationFeature) {
                this.sessionId = sessionId
                this.pendingContinuations = pendingRunContinuations
            }
            install(MessageTokenizer) {
                tokenizer = object : Tokenizer {
                    override fun countTokens(text: String): Int =
                        EncodingManager.getInstance().countTokens(text)
                }
                enableCaching = false
            }

            handleEvents {
                val toolCallToUiId: MutableMap<String, String> = HashMap()
                val anonymousToolIds: ArrayDeque<String> = ArrayDeque()
                val frameAdapter = ReasoningFrameTextAdapter()
                var streamedReasoningForCurrentNode = false

                onLLMStreamingFrameReceived { ctx ->
                    if (!stream) return@onLLMStreamingFrameReceived

                    val frameType = ctx.streamFrame::class.simpleName
                        ?: ctx.streamFrame::class.qualifiedName
                        ?: "unknown"
                    val chunks = frameAdapter.consume(ctx.streamFrame)
                    if (frameType.contains("Reasoning") && chunks.isNotEmpty()) {
                        streamedReasoningForCurrentNode = true
                    }

                    chunks.forEach { chunk ->
                        if (chunk.isNotEmpty()) {
                            events.onTextReceived(chunk)
                        }
                    }
                }

                onNodeExecutionCompleted { ctx ->
                    val output = (ctx.output as? List<*>) ?: emptyList<Any?>()
                    if (stream) {
                        if (!streamedReasoningForCurrentNode) {
                            output.forEach { msg ->
                                (msg as? Message.Reasoning)?.let {
                                    if (it.content.isNotBlank()) {
                                        events.onThinkingReceived(it.content)
                                    }
                                }
                            }
                        }
                        streamedReasoningForCurrentNode = false
                        return@onNodeExecutionCompleted
                    }

                    output.forEach { msg ->
                        (msg as? Message.Assistant)?.let {
                            events.onTextReceived(it.content)
                        }
                        (msg as? Message.Reasoning)?.let {
                            if (it.content.isNotBlank()) {
                                events.onThinkingReceived(it.content)
                            }
                        }
                    }
                }

                onNodeExecutionFailed { ctx ->
                    logger.error { "Agent node execution failed" }
                }

                onToolCallStarting { ctx ->
                    check(mode.allowsTool(ctx.toolName)) { "This tool is unavailable in Plan mode" }
                    val tool = toolRegistry.getToolOrNull(ctx.toolName)
                    if (tool == null) {
                        logger.warn { "Ignoring undefined tool call: ${ctx.toolName}" }
                        return@onToolCallStarting
                    }

                    val id = ctx.toolCallId ?: UUID.randomUUID().toString()
                    if (ctx.toolCallId == null) {
                        anonymousToolIds.addLast(id)
                    }
                    val decodedArgs =
                        ToolSpecs.decodeArgsOrNull(ctx.toolName, ctx.toolArgs)
                            ?: runCatching {
                                tool.decodeArgs(ctx.toolArgs, koogJsonSerializer)
                            }.getOrElse { ctx.toolArgs }
                    val uiArgs = decodedArgs
                    events.onToolStarting(id, ctx.toolName, uiArgs)
                    ToolRunContext.set(sessionId, id)
                }

                onToolCallCompleted { ctx ->
                    val tool = toolRegistry.getToolOrNull(ctx.toolName)
                    if (tool == null) {
                        logger.warn { "Ignoring undefined tool completion: ${ctx.toolName}" }
                        return@onToolCallCompleted
                    }

                    val toolResult = ctx.toolResult
                    if (toolResult == null) {
                        logger.warn { "Ignoring undefined tool result" }
                        return@onToolCallCompleted
                    }

                    UsageHistory.getInstance()?.recordTool(ctx.toolName, child = false)
                    val uiId = when {
                        ctx.toolCallId != null -> toolCallToUiId[ctx.toolCallId] ?: ctx.toolCallId
                        anonymousToolIds.isNotEmpty() -> anonymousToolIds.removeFirst()
                        else -> null
                    }
                    val result = ToolSpecs.decodeResultOrNull(
                        ctx.toolName,
                        toolResult
                    )
                        ?: runCatching {
                            tool.decodeResult(toolResult, koogJsonSerializer)
                        }.getOrElse { toolResult }
                    events.onToolCompleted(uiId, ctx.toolName, result)
                }

                onAgentCompleted { context ->
                    val incomplete = (context.result as? String)?.let {
                        it.startsWith("Incomplete:") || it.startsWith("Change declined.")
                    } == true
                    hookManager.executeHooksForEvent(
                        HookEventType.STOP,
                        mapOf(
                            "status" to if (incomplete) {
                                "incomplete"
                            } else "completed",
                            "agent_id" to context.agentId
                        ),
                        sessionId = sessionId
                    )
                    if (incomplete) events.onAgentIncomplete(context.agentId)
                    else events.onAgentCompleted(context.agentId)
                }

                onAgentExecutionFailed {
                    val isCancellationError =
                        generateSequence(it.throwable as Throwable?) { cause -> cause.cause }
                            .take(10)
                            .any { cause ->
                                cause is CancellationException && cause !is TimeoutCancellationException
                            }
                    if (isCancellationError) {
                        logger.debug { "Agent execution cancelled" }
                        return@onAgentExecutionFailed
                    }

                    logger.error { "Agent execution failed" }
                    hookManager.executeHooksForEvent(
                        HookEventType.STOP,
                        mapOf(
                            "status" to "error",
                            "agent_id" to it.agentId,
                            "error" to (it.throwable.message ?: "Unknown error")
                        ),
                        sessionId = sessionId
                    )
                    events.onAgentException(provider, it.throwable)
                }
            }
        }
    }


    internal fun createToolRegistry(
        linkReader: ReadInternalLinksTool?,
        project: Project,
        events: AgentEvents,
        sessionId: String,
        parentModelSelection: ModelSelection,
        hookManager: HookManager,
        mode: AgentRunMode
    ): ToolRegistry {
        val workingDirectory = project.basePath ?: System.getProperty("user.dir")
        val standardApproval = approvalHandler(events)
        val writeApproval = writeApprovalHandler(events)
        val genericApproval = genericApprovalHandler(events)
        val policy = project.getService(ee.carlrobert.codegpt.toolwindow.agent.AgentToolWindowContentManager::class.java)
            .getSession(sessionId)?.delegation ?: Delegation()
        val permitted = policy.tools()
        val workflows = service<ee.carlrobert.codegpt.integrations.LocalWorkflows>().forProject(project)
        val scheduled = project.getService(ee.carlrobert.codegpt.toolwindow.agent.AgentToolWindowContentManager::class.java)
            .getSession(sessionId)?.scheduled == true
        fun enabled(tool: SubagentTool) = permitted == null || tool in permitted
        return ToolRegistry {
            if (mode == AgentRunMode.BUILD && permitted == null &&
                ((!scheduled && (workflows.localGit || workflows.terminal || workflows.scheduling || workflows.worktrees)) || workflows.apps.any { it.enabled })) {
                tool(ee.carlrobert.codegpt.integrations.WorkflowTool(project, sessionId, hookManager, workflows, scheduled) { title, details ->
                    events.approveToolCall(ToolApprovalRequest(ToolApprovalType.GENERIC, title, details))
                })
            }
            if (scheduled) {
                tool(ExitTool)
                return@ToolRegistry
            }
            if (mode == AgentRunMode.BUILD && permitted == null && workflows.ide) {
                tool(ee.carlrobert.codegpt.agent.tools.IdeTool(project, sessionId, hookManager, events::approveToolCall))
            }
            if (linkReader != null) tool(linkReader)
            val wiki = ee.carlrobert.codegpt.integrations.wikiOptions(project)
            val confluence = ee.carlrobert.codegpt.integrations.IntegrationProvider.CONFLUENCE
            val available = ee.carlrobert.codegpt.integrations.IntegrationReader.searchSources()
            val topics = permitted == null && linkReader != null && wiki.interactive() &&
                available[confluence]?.readResource == true
            if (topics) {
                val research = ConfluenceResearchTool(project, sessionId, hookManager, parentModelSelection, wiki)
                requireNotNull(linkReader).research = research
                tool(research)
            }
            val sources = if (topics || wiki.enabled && wiki.mode == ee.carlrobert.codegpt.integrations.WikiMode.DIRECT)
                available - confluence else available
            if (permitted == null && sources.isNotEmpty()) tool(SearchInternalTool(project, sessionId, hookManager, sources, scoped = {
                    provider, connection, query, repository, options ->
                val temporary = project.getService(ee.carlrobert.codegpt.toolwindow.agent.AgentToolWindowContentManager::class.java)
                    .getSession(sessionId)?.conversation?.isTemporary != false
                project.getService(ee.carlrobert.codegpt.integrations.WikiService::class.java)
                    .search(provider, connection, query, repository, parentModelSelection, temporary, options)
            }))
            if (enabled(SubagentTool.READ)) tool(ReadTool(project, sessionId, hookManager) { ReadAllowance.current() })
            if (mode == AgentRunMode.BUILD) {
                if (enabled(SubagentTool.EDIT)) {
                    val editor = ConfirmingEditTool(EditTool(project, sessionId, hookManager), standardApproval)
                    tool(editor)
                    if (enabled(SubagentTool.READ)) {
                        tool(EditSymbolTool(editor))
                        editor.recoveryReader = ReadTool(project, sessionId, hookManager) { ReadAllowance.current() }
                        tool(MultiEditTool(editor, events::approveFileSet))
                    }
                }
                if (enabled(SubagentTool.WRITE)) tool(ConfirmingWriteTool(WriteTool(project, sessionId, hookManager, events::approveFileSet), writeApproval))
                if (enabled(SubagentTool.TODO_WRITE)) tool(TodoWriteTool(project, sessionId, hookManager))
                if (permitted == null && ee.carlrobert.codegpt.integrations.ReviewRequests.enabled()) {
                    tool(ee.carlrobert.codegpt.agent.tools.PullRequestTool(project, sessionId, hookManager) { title, details ->
                        events.approveToolCall(ToolApprovalRequest(ToolApprovalType.GENERIC, title, details,
                            operation = ee.carlrobert.codegpt.settings.agents.AgentOperation.REVIEW))
                    })
                }
            }
            if (permitted == null) tool(AskUserQuestionTool(workingDirectory, sessionId, hookManager, events))
            tool(ExitTool)
            if (enabled(SubagentTool.INTELLIJ_SEARCH)) tool(IntelliJSearchTool(project, sessionId, hookManager))
            if (enabled(SubagentTool.DIAGNOSTICS)) tool(DiagnosticsTool(project, sessionId, hookManager))
            if (mode == AgentRunMode.BUILD) {
                if (enabled(SubagentTool.LOAD_SKILL)) tool(LoadSkillTool(project, sessionId, hookManager, approve = genericApproval))
                if (permitted == null && policy.allowed?.isEmpty() != true) tool(TaskTool(project, sessionId, parentModelSelection, events, hookManager))
            }
        }
    }

    private fun approvalHandler(events: AgentEvents): suspend (String, String) -> Boolean =
        approvalHandler(events, ToolSpecs::approvalTypeFor)

    private fun writeApprovalHandler(events: AgentEvents): suspend (String, String) -> Boolean =
        approvalHandler(events) { name ->
            if (name.equals("Write", ignoreCase = true)) {
                ToolApprovalType.WRITE
            } else {
                ToolApprovalType.GENERIC
            }
        }

    private fun genericApprovalHandler(events: AgentEvents): suspend (String, String) -> Boolean =
        approvalHandler(events) { ToolApprovalType.GENERIC }

    private fun approvalHandler(
        events: AgentEvents,
        approvalType: (String) -> ToolApprovalType
    ): suspend (String, String) -> Boolean {
        return { name, details ->
            safeApprove(
                events = events,
                request = ToolApprovalRequest.fromDetails(
                    approvalType(name),
                    "Allow $name?",
                    details
                ),
                fallback = false
            )
        }
    }


    private suspend fun safeApprove(
        events: AgentEvents,
        request: ToolApprovalRequest,
        fallback: Boolean
    ): Boolean {
        return try {
            events.approveToolCall(request)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            fallback
        }
    }

    private fun computeAvailableInput(model: LLModel): Long {
        val contextLength = model.contextLength ?: 128_000L
        val outputLength = model.maxOutputTokens ?: 0L
        return (contextLength - outputLength).coerceAtLeast(1L)
    }
}
