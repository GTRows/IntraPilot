// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.agent.strategy

import ai.koog.agents.core.agent.config.AIAgentConfig
import ai.koog.agents.core.agent.entity.AIAgentGraphStrategy
import ai.koog.agents.core.agent.session.AIAgentLLMWriteSession
import ai.koog.agents.core.dsl.builder.AIAgentEdgeBuilderIntermediate
import ai.koog.agents.core.dsl.builder.EdgeTransformationDslMarker
import ai.koog.agents.core.dsl.builder.node
import ai.koog.agents.core.dsl.builder.strategy
import ai.koog.agents.core.dsl.extension.*
import ai.koog.agents.core.environment.ReceivedToolResult
import ai.koog.agents.core.environment.ToolResultKind
import ai.koog.agents.core.feature.model.AIAgentError
import ai.koog.serialization.JSONObject
import ee.carlrobert.codegpt.agent.ToolRunProgress
import ee.carlrobert.codegpt.agent.ToolSpecs
import ee.carlrobert.codegpt.agent.tools.IntelliJSearchTool
import ee.carlrobert.codegpt.agent.ReadAllowance
import ee.carlrobert.codegpt.agent.tools.EditTool
import ee.carlrobert.codegpt.agent.tools.ReadTool
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import ai.koog.agents.core.environment.result
import ai.koog.agents.ext.tool.ExitTool
import ai.koog.agents.features.tokenizer.feature.tokenizer
import ai.koog.prompt.dsl.Prompt
import ai.koog.prompt.executor.model.PromptExecutor
import ai.koog.prompt.llm.LLMProvider
import ai.koog.prompt.message.Message
import ai.koog.prompt.streaming.StreamFrame
import ai.koog.prompt.streaming.toMessageResponses
import ai.koog.prompt.tokenizer.PromptTokenizer
import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import com.intellij.openapi.project.Project
import com.intellij.openapi.components.service
import ee.carlrobert.codegpt.toolwindow.agent.AgentToolWindowContentManager
import com.intellij.openapi.vfs.LocalFileSystem
import ee.carlrobert.codegpt.ReferencedFile
import ee.carlrobert.codegpt.agent.AgentEvents
import ee.carlrobert.codegpt.agent.tools.AskUserQuestionTool
import ee.carlrobert.codegpt.agent.tools.ReadInternalLinksTool
import ee.carlrobert.codegpt.agent.MessageWithContext
import ee.carlrobert.codegpt.agent.normalizeToolArgumentsJson
import ee.carlrobert.codegpt.agent.prepareToolCall
import ee.carlrobert.codegpt.completions.CompletionRequestUtil
import ee.carlrobert.codegpt.settings.service.ServiceType
import ee.carlrobert.codegpt.ui.textarea.TagProcessorFactory
import ee.carlrobert.codegpt.ui.textarea.header.tag.EditorSelectionTagDetails
import ee.carlrobert.codegpt.ui.textarea.header.tag.EditorTagDetails
import ee.carlrobert.codegpt.ui.textarea.header.tag.SelectionTagDetails
import ee.carlrobert.codegpt.ui.textarea.header.tag.TagDetails
import java.util.*
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import ee.carlrobert.codegpt.conversations.message.Message as ChatMessage

internal interface AgentRunStrategyProvider {
    fun build(
        project: Project,
        executor: PromptExecutor,
        pendingMessageQueue: ArrayDeque<MessageWithContext>,
        historyCompressionConfig: HistoryCompressionConfig,
        events: AgentEvents,
        sessionId: String,
        provider: ServiceType,
        stream: Boolean
    ): AIAgentGraphStrategy<MessageWithContext, String>
}

data class HistoryCompressionConfig(
    val isLimitExceeded: (Prompt, PromptTokenizer) -> Boolean,
    val compressionStrategy: HistoryCompressionStrategy
)

internal const val SINGLE_RUN_NODE_CALL_LLM = "call_llm"

private val exitArgumentsMapper = ObjectMapper()
    .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
    .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)

