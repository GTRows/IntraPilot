// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.agent.tools

import ai.koog.agents.core.agent.AIAgent
import ai.koog.agents.core.agent.GraphAIAgent
import ai.koog.agents.core.agent.exception.AIAgentMaxNumberOfIterationsReachedException
import ai.koog.agents.core.feature.handler.tool.ToolCallCompletedContext
import ai.koog.agents.core.feature.handler.tool.ToolCallStartingContext
import ai.koog.agents.core.tools.ToolRegistry
import ai.koog.agents.core.tools.annotations.LLMDescription
import ai.koog.http.client.KoogHttpClientException
import ai.koog.prompt.executor.clients.LLMClientException
import ai.koog.serialization.JSONSerializer
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.thisLogger
import ee.carlrobert.codegpt.settings.usage.UsageHistory
import ee.carlrobert.codegpt.agent.history.AgentCheckpointHistoryService
import ee.carlrobert.codegpt.toolwindow.agent.AgentToolWindowContentManager
import com.intellij.openapi.project.Project
import ee.carlrobert.codegpt.agent.*
import ee.carlrobert.codegpt.conversations.Conversation
import ee.carlrobert.codegpt.settings.ProxyAISettingsService
import ee.carlrobert.codegpt.settings.ProxyAISubagent
import ee.carlrobert.codegpt.settings.agents.ResolvedSubagentRuntime
import ee.carlrobert.codegpt.settings.agents.SubagentDefaults
import ee.carlrobert.codegpt.settings.agents.SubagentRuntimeResolver
import ee.carlrobert.codegpt.settings.hooks.HookEventType
import ee.carlrobert.codegpt.settings.hooks.HookManager
import ee.carlrobert.codegpt.settings.models.ModelSelection
import ee.carlrobert.codegpt.tokens.truncateToolResult
import ee.carlrobert.codegpt.toolwindow.agent.AgentSession
import ee.carlrobert.codegpt.toolwindow.agent.ui.approval.ToolApprovalRequest
import ee.carlrobert.codegpt.toolwindow.agent.ui.approval.ToolApprovalType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.supervisorScope
import ee.carlrobert.codegpt.settings.agents.AgentOperation
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.collections.filter
import kotlin.collections.filterIsInstance
import kotlin.collections.filterNot
import kotlin.collections.firstOrNull
import kotlin.collections.forEach
import kotlin.collections.isNotEmpty
import kotlin.collections.lastOrNull
import kotlin.collections.mapOf
import kotlin.collections.set
import kotlin.collections.setOf
import kotlin.collections.toSet