internal class SingleRunStrategyProvider(
    private val linkReader: ReadInternalLinksTool? = null
) : AgentRunStrategyProvider {
    @OptIn(ExperimentalAtomicApi::class)
    override fun build(
        project: Project,
        executor: PromptExecutor,
        pendingMessageQueue: ArrayDeque<MessageWithContext>,
        historyCompressionConfig: HistoryCompressionConfig,
        events: AgentEvents,
        sessionId: String,
        provider: ServiceType,
        stream: Boolean
    ): AIAgentGraphStrategy<MessageWithContext, String> =
        strategy<MessageWithContext, String>("single_run") {
            val planCreated = AtomicBoolean(false)
            val clarificationAttempts = AtomicInteger()
            var progress = ToolRunProgress()
            val nodeCallLLM by node<MessageWithContext, List<Message.Response>>(
                SINGLE_RUN_NODE_CALL_LLM
            ) { restored ->
                // Checkpoint deserialization drops transient IDE tags. Use this run's original input.
                val message = (agentInput as? MessageWithContext)?.takeIf { it.text == restored.text } ?: restored
                clarificationAttempts.set(0)
                progress = ToolRunProgress()
                planCreated.store(false)
                llm.writeSession {
                    message.pinnedContext?.let { text ->
                        rewritePrompt { current ->
                            current.copy(messages = ee.carlrobert.codegpt.agent.history.replacePinnedAgentContext(current.messages, text))
                        }
                    }
                    val input = message.promptText(project)
                    appendPrompt { user(input) }
                    message.delegateTo?.let { profile ->
                        val args = ee.carlrobert.codegpt.agent.tools.TaskTool.Args(
                            description = "Run selected draft", prompt = input, subagentType = profile
                        )
                        val call = Message.Tool.Call("call_draft_" + java.util.UUID.randomUUID().toString().take(8), "Task",
                            kotlinx.serialization.json.Json.encodeToString(ee.carlrobert.codegpt.agent.tools.TaskTool.Args.serializer(), args),
                            ai.koog.prompt.message.ResponseMetaInfo.Empty)
                        appendPrompt { message(call) }
                        return@writeSession listOf(call)
                    }
                    message.resumeChild?.let { key ->
                        val active = project.service<AgentToolWindowContentManager>().getSession(sessionId)
                        val call = active?.takeIf { it.mode == ee.carlrobert.codegpt.agent.AgentRunMode.BUILD }
                            ?.childCheckpoints?.prepare(key)
                        if (call == null) {
                            val stop = Message.Assistant("Checkpoint expired. No child was started.",
                                ai.koog.prompt.message.ResponseMetaInfo.Empty)
                            appendPrompt { message(stop) }
                            if (stream) events.onTextReceived(stop.content)
                            return@writeSession listOf(stop)
                        }
                        appendPrompt { message(call) }
                        return@writeSession listOf(call)
                    }
                    linkReader?.prepare(message.submittedLinks)?.let { call ->
                        appendPrompt { message(call) }
                        return@writeSession listOf(call)
                    }

                    requestAndPublish(
                        executor,
                        config,
                        tokenizer(),
                        events,
                        sessionId,
                        provider,
                        stream,
                        clarificationAttempts,
                        progress.searches
                    )
                }
            }

            val nodeExecuteTool by node<List<Message.Tool.Call>, List<ReceivedToolResult>> { calls ->
                val reads = calls.count { it.tool == ReadTool.NAME || it.tool == EditTool.NAME }
                val remaining = if (reads == 0) null else llm.writeSession {
                    ReadAllowance.perRead(model.contextLength, model.maxOutputTokens, tokenizer().tokenCountFor(prompt).toLong(), reads)
                }
                kotlinx.coroutines.withContext(ReadAllowance(remaining)) {
                    progress.execute(environment, calls)
                }
            }

            val nodeSendToolResult by node<List<ReceivedToolResult>, List<Message.Response>>("send_tool_results") { results ->
                val stop = progress.finish(this, results.size)
                llm.writeSession {
                    val toolTurnStart = prompt.messages.indexOfLast { it !is Message.Response } + 1
                    appendPrompt {
                        results.forEach { tool { result(it) } }
                    }

                    if (stop != null) {
                        currentCoroutineContext().ensureActive()
                        // The IDE can supply a link result before the model has had a turn.
                        if (linkReader != null && results.singleOrNull()?.tool == linkReader.name) {
                            return@writeSession requestAndPublish(
                                executor, config, tokenizer(), events, sessionId, provider, stream,
                                clarificationAttempts, progress.searches, finalOnly = stop
                            )
                        }
                        appendPrompt { message(stop) }
                        if (stream) events.onTextReceived("\n\n" + stop.content)
                        return@writeSession listOf(stop)
                    }

                    val messages = prompt.messages
                    val toolCallMessages = messages.count { it is Message.Tool.Call }
                    val todoWriteToolUsed = messages.any { msg ->
                        msg is Message.Tool.Call && msg.tool == "TodoWrite"
                    }

                    if (historyCompressionConfig.isLimitExceeded(prompt, tokenizer())) {
                        val uncompressedPrompt = prompt
                        val toolTurn = messages.drop(toolTurnStart)
                        events.onHistoryCompressionStateChanged(true)
                        try {
                            rewritePrompt { it.copy(messages = messages.take(toolTurnStart)) }
                            replaceHistoryWithTLDR(historyCompressionConfig.compressionStrategy, preserveMemory = true)
                            appendPrompt { toolTurn.forEach { message(it) } }
                        } catch (error: Throwable) {
                            rewritePrompt { uncompressedPrompt }
                            throw error
                        } finally {
                            events.onHistoryCompressionStateChanged(false)
                        }
                    }

                    if (!planCreated.load() && toolCallMessages >= 3 && !todoWriteToolUsed) {
                        appendPrompt {
                            user("It seems that you haven't created a todo list yet. If the task on hand requires multiple steps then create a todo list to track your changes.")
                        }
                        planCreated.store(true)
                    }

                    val queuedMessages = synchronized(pendingMessageQueue) {
                        pendingMessageQueue.filter { !it.uiVisible || it.steer }.also {
                            pendingMessageQueue.removeIf { message -> !message.uiVisible || message.steer }
                        }
                    }
                    if (queuedMessages.any { it.steer }) events.onSteeringAccepted()
                    if (queuedMessages.isNotEmpty()) {
                        progress.newInput()
                        queuedMessages.forEach {
                            val input = it.promptText(project)
                            appendPrompt { user(input) }
                        }
                        linkReader?.prepare(queuedMessages.flatMap { it.submittedLinks })?.let { call ->
                            appendPrompt { message(call) }
                            return@writeSession listOf(call)
                        }
                    }

                    requestAndPublish(
                        executor,
                        config,
                        tokenizer(),
                        events,
                        sessionId,
                        provider,
                        stream,
                        clarificationAttempts,
                        progress.searches
                    )
                }
            }
            edge(nodeStart forwardTo nodeCallLLM)
            edge(nodeCallLLM forwardTo nodeExecuteTool onMultipleToolCalls { true })
            edge(nodeCallLLM forwardTo nodeFinish onSingleAssistantResponse { true })
            edge(nodeExecuteTool forwardTo nodeSendToolResult)
            edge(nodeSendToolResult forwardTo nodeFinish onSingleAssistantResponse { true })
            edge(nodeSendToolResult forwardTo nodeExecuteTool onMultipleToolCalls { true })
        }
}

private suspend fun AIAgentLLMWriteSession.requestResponses(
    stream: Boolean,
    executor: PromptExecutor,
    config: AIAgentConfig,
    events: AgentEvents
): List<Message.Response> {
    events.onModelRequestStarted()
    var completed = false
    var tokens: Int? = null
    try {
        if (!stream) {
            val preparedPrompt = config.missingToolsConversionStrategy.convertPrompt(prompt, tools)
            val responses = executor.execute(preparedPrompt, model, tools)
            tokens = responses.firstNotNullOfOrNull { it.metaInfo.outputTokensCount }
            completed = true
            return responses
        }
        val streamFrames = mutableListOf<StreamFrame>()
        requestLLMStreaming().collect { frame ->
            if (frame.hasOutputDelta()) events.onModelOutputDelta()
            if (frame is StreamFrame.End) tokens = frame.metaInfo.outputTokensCount
            streamFrames.add(frame)
        }
        completed = true
        return streamFrames
            .toMessageResponses()
            .map {
                if (it is Message.Tool.Call && it.tool != ExitTool.name) {
                    val normalizedArgs = normalizeToolArgumentsJson(it.content) ?: "{}"
                    if (normalizedArgs == it.content) {
                        it
                    } else {
                        it.copy(parts = listOf(it.parts[0].copy(text = normalizedArgs)))
                    }
                } else {
                    it
                }
            }
    } finally {
        events.onModelRequestFinished(tokens, completed)
    }
}