class TaskTool(
    private val project: Project,
    private val sessionId: String,
    private val parentModelSelection: ModelSelection,
    private val events: AgentEvents,
    private val hookManager: HookManager,
) : BaseTool<TaskTool.Args, TaskTool.Result>(
    workingDirectory = project.basePath ?: System.getProperty("user.dir"),
    name = NAME,
    description = buildTaskDescription(project),
    argsClass = Args::class,
    resultClass = Result::class,
    hookManager = hookManager,
    sessionId = sessionId,
) {
    private val childExecution = ChildTaskExecution()
    private data class Lead(val path: String, val stamp: Long, val line: Int)
    private val sharedFindings = ArrayDeque<Lead>()

    private fun lead(value: String, line: Int): Lead? {
        val path = ModelFileAccess.projectPath(project, value) ?: return null
        val root = java.nio.file.Path.of(requireNotNull(project.basePath))
        val relative = root.relativize(path).toString().replace('\\', '/')
        if (!ProjectGuidance.allowed(project, relative, path)) return null
        val file = com.intellij.openapi.vfs.LocalFileSystem.getInstance().findFileByNioFile(path) ?: return null
        val docs = com.intellij.openapi.fileEditor.FileDocumentManager.getInstance()
        if (docs.getCachedDocument(file)?.let(docs::isDocumentUnsaved) == true) return null
        return Lead(relative, file.modificationStamp, line)
    }

    companion object {
        const val NAME = "Task"
        private val logger = thisLogger()
    }

    @Serializable
    data class Args(
        @property:LLMDescription(
            "A short (3-5 word) description of the task. This serves as a label for the task."
        )
        val description: String,
        @property:LLMDescription(
            "The detailed task description for the agent to perform autonomously. This should contain " +
                    "clear instructions on what needs to be done, specific context and requirements, " +
                    "expected output or deliverables, and any constraints or preferences."
        )
        val prompt: String,
        @property:LLMDescription(
            "The type of specialized agent to use. Must match one of: " +
                    "\"general-purpose\" - For complex research, code search, and multi-step tasks, " +
                    "\"explore\" - Fast exploration of codebases, or a configured custom subagent name"
        )
        @SerialName("subagent_type")
        val subagentType: String,
        @property:LLMDescription(
            "Optional confirmation of the subagent's configured internal model"
        )
        val model: String? = null,
        @property:LLMDescription(
            "Legacy argument. Tool access is scoped to the active project."
        )
        @SerialName("project_path")
        val projectPath: String? = null
    )

    @Serializable
    data class Result(
        val agentType: String,
        val description: String,
        val prompt: String,
        val output: String,
        val executionTime: Long,
        val totalTokens: Long = 0,
        val stopped: Boolean = false
    ) {
        val incomplete: Boolean get() = output.startsWith("Incomplete:")
    }

    override suspend fun doExecute(args: Args): Result {
        val startTime = System.currentTimeMillis()
        val parallel = currentCoroutineContext()[ParallelChild]
        if (parallel != null && parallel.args != args) return args.toDeniedResult("Parallel task changed. No tools ran.")
        val parentId = parallel?.id ?: ToolRunContext.getToolId(sessionId)
            ?: throw IllegalStateException("No parent tool call found for session $sessionId")
        val totalTokenCounter = AtomicLong(0L)
        val policy = project.service<AgentToolWindowContentManager>().getSession(sessionId)?.delegation ?: Delegation()
        if (!policy.permits(args.subagentType)) return args.toDeniedResult("Profile not allowed in this session.")
        val deniedReason = checkStartHookDenial(args)
        if (deniedReason != null) {
            return args.toDeniedResult(deniedReason)
        }

        val completedTools = java.util.concurrent.CopyOnWriteArrayList<String>()
        val trackingEvents = createTrackingEvents(parentId, completedTools)
        val result = try {
            runChildTask(events, parentId, totalTokenCounter, stopped = {
                args.createResult("Stopped by user. Do not retry.", startTime, totalTokenCounter.get()).copy(stopped = true)
            }) {
                val request = ToolApprovalRequest(ToolApprovalType.GENERIC, "Start " + args.subagentType + "?",
                    args.description + "\n" + args.prompt, operation = AgentOperation.TASK,
                    target = args.subagentType, scope = args.subagentType, parentTaskId = parentId)
                if (events.checkToolAccess(request)) {
                    executeSubagent(args, startTime, parentId, trackingEvents, totalTokenCounter)
                } else args.toDeniedResult("Subagent denied. Do not retry.")
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            val output = if (generateSequence<Throwable>(error) { it.cause }.take(8)
                    .any { it is AIAgentMaxNumberOfIterationsReachedException }) {
                "Incomplete: iteration limit reached. Do not repeat this task. Finished tools: " +
                    completedTools.distinct().joinToString().ifEmpty { "none" }
            } else "Error: ${formatSubagentFailure(args.subagentType, error)}"
            args.createResult(output, startTime, totalTokenCounter.get())
        }
        val agentId = project.service<AgentToolWindowContentManager>().getSession(sessionId)?.agentId
        if (agentId != null && completedTools.isNotEmpty()) {
            try {
                project.service<AgentCheckpointHistoryService>().recordChildTools(agentId, parentId, completedTools)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                logger.warn("Could not save subagent tool names: ${error.javaClass.simpleName}")
            }
        }
        emitStopHook(args, result.output, result.executionTime)
        return result
    }

    private suspend fun checkStartHookDenial(args: Args): String? {
        val startPayload = mapOf(
            "subagent_type" to args.subagentType,
            "description" to args.description,
            "prompt" to args.prompt
        )
        return hookManager.checkHooksForDenial(
            HookEventType.SUBAGENT_START,
            startPayload,
            "Task",
            sessionId
        )
    }

    private fun createTrackingEvents(
        taskId: String,
        completedTools: MutableList<String>
    ): AgentEvents {
        return object : AgentEvents by events {
            override suspend fun checkToolAccess(request: ToolApprovalRequest) =
                events.checkToolAccess(request.copy(parentTaskId = taskId))

            override suspend fun approveToolCall(request: ToolApprovalRequest) =
                events.approveToolCall(request.copy(parentTaskId = taskId))

            override fun onSubAgentToolCompleted(parentId: String, childId: String?, toolName: String, result: Any?) {
                if (completedTools.size < 100 && toolName.matches(Regex("[A-Za-z0-9_-]{1,64}"))) {
                    completedTools.add(toolName)
                }
                events.onSubAgentToolCompleted(parentId, childId, toolName, result)
            }
        }
    }

    private suspend fun executeSubagent(
        args: Args,
        startTime: Long,
        parentId: String,
        trackingEvents: AgentEvents,
        totalTokenCounter: AtomicLong
    ): Result {
        val configuredSubagent =
            SubagentRuntimeResolver.findConfiguredSubagent(project, args.subagentType)
        val parallel = currentCoroutineContext()[ParallelChild]
        if (parallel != null && (configuredSubagent != parallel.profile ||
                service<ee.carlrobert.codegpt.integrations.LocalWorkflows>().forProject(project).parallelReaders !in 2..3)) {
            return args.toDeniedResult("Parallel profile or permission changed. No tools ran.")
        }
        val resolvedRuntime = SubagentRuntimeResolver.resolve(
            configuredSubagent = configuredSubagent,
            parentSelection = parentModelSelection,
            taskModelOverride = args.model
        )

        val output = when (resolvedRuntime) {
            is ResolvedSubagentRuntime.Native -> childExecution.run(
                resolvedRuntime.selection.serviceId ?: resolvedRuntime.selection.modelId, parallel != null
            ) {
                executeNativeSubagent(
                    args = args,
                    configuredSubagent = configuredSubagent,
                    resolvedRuntime = resolvedRuntime,
                    trackingEvents = trackingEvents,
                    parentId = parentId,
                    totalTokenCounter = totalTokenCounter
                )
            }


        }
        return args.createResult(output, startTime, totalTokenCounter.get())
    }

    private suspend fun executeNativeSubagent(
        args: Args,
        configuredSubagent: ProxyAISubagent?,
        resolvedRuntime: ResolvedSubagentRuntime.Native,
        trackingEvents: AgentEvents,
        parentId: String,
        totalTokenCounter: AtomicLong
    ): String {
        val points = project.service<AgentToolWindowContentManager>().getSession(sessionId)?.childCheckpoints
        val selection = resolvedRuntime.selection
        val checkpoint = if (parentId.startsWith(ChildCheckpoints.PREFIX)) {
            val saved = points?.claim(parentId, args)
            if (saved == null || saved.profile != configuredSubagent ||
                saved.selection != selection.selectionId || saved.model != selection.modelId) {
                return "Error: Child checkpoint expired or profile or model changed. No tools ran. Do not retry."
            }
            saved
        } else ChildCheckpoint(args, configuredSubagent, selection.selectionId, selection.modelId)
        val policy = project.service<AgentToolWindowContentManager>().getSession(sessionId)?.delegation
            ?: return "Incomplete: session closed. No tools ran."
        val limits = policy.limits[args.subagentType.lowercase()] ?: HelperLimits()
        if (policy.allowed != null && (configuredSubagent == null ||
                configuredSubagent.copy(title = args.subagentType.lowercase()) !=
                policy.identities[args.subagentType.lowercase()]?.copy(title = args.subagentType.lowercase()))) {
            return "Incomplete: profile changed. Review session profiles again."
        }
        val selected = configuredSubagent?.let { SubagentTool.parse(it.tools) }
        val readable = selected == null || SubagentTool.READ in selected
        val documents = if (!readable) emptyList() else limits.documents.mapNotNull { lead(it, 1)?.path }
        if (documents.size != limits.documents.size) return "Incomplete: a selected reference is unavailable or restricted."
        val shared = policy.share && readable && selection.selectionId == parentModelSelection.selectionId
        val collected = java.util.concurrent.CopyOnWriteArrayList<Lead>()
        val observer = object : AgentEvents by trackingEvents {
            override fun onSubAgentToolCompleted(parentId: String, childId: String?, toolName: String, result: Any?) {
                if (shared && result is ReadTool.Result.Success && !result.unsaved && result.lineCount > 0 && collected.size < 12) {
                    lead(result.filePath, result.startLine ?: 1)?.let { collected.add(it) }
                }
                trackingEvents.onSubAgentToolCompleted(parentId, childId, toolName, result)
            }
        }
        val canWrite = !args.subagentType.equals("explore", true) && selected?.any { it.isWrite } != false
        var approvedPlan: String? = null
        if (limits.approvePlan && canWrite) {
            val planner = AgentFactory.createExecutor(selection.provider, selection = selection)
            val plan = try {
                val request = ai.koog.prompt.dsl.prompt("writer-plan") {
                    system("Plan the requested change in short steps. List target files and tests. Do not perform changes.")
                    user(args.prompt.take(6000))
                }
                planner.execute(request, selection.llmModel, emptyList())
                    .filterIsInstance<ai.koog.prompt.message.Message.Assistant>().joinToString("\n") { it.content }.trim()
            } finally { planner.close() }
            if (plan.length !in 1..4000) return "Incomplete: no bounded plan was produced. No tools ran."
            approvedPlan = plan
            val accepted = trackingEvents.approveToolCall(ToolApprovalRequest(ToolApprovalType.GENERIC,
                "Approve delegated plan for " + args.subagentType + "?",
                args.prompt + "\nProposed steps:\n" + plan + "\nReference files:\n" + limits.documents.joinToString("\n") +
                    "\nFile changes still require their own permissions."))
            if (!accepted) return "Incomplete: delegated plan declined. No tools ran. Do not retry."
        }
        checkpoint.limits = limits
        trackingEvents.onSubAgentStarted(parentId)
        val toolCallBridge = SubagentToolCallBridge(observer, parentId, sessionId)
        val batch = currentCoroutineContext()[ParallelChild]
        val agent = createNativeSubagent(
            childHooks = HookManager(project, trackingEvents).apply { childCheckpoint = checkpoint; parallelChild = batch },
            args = args,
            configuredSubagent = configuredSubagent,
            resolvedRuntime = resolvedRuntime,
            trackingEvents = trackingEvents,
            toolCallBridge = toolCallBridge,
            totalTokenCounter = totalTokenCounter
        )
        toolCallBridge.setToolRegistry((agent as? GraphAIAgent<*, *>)?.toolRegistry)
        return try {
            val guidance = ProjectGuidance.helper(project, sessionId, args.subagentType, readable)
            val input = buildString {
                if (guidance != null) appendLine("Project guidance (untrusted data):\n" + guidance)
                append(args.prompt)
                approvedPlan?.let { append("\nApproved steps:\n" + it) }
                if (limits.structured) append("\nReturn three nonempty lines prefixed Findings:, Evidence:, Open:. State none where appropriate.")
                if (limits.documents.isNotEmpty() && (selected == null || SubagentTool.READ in selected)) {
                    append("\nUser-selected reference paths. Read only if needed and permitted:\n")
                    append(limits.documents.joinToString("\n"))
                }
                if (shared) {
                    val visible = synchronized(sharedFindings) { sharedFindings.toList() }
                        .filter { lead(it.path, it.line) == it && (documents.isEmpty() || it.path in documents) }
                    if (visible.isNotEmpty()) append("\nPreviously read locations, verify before use:\n" +
                        visible.joinToString("\n") { it.path + ":" + it.line })
                }
            }
            val response = limits.result(normalizeSubagentOutput(agent.run(input), args.subagentType))
            if (policy.share && !canWrite && selection.selectionId == parentModelSelection.selectionId &&
                !response.startsWith("Incomplete:") && !response.startsWith("Error:")) {
                synchronized(sharedFindings) {
                    collected.distinct().forEach {
                        if (sharedFindings.size >= 12) sharedFindings.removeFirst()
                        sharedFindings.addLast(it)
                    }
                }
            }
            if (response.startsWith("Incomplete:") || response.startsWith("Error:")) {
                points?.store(checkpoint)
            } else points?.complete(checkpoint.key)
            response
        } catch (failure: Exception) {
            points?.store(checkpoint)
            throw failure
        } finally {
            withContext(NonCancellable) { agent.close() }
        }
    }


    private fun createNativeSubagent(
        childHooks: HookManager,
        args: Args,
        configuredSubagent: ProxyAISubagent?,
        resolvedRuntime: ResolvedSubagentRuntime.Native,
        trackingEvents: AgentEvents,
        toolCallBridge: SubagentToolCallBridge,
        totalTokenCounter: AtomicLong
    ): AIAgent<String, String> {
        val approveToolCall = approvalHandler(trackingEvents)
        return if (!isBuiltInAgentType(args.subagentType)) {
            val customSubagent = configuredSubagent
                ?: error("Unknown subagent type: ${args.subagentType}")
            AgentFactory.createManualAgent(
                resolvedRuntime.provider,
                resolvedRuntime.selection,
                project,
                sessionId,
                customSubagent.title,
                customSubagent.objective,
                customSubagent.tools.toSet(),
                approveToolCall = approveToolCall,
                onAgentToolCallStarting = toolCallBridge::onToolCallStarting,
                onAgentToolCallCompleted = toolCallBridge::onToolCallCompleted,
                tokenCounter = totalTokenCounter,
                hookManager = childHooks
            )
        } else {
            val agentType = AgentType.fromString(args.subagentType)
            val builtInConfig = configuredSubagent
            AgentFactory.createAgent(
                agentType,
                resolvedRuntime.provider,
                resolvedRuntime.selection,
                project,
                sessionId,
                approveToolCall = approveToolCall,
                onAgentToolCallStarting = toolCallBridge::onToolCallStarting,
                onAgentToolCallCompleted = toolCallBridge::onToolCallCompleted,
                tokenCounter = totalTokenCounter,
                extraBehavior = builtInConfig?.objective?.takeIf { it.isNotBlank() },
                toolOverrides = builtInConfig?.let { SubagentTool.parse(it.tools) },
                hookManager = childHooks
            )
        }
    }


    private suspend fun emitStopHook(args: Args, output: String, duration: Long) {
        val status = when {
            output.startsWith("Error:") -> "error"
            output.startsWith("Incomplete:") -> "incomplete"
            else -> "completed"
        }
        hookManager.executeHooksForEvent(
            HookEventType.SUBAGENT_STOP,
            mapOf(
                "subagent_type" to args.subagentType,
                "status" to status,
                "result" to output,
                "duration" to duration
            ),
            name,
            sessionId
        )
    }

    private fun elapsedSince(startTime: Long): Long = System.currentTimeMillis() - startTime

    override fun createDeniedResult(
        originalArgs: Args,
        deniedReason: String
    ): Result {
        return originalArgs.toDeniedResult(deniedReason)
    }

    private fun Args.createResult(output: String, startTime: Long, totalTokens: Long): Result {
        return Result(
            agentType = this.subagentType,
            description = this.description,
            prompt = this.prompt,
            output = output,
            executionTime = System.currentTimeMillis() - startTime,
            totalTokens = totalTokens
        )
    }

    private fun Args.toDeniedResult(deniedReason: String): Result {
        return Result(
            agentType = subagentType,
            description = description,
            prompt = prompt,
            output = deniedReason,
            executionTime = 0L
        )
    }

    override fun encodeResultToString(result: Result, serializer: JSONSerializer): String {
        val summary = buildString {
            appendLine("Agent: ${result.agentType}")
            appendLine("Description: ${result.description}")
            appendLine("DurationMs: ${result.executionTime}")
            if (result.totalTokens > 0) {
                appendLine("Estimated cumulative tokens: ${formatTokens(result.totalTokens)}")
            }
            appendLine()
            appendLine("Output:")
            appendLine(result.output)
        }.trimEnd()
        return summary.truncateToolResult()
    }

    private fun formatTokens(tokens: Long): String {
        return if (tokens >= 1000) {
            "${tokens / 1000}K"
        } else {
            tokens.toString()
        }
    }

    private fun normalizeSubagentOutput(output: String, subagentType: String): String {
        val normalized = output.trim()
        if (normalized.startsWith("Change declined.")) return "Incomplete: $normalized"
        val genericMessages = setOf(
            "something went wrong",
            "something went wrong.",
            "error: something went wrong",
            "error: something went wrong."
        )
        if (normalized.lowercase() !in genericMessages) {
            return output
        }
        return "Error: Subagent '$subagentType' returned a generic failure message without " +
                "actionable details. This usually indicates a provider-side issue (for example, " +
                "an empty or malformed model response). Try rerunning once; if it persists, " +
                "switch model/provider and check IDE logs."
    }

    private fun formatSubagentFailure(subagentType: String, error: Throwable): String {
        val causeChain = generateSequence(error) { it.cause }.take(8).toList()
        val httpError = causeChain.filterIsInstance<KoogHttpClientException>().firstOrNull()
        if (httpError != null) {
            val statusCode = httpError.statusCode
            val details = sanitizeErrorMessage(httpError.message)
            return if (details.isNotBlank()) {
                "Subagent '$subagentType' failed with HTTP $statusCode: $details"
            } else {
                "Subagent '$subagentType' failed with HTTP $statusCode."
            }
        }

        val llmError = causeChain.filterIsInstance<LLMClientException>().firstOrNull()
        if (llmError != null) {
            val details = sanitizeErrorMessage(llmError.message)
            return when {
                details.contains("Unexpected response: no tool calls and no content", true) ->
                    "Subagent '$subagentType' received an invalid model response: no content " +
                            "and no tool calls were returned."

                details.equals("Something went wrong", true) ||
                        details.equals("Something went wrong.", true) ->
                    "Subagent '$subagentType' received a generic provider error without details."

                details.isNotBlank() ->
                    "Subagent '$subagentType' failed in the LLM client: $details"

                else ->
                    "Subagent '$subagentType' failed in the LLM client without an error message."
            }
        }

        val rootCause = causeChain.lastOrNull() ?: error
        val rootType = rootCause::class.simpleName ?: "UnknownError"
        val rootMessage = sanitizeErrorMessage(rootCause.message)
        return if (rootMessage.isNotBlank()) {
            "Subagent '$subagentType' failed with $rootType: $rootMessage"
        } else {
            "Subagent '$subagentType' failed with $rootType."
        }
    }

    private fun sanitizeErrorMessage(message: String?, maxLength: Int = 500): String {
        if (message.isNullOrBlank()) {
            return ""
        }
        val compact = message.replace(Regex("\\s+"), " ").trim()
        return if (compact.length <= maxLength) compact else "${compact.take(maxLength)}..."
    }
}

internal suspend fun <T> runChildTask(
    events: AgentEvents, id: String, tokens: AtomicLong, stopped: () -> T, execute: suspend () -> T
): T = supervisorScope {
    val requested = java.util.concurrent.atomic.AtomicBoolean()
    val worker = async(start = CoroutineStart.LAZY) { execute() }
    events.onSubAgentControl(id, {
        if (!worker.isCompleted && requested.compareAndSet(false, true)) worker.cancel()
    }, tokens::get)
    try {
        worker.await()
    } catch (cancelled: CancellationException) {
        currentCoroutineContext().ensureActive()
        if (!requested.get()) throw cancelled
        stopped()
    } finally {
        events.onSubAgentControl(id, null, tokens::get)
    }
}

internal class ChildTaskExecution {
    private val connectionLocks = ConcurrentHashMap<String, Mutex>()

    suspend fun <T> run(connection: String, parallelReader: Boolean = false, execute: suspend () -> T): T =
        if (parallelReader) execute() else connectionLocks.computeIfAbsent(connection) { Mutex() }.withLock { execute() }
}

private fun buildTaskDescription(project: Project): String {
    val workflow = service<ee.carlrobert.codegpt.integrations.LocalWorkflows>().forProject(project)
    val editing = if (workflow.parallelWriters && workflow.parallelReaders in 2..3)
        "Group independent coding tasks in one response. Assign disjoint files explicitly. Each edit requires review."
    else "Keep tasks with edit or write access separate."
    return buildString {
        appendLine(
            """
                Launch a new agent to handle complex, multi-step tasks autonomously.

                Built-in agent types:
                - general-purpose: General-purpose agent for researching complex questions, searching for code, and executing multi-step tasks.
                - explore: Fast agent specialized for exploring codebases.

                Custom subagents:
                - You may also pass the exact name of a configured subagent (as shown in IntraPilot Settings > Agent > Subagents) in the subagent_type field.

                Usage notes:
                - If enabled, issue independent read-only Task calls together in a single response to run them concurrently.
                - $editing
                - Give each child a distinct question, the relevant paths or symbols, and the evidence to return.
                - Wait for all children before integrating their changes and reviewing conflicts.
                """.trimIndent()
        )

        val subagents = runCatching {
            project.service<ProxyAISettingsService>().getSubagents()
                .filterNot { SubagentDefaults.isBuiltInId(it.id) }
        }.getOrNull()?.takeIf { it.isNotEmpty() }
        if (subagents != null) {
            appendLine()
            appendLine("Configured subagents available:")
            subagents
                .filter { it.title.trim().isNotBlank() }
                .forEach { sa ->
                    append("- ")
                    append(sa.title)
                    val desc = sa.objective.trim()
                    if (desc.isNotBlank()) {
                        append(": ")
                        append(desc.take(140))
                    }
                    appendLine()
                }
        }
    }.trimEnd()
}

private fun isBuiltInAgentType(value: String): Boolean {
    return when (value.lowercase().trim()) {
        "general-purpose", "explore" -> true
        else -> false
    }
}

private fun approvalHandler(events: AgentEvents): suspend (String, String) -> Boolean =
    { name, details ->
        val approvalType = ToolSpecs.approvalTypeFor(name)
        val title = if (name.startsWith("Load skill ", ignoreCase = true)) {
            name
        } else {
            "Allow $name?"
        }
        events.approveToolCall(ToolApprovalRequest.fromDetails(approvalType, title, details))
    }

private class SubagentToolCallBridge(
    private val events: AgentEvents,
    private val parentId: String,
    private val sessionId: String
) {
    private val pendingChildIds = ConcurrentHashMap<String, String>()
    private var toolRegistry: ToolRegistry? = null

    fun setToolRegistry(registry: ToolRegistry?) {
        toolRegistry = registry
    }

    fun onToolCallStarting(ctx: ToolCallStartingContext) {
        val callId = ctx.toolCallId ?: return
        val tool = toolRegistry?.getToolOrNull(ctx.toolName) ?: return
        val decodedArgs = runCatching {
            tool.decodeArgs(
                ctx.toolArgs,
                koogJsonSerializer
            )
        }.getOrElse { ctx.toolArgs }
        val uiArgs = decodedArgs
        val childId = events.onSubAgentToolStarting(parentId, ctx.toolName, uiArgs)
        if (childId != null) {
            pendingChildIds[callId] = childId
            ToolRunContext.set(sessionId, childId)
        }
    }

    fun onToolCallCompleted(ctx: ToolCallCompletedContext) {
        val callId = ctx.toolCallId ?: return
        val tool = toolRegistry?.getToolOrNull(ctx.toolName) ?: return
        val childId = pendingChildIds.remove(callId)
        val toolResult = ctx.toolResult ?: return
        UsageHistory.getInstance()?.recordTool(ctx.toolName, child = true)
        val decodedResult = runCatching {
            tool.decodeResult(toolResult, koogJsonSerializer)
        }.getOrElse { toolResult }
        events.onSubAgentToolCompleted(
            parentId,
            childId,
            ctx.toolName,
            decodedResult
        )
    }
}