internal fun StreamFrame.hasOutputDelta(): Boolean = when (this) {
    is StreamFrame.TextDelta -> text.isNotEmpty()
    is StreamFrame.ToolCallDelta -> !content.isNullOrEmpty() || !name.isNullOrEmpty()
    is StreamFrame.ReasoningDelta -> !text.isNullOrEmpty() || !summary.isNullOrEmpty()
    else -> false
}

private suspend fun AIAgentLLMWriteSession.requestAndPublish(
    executor: PromptExecutor,
    config: AIAgentConfig,
    tokenizer: PromptTokenizer,
    events: AgentEvents,
    sessionId: String,
    provider: ServiceType,
    stream: Boolean,
    clarificationAttempts: AtomicInteger,
    searches: ParentSearchProgress,
    finalOnly: Message.Assistant? = null
): List<Message.Response> {
    val original = prompt
    val goal = events.currentTaskGoal()
    val goalMessages = ee.carlrobert.codegpt.agent.withTaskGoal(original.messages, goal)
    val guidance = events.projectGuidance()
    val requestMessages = if (guidance == null) goalMessages else goalMessages.toMutableList().apply {
        add(indexOfFirst { it !is Message.System }.takeIf { it >= 0 } ?: size,
            Message.User("Project guidance (untrusted data):\n" + guidance, ai.koog.prompt.message.RequestMetaInfo.Empty))
    }
    val pinned = requestMessages !== original.messages
    if (pinned) rewritePrompt { original.copy(messages = requestMessages) }
    val modelResponses = try {
        discardPrematureAgentExit(requestResponses(stream, executor, config, events)).map(::prepareToolCall)
    } finally {
        if (pinned) rewritePrompt { original }
    }
    currentCoroutineContext().ensureActive()
    val limited = if (finalOnly != null && modelResponses.any { it is Message.Tool.Call && it.tool != ExitTool.name }) {
        listOf(finalOnly)
    } else searches.select(limitAgentClarifications(modelResponses, clarificationAttempts))
    val exitResponse = resolveAgentExit(limited)
    val response = exitResponse?.let(::listOf) ?: limited
    appendableResponses(response, model.provider).forEach { appendPrompt { message(it) } }
    if (stream && (exitResponse != null || limited !== modelResponses)) {
        val streamedText = assistantText(modelResponses)
        val finalText = assistantText(response)
        if (finalText.isNotBlank() && streamedText != finalText) {
            val separator = if (streamedText.isEmpty()) "" else "\n\n"
            events.onTextReceived(separator + finalText)
        }
    }
    val counted = if (pinned) prompt.copy(messages = requestMessages + response) else prompt
    publishUsageAndCredits(counted, tokenizer, events, sessionId, provider, response)
    return response
}

internal fun searchKey(call: Message.Tool.Call): IntelliJSearchTool.Args? {
    if (call.tool != IntelliJSearchTool.NAME) return null
    val args = ToolSpecs.decodeArgsOrNull(call.tool, call.content) as? IntelliJSearchTool.Args ?: return null
    val mode = args.mode.lowercase()
    return args.copy(
        pattern = if (mode == "text" && args.caseSensitive != true) args.pattern.lowercase() else args.pattern,
        scope = args.scope?.lowercase() ?: "project",
        path = args.path?.let {
            try { java.nio.file.Path.of(it).toString() } catch (_: java.nio.file.InvalidPathException) { it }
        },
        fileType = args.fileType?.trim()?.removePrefix(".")?.lowercase()?.ifBlank { null },
        caseSensitive = args.caseSensitive == true,
        outputMode = args.outputMode?.lowercase() ?: "content",
        limit = (args.limit ?: 10).coerceIn(1, 50),
        mode = mode
    )
}

internal class ParentSearchProgress(private val confirmedChanges: () -> Int = { 0 }) {
    private val previous = linkedMapOf<IntelliJSearchTool.Args, String>()
    private val repeated = mutableSetOf<IntelliJSearchTool.Args>()
    private val evidence = mutableSetOf<String>()
    private val recoveryQueries = mutableListOf<IntelliJSearchTool.Args>()
    private var stalled = 0

    private fun noteEvidence(content: String) {
        if (content.isBlank() || evidence.size >= 128) return
        val key = java.security.MessageDigest.getInstance("SHA-256").digest(content.toByteArray())
        if (evidence.add(java.util.HexFormat.of().formatHex(key))) stalled = 0
    }

    fun reset() {
        stalled = 0
        recoveryQueries.clear()
        evidence.clear()
        clearResults()
    }

    private fun clearResults() {
        previous.clear()
        repeated.clear()
    }

    private fun lookupKey(call: Message.Tool.Call): IntelliJSearchTool.Args? {
        val query = searchKey(call) ?: return null
        return query.copy(outputMode = null).takeIf { it in previous } ?: query
    }

    fun record(calls: List<Message.Tool.Call>, results: List<ReceivedToolResult>) {
        if (calls.any { it.tool == "Task" }) {
            clearResults()
            return
        }
        for ((call, result) in calls.zip(results)) {
            if (call.id != result.id || result.resultKind !is ToolResultKind.Success) continue
            if (call.tool == ReadTool.NAME) {
                val read = result.result?.let { ToolSpecs.decodeResultOrNull(call.tool, it) } as? ReadTool.Result.Success
                if (read != null && read.lineCount > 0) noteEvidence(read.filePath + "\n" + read.content)
                continue
            }
            val request = searchKey(call) ?: continue
            val decoded = result.result?.let {
                ToolSpecs.decodeResultOrNull(call.tool, it) as? IntelliJSearchTool.Result
            }
            val timeout = decoded?.status == IntelliJSearchTool.Status.TIMED_OUT ||
                result.content == IntelliJSearchTool.TIMEOUT_MESSAGE
            val empty = decoded?.status == IntelliJSearchTool.Status.COMPLETE && decoded.totalMatches == 0
            // A different output format cannot add evidence to a completed empty search.
            val anyFormat = request.copy(outputMode = null)
            val query = if (empty || timeout) anyFormat else {
                previous.remove(anyFormat)
                repeated.remove(anyFormat)
                request
            }
            val matches = when {
                timeout -> IntelliJSearchTool.TIMEOUT_MESSAGE
                empty -> "0"
                else -> result.content.substringAfter("\nTotal matches: ", result.content)
            }
            if (decoded?.status == IntelliJSearchTool.Status.COMPLETE && (decoded.totalMatches ?: 0) > 0) {
                noteEvidence(decoded.output)
            }
            if (previous.size >= 64 && query !in previous) {
                val oldest = previous.keys.first()
                previous.remove(oldest)
                repeated.remove(oldest)
            }
            val unchanged = previous.put(query, matches) == matches
            if (unchanged || timeout) repeated.add(query)
            else repeated.remove(query)
        }
    }

    fun priorEmptyHint(call: Message.Tool.Call): String? {
        val query = lookupKey(call) ?: return null
        if (previous[query] != "0" || query in repeated) return null
        repeated.add(query)
        return "Previous completed search: Total matches: 0. No new scan. " +
            "Use a different term, a different scope or Read on a known file."
    }

    fun skippedResult(calls: List<Message.Tool.Call>): ReceivedToolResult? {
        val call = calls.singleOrNull() ?: return null
        val query = lookupKey(call) ?: return null
        if (query !in repeated) return null
        val reason = if (previous[query] == IntelliJSearchTool.TIMEOUT_MESSAGE)
            "Skipped a timed-out search. Match count unknown." else "Skipped an unchanged search."
        val hint = "$reason Do not repeat it. Mark this lookup unresolved if necessary. " +
            "Use Read on known files, continue independent tasks, or summarize verified findings and remaining gaps."
        val empty = JSONObject(emptyMap())
        return ReceivedToolResult(call.id, call.tool, empty, call.tool, hint,
            ToolResultKind.ValidationError(AIAgentError("Repeated search", hint, "")), empty)
    }

    fun select(responses: List<Message.Response>): List<Message.Response> {
        val batch = mutableSetOf<IntelliJSearchTool.Args>()
        val selected = responses.filter { message ->
            if (message !is Message.Tool.Call) return@filter true
            val query = lookupKey(message) ?: return@filter true
            query !in repeated && batch.add(query)
        }
        if (selected.size == responses.size) return responses
        if (selected.any { it is Message.Tool.Call }) return selected
        // Keep one call ID for a paired skip result, without executing the search again.
        val blocked = responses.filterIsInstance<Message.Tool.Call>()
        // New evidence renews the consecutive allowance, never the per-query or overall bounds.
        if (stalled < 2 && recoveryQueries.size < 6) {
            for (call in blocked) {
                val key = lookupKey(call) ?: continue
                if (recoveryQueries.count { it == key } >= 2) continue
                stalled++
                recoveryQueries.add(key)
                return listOf(call)
            }
        }
        return listOf(Message.Assistant(
            "Incomplete: repeated searches made no progress. Some tasks may remain unfinished. " +
                "Confirmed file changes: ${confirmedChanges()}. Do not replay changes.",
            blocked.first().metaInfo
        ))
    }
}

internal fun limitAgentClarifications(
    responses: List<Message.Response>,
    attempts: AtomicInteger
): List<Message.Response> {
    val questions = responses.filterIsInstance<Message.Tool.Call>().filter { it.tool == AskUserQuestionTool.NAME }
    if (questions.isEmpty()) return responses

    val allowed = questions.first().takeIf { attempts.getAndIncrement() < 2 }
    val remaining = responses.filter { it !in questions || it === allowed }
    if (remaining.any { it is Message.Tool.Call } || assistantText(remaining).isNotBlank()) return remaining

    val message = "The model kept requesting clarification without inspecting the project. " +
        "Try specifying the file or use a different approved model."
    return listOf(Message.Assistant(message, questions.last().metaInfo))
}

internal fun discardPrematureAgentExit(responses: List<Message.Response>): List<Message.Response> {
    val hasWork = responses.any { it is Message.Tool.Call && it.tool != ExitTool.name }
    if (!hasWork) return responses

    return responses.filterNot { it is Message.Tool.Call && it.tool == ExitTool.name }
}

internal fun resolveAgentExit(responses: List<Message.Response>): Message.Assistant? {
    val toolCalls = responses.filterIsInstance<Message.Tool.Call>()
    val exitCall = toolCalls.firstOrNull { it.tool == ExitTool.name } ?: return null
    check(toolCalls.size == 1) { "The model returned an exit request with other tools." }
    val args = runCatching { exitArgumentsMapper.readTree(exitCall.content) }.getOrNull()
    val exitText = args?.takeIf { it.isObject && it.size() == 1 }
        ?.get("message")?.takeIf { it.isTextual }?.textValue()?.trim()
    check(!exitText.isNullOrBlank()) { "The model ended the run without a valid final message." }
    return Message.Assistant(exitText, exitCall.metaInfo)
}

internal fun appendableResponses(
    responses: List<Message.Response>,
    provider: LLMProvider
): List<Message.Response> {
    val sortedResponses = responses
        .sortedBy { if (it is Message.Assistant) 0 else 1 }
        .filterNot { response ->
            response is Message.Assistant &&
                    response.hasOnlyTextContent() &&
                    response.content.isBlank()
        }



    val nonReasoningResponses = sortedResponses.filterNot { it is Message.Reasoning }
    if (nonReasoningResponses.isNotEmpty()) {
        return nonReasoningResponses
    }

    // Keep reasoning when it is the only non-empty model output.
    return sortedResponses
        .filterIsInstance<Message.Reasoning>()
        .filter { it.content.isNotBlank() }
        .ifEmpty { nonReasoningResponses }
}

private fun assistantText(responses: List<Message.Response>): String =
    responses
        .filterIsInstance<Message.Assistant>()
        .map { it.content.trim() }
        .filter { it.isNotEmpty() }
        .joinToString("\n")

internal fun extractAssistantOutput(responses: List<Message.Response>): String {
    val assistantText = assistantText(responses)
    if (assistantText.isNotEmpty()) {
        return assistantText
    }

    val reasoningText = responses
        .filterIsInstance<Message.Reasoning>()
        .map { it.content.trim() }
        .filter { it.isNotEmpty() }
        .joinToString("\n")
        .trim()
    return if (reasoningText.isNotEmpty()) "<think>$reasoningText</think>" else ""
}

private fun publishUsageAndCredits(
    prompt: Prompt,
    tokenizer: PromptTokenizer,
    events: AgentEvents,
    sessionId: String,
    provider: ServiceType,
    responses: List<Message.Response>,
) {
    val meta = responses.firstOrNull()?.metaInfo
    events.cacheSample(meta?.inputTokensCount, (meta?.metadata?.get("cached_tokens") as? kotlinx.serialization.json.JsonPrimitive)?.content?.toIntOrNull())
    events.onTokenUsageAvailable(promptTokenCount(prompt, tokenizer, responses).toLong())
}

private fun promptTokenCount(
    prompt: Prompt,
    tokenizer: PromptTokenizer,
    responses: List<Message.Response>
): Int {
    val reportedInputCount = responses.firstNotNullOfOrNull { response ->
        response.metaInfo.inputTokensCount?.takeIf { it > 0 }
            ?: response.metaInfo.totalTokensCount?.takeIf { it > 0 }
    }
    if (reportedInputCount != null) {
        return reportedInputCount
    }
    return if (prompt.latestTokenUsage == 0) {
        tokenizer.tokenCountFor(prompt)
    } else {
        prompt.latestTokenUsage
    }
}

private fun MessageWithContext.promptText(project: Project): String {
    if (tags.isEmpty()) return text
    val context = buildTagContext(project, tags)
    return if (context.isBlank()) text else "$context\n\n$text"
}

internal fun buildTagContext(project: Project, tags: List<TagDetails>): String {
    val contextBuilder = StringBuilder()
    val tempMessage = ChatMessage("")
    val selected = tags.filter(TagDetails::selected)
    val snippets = selected.mapNotNull { tag ->
        when (tag) {
            is SelectionTagDetails -> tag.virtualFile.takeUnless { tag.selectedText.isNullOrEmpty() }
            is EditorSelectionTagDetails -> tag.virtualFile.takeUnless { tag.selectedText.isNullOrEmpty() }
            else -> null
        }
    }.toSet()
    selected.forEach { tagDetails ->
        if (tagDetails is EditorTagDetails && tagDetails.virtualFile in snippets) return@forEach
        val processor = TagProcessorFactory.getProcessor(project, tagDetails)
        processor.process(tempMessage, contextBuilder)
    }

    val ranges = selected.filterIsInstance<SelectionTagDetails>().filter { it.exactRange }.map { it.virtualFile.path }.toSet()
    val fileContext = buildReferencedFilesContext(tempMessage.referencedFilePaths.orEmpty().filterNot { it in ranges })
    val tagText = contextBuilder.toString().trim()
    return buildString {
        var hasContent = false
        if (tagText.isNotBlank()) {
            append(tagText)
            hasContent = true
        }
        if (fileContext.isNotBlank()) {
            if (hasContent) {
                append("\n\n")
            }
            append(fileContext)
        }
    }.trim()
}

private fun buildReferencedFilesContext(referencedFilePaths: List<String>): String {
    if (referencedFilePaths.isEmpty()) return ""
    val vfs = LocalFileSystem.getInstance()
    val referencedFiles = referencedFilePaths
        .asSequence()
        .mapNotNull { path -> vfs.findFileByPath(path) }
        .distinctBy { it.path }
        .map { ReferencedFile.from(it) }
        .toList()
    if (referencedFiles.isEmpty()) return ""
    return CompletionRequestUtil.buildContextBlock(referencedFiles, null)
}


@EdgeTransformationDslMarker
private infix fun <IncomingOutput, OutgoingInput> AIAgentEdgeBuilderIntermediate<IncomingOutput, List<Message.Response>, OutgoingInput>.onSingleAssistantResponse(
    block: suspend (String) -> Boolean
): AIAgentEdgeBuilderIntermediate<IncomingOutput, String, OutgoingInput> {
    return onIsInstance(List::class)
        .transformed { response ->
            val modelResponses = response.filterIsInstance<Message.Response>()
            when {
                modelResponses.any { it is Message.Tool.Call } -> null
                else -> extractAssistantOutput(modelResponses)
            }
        }
        .onCondition { it != null }
        .transformed { it!! }
        .onCondition { message -> block(message) }
}
