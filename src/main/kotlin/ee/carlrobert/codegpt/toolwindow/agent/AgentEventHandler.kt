// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.toolwindow.agent

import ee.carlrobert.codegpt.toolwindow.PromptSound
import ai.koog.agents.core.agent.exception.AIAgentStuckInTheNodeException
import ai.koog.http.client.KoogHttpClientException
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.runInEdt
import com.intellij.openapi.components.service
import ee.carlrobert.codegpt.agent.context.LessonPromotion
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import ee.carlrobert.codegpt.CodeGPTBundle
import ee.carlrobert.codegpt.agent.*
import ee.carlrobert.codegpt.agent.clients.RequestRejection
import ee.carlrobert.codegpt.agent.history.CheckpointRef
import ee.carlrobert.codegpt.agent.rollback.RollbackService
import ee.carlrobert.codegpt.agent.tools.*
import ee.carlrobert.codegpt.completions.ToolApprovalMode
import ee.carlrobert.codegpt.settings.agents.AgentChoice
import ee.carlrobert.codegpt.settings.agents.ChatPermissions
import ee.carlrobert.codegpt.settings.ProxyAISettingsService
import ee.carlrobert.codegpt.settings.agents.SubagentRuntimeResolver
import ee.carlrobert.codegpt.settings.service.ServiceType
import ee.carlrobert.codegpt.toolwindow.agent.ui.*
import ee.carlrobert.codegpt.toolwindow.agent.ui.approval.*
import ee.carlrobert.codegpt.toolwindow.agent.ui.descriptor.Badge
import ee.carlrobert.codegpt.toolwindow.agent.ui.descriptor.ToolKind
import ee.carlrobert.codegpt.toolwindow.agent.ui.renderer.*
import ee.carlrobert.codegpt.toolwindow.chat.ui.ChatMessageResponseBody
import ee.carlrobert.codegpt.toolwindow.chat.ui.ChatToolWindowScrollablePanel
import ee.carlrobert.codegpt.ui.textarea.UserInputPanel
import ee.carlrobert.codegpt.util.coroutines.DisposableCoroutineScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import java.awt.Component
import java.util.*
import java.util.concurrent.ConcurrentHashMap
import javax.swing.JPanel
import kotlin.time.Duration.Companion.milliseconds

class AgentEventHandler(
    private val project: Project,
    private val sessionId: String,
    private val agentApprovalManager: AgentApprovalManager,
    private val toolApprovalMode: ToolApprovalMode,
    private val approvalContainer: JPanel,
    private val scrollablePanel: ChatToolWindowScrollablePanel,
    private val todoListPanel: TodoListPanel,
    private val userInputPanel: UserInputPanel,
    private val onShowLoading: (String, Boolean) -> Unit,
    private val onHideLoading: () -> Unit,
    private val onRunFinishedCallback: (Boolean) -> Unit = {},
    private val onRunCheckpointUpdatedCallback: (UUID, CheckpointRef?) -> Unit = { _, _ -> },
    private val steeringAccepted: () -> Unit = {},
    private val onQueuedMessagePromoted: (MessageWithContext) -> Unit = {},
    private val onPlanReadyCallback: (UUID, String) -> Unit = { _, _ -> }
) : AgentEvents, Disposable {

    companion object {
        val logger: Logger = thisLogger()
    }

    private val chatPermissions = ChatPermissions(project)
    fun clearSessionGrants() = chatPermissions.clear()

    private val mainToolCards = ConcurrentHashMap<String, ToolCallCard>()
    private val pendingToolOutput = ConcurrentHashMap<String, MutableList<ToolOutputLine>>()
    private val scheduledToolOutputFlushes =
        Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
    private val toolOutputLock = Any()
    private val uiRefreshLock = Any()

    private val toolOutputPublisher = ApplicationManager.getApplication()
        .messageBus
        .syncPublisher(AgentToolOutputNotifier.AGENT_TOOL_OUTPUT_TOPIC)

    @Volatile
    private var lastReportedPromptTokens: Long = 0
    @Volatile
    private var currentLoadingText: String = CodeGPTBundle.get("toolwindow.agent.waitingForModel")
    private var loadingTextBeforeRetry: String? = null

    private fun keyFor(toolId: String): String = "$sessionId:$toolId"

    @Volatile
    private var currentResponseBody: ChatMessageResponseBody? = null
    @Volatile
    private var acceptsLiveThinking = false
    private val responseLock = Any()
    private class ResponseBatch(val thinking: Boolean, val text: StringBuilder) {
        val label = CodeGPTBundle.get(if (thinking) "thoughtProcess.thinking" else "requestProgress.generating")
    }
    private var pendingText: ResponseBatch? = null

    @Volatile
    private var lastWriteArgs: WriteTool.Args? = null

    @Volatile
    private var lastEditArgs: EditTool.Args? = null

    @Volatile
    private var currentRollbackRunId: String? = null

    private val approvalQueue: ArrayDeque<ApprovalRequest> = ArrayDeque()

    @Volatile
    private var currentApproval: ApprovalRequest? = null

    private data class QuestionRequest(
        val model: AskUserQuestionTool.AskUserQuestionsModel,
        val deferred: CompletableDeferred<Map<String, String>>
    )

    private val questionQueue: ArrayDeque<QuestionRequest> = ArrayDeque()

    @Volatile
    private var currentQuestion: QuestionRequest? = null

    private var subagentRunView: RunViewHolder? = null
    private val serviceScope = DisposableCoroutineScope(Dispatchers.Default)

    @Volatile
    private var uiRefreshScheduled = false

    @Volatile
    private var uiScrollRequested = false

    data class ApprovalRequest(
        var model: ToolApprovalRequest,
        val deferred: CompletableDeferred<Boolean>
    )

    private data class ToolOutputLine(
        val text: String,
        val isError: Boolean
    )

    internal val activity = AgentRunActivity()
    private val unfinished = ArrayDeque<String>()
    internal val unfinishedReviews: List<String> get() = unfinished.toList()
    internal val unfinishedReview: String? get() = unfinished.lastOrNull()

    internal val childTasks get() = subagentRunView?.model()
    internal val awaitingReview get() = currentQuestion != null || currentApproval != null
    private var lastCoverage: String? = null
    internal fun runSummary() = activity.summary(when {
        currentQuestion != null -> "Question"
        currentApproval != null -> "Approval"
        else -> null
    }, lastReportedPromptTokens) + (lastCoverage?.let { "  |  $it" } ?: "")

    private var closed = false

    private fun cancelInteractions() {
        val pending = buildList<Job> {
            currentQuestion?.let { add(it.deferred) }
            currentApproval?.let { add(it.deferred) }
            questionQueue.forEach { add(it.deferred) }
            approvalQueue.forEach { add(it.deferred) }
        }
        currentQuestion = null
        currentApproval = null
        questionQueue.clear()
        approvalQueue.clear()
        pending.forEach { it.cancel() }
    }

    fun resetForNewSubmission() {
        lastCoverage = null
        activity.begin()
        unfinished.clear()
        finishThinking()
        mainToolCards.clear()
        pendingToolOutput.clear()
        scheduledToolOutputFlushes.clear()
        currentResponseBody = null
        acceptsLiveThinking = false
        lastWriteArgs = null
        lastEditArgs = null
        cancelInteractions()
        clearApprovalContainer()
        todoListPanel.clearTodos()
        subagentRunView = null
        lastReportedPromptTokens = 0
        currentLoadingText = CodeGPTBundle.get("toolwindow.agent.waitingForModel")
        loadingTextBeforeRetry = null
        currentRollbackRunId = null
    }

    override fun onModelRequestStarted() {
        activity.modelStart()
        val body = currentResponseBody
        runInEdt {
            if (!project.isDisposed && currentResponseBody === body) {
                showLoading(CodeGPTBundle.get("toolwindow.agent.waitingForModel"), restart = true)
            }
        }
    }

    override fun onModelOutputDelta() = activity.modelDelta()

    override fun onModelRequestFinished(outputTokens: Int?, completed: Boolean) =
        activity.modelEnd(outputTokens, completed)

    private fun showLoading(text: String, restart: Boolean = false) {
        if (!acceptsLiveThinking) return
        currentLoadingText = text
        if (loadingTextBeforeRetry != null) {
            loadingTextBeforeRetry = text
        }
        val coverage = lastCoverage?.takeIf { text == CodeGPTBundle.get("toolwindow.agent.waitingForModel") }
        onShowLoading(if (coverage == null) text else "$text  |  $coverage", restart)
    }

    private fun showRetryLoading(text: String) {
        if (loadingTextBeforeRetry == null) {
            loadingTextBeforeRetry = currentLoadingText
        }
        onShowLoading(text, true)
    }

    internal fun clearApprovalContainer() {
        val previews = approvalContainer.components.filterIsInstance<Disposable>()
        approvalContainer.removeAll()
        previews.forEach { Disposer.dispose(it) }
        approvalContainer.isVisible = false
        approvalContainer.revalidate()
        approvalContainer.repaint()
    }

    private fun monitorBackgroundProcessOutput(
        bgId: String,
        toolId: String,
        onComplete: (() -> Unit)? = null
    ) {
        serviceScope.launch {
            try {
                var outPos = 0
                var errPos = 0
                while (true) {
                    val po = BackgroundProcessManager.getOutput(bgId) ?: break
                    val stdout = po.stdout.toString()
                    val stderr = po.stderr.toString()
                    if (outPos < stdout.length) {
                        stdout.substring(outPos).split('\n').forEach { line ->
                            if (line.isNotEmpty()) toolOutputPublisher.toolOutput(
                                toolId,
                                line,
                                false
                            )
                        }
                        outPos = stdout.length
                    }
                    if (errPos < stderr.length) {
                        stderr.substring(errPos).split('\n').forEach { line ->
                            if (line.isNotEmpty()) toolOutputPublisher.toolOutput(
                                toolId,
                                line,
                                true
                            )
                        }
                        errPos = stderr.length
                    }
                    if (po.isComplete) break
                    delay(300.milliseconds)
                }
            } catch (ex: Exception) {
                logger.warn("Failed to monitor background process output", ex)
            } finally {
                onComplete?.invoke()
            }
        }
    }

    fun setCurrentResponseBody(responseBody: ChatMessageResponseBody) {
        currentResponseBody = responseBody
        acceptsLiveThinking = true
    }

    fun finishThinking() {
        acceptsLiveThinking = false
        flushResponse()
        currentResponseBody?.finishThinking()
    }

    fun setCurrentRollbackRunId(runId: String?) {
        currentRollbackRunId = runId
    }

    override fun onAgentIncomplete(agentId: String) = finishAgent(false)

    override fun onAgentCompleted(agentId: String) = finishAgent(true)

    private fun finishAgent(successful: Boolean) {
        val body = currentResponseBody
        runInEdt {
            if (currentResponseBody !== body || project.isDisposed) return@runInEdt
            completeRun(successful)
        }
    }

    private fun completeRun(successful: Boolean) {
        runCatching {
            project.service<AgentToolWindowContentManager>().getTabbedPane()
                .onAgentCompleted(sessionId)
        }
        handleDone(successful)
    }

    override fun onPlanReady(messageId: UUID, answer: String) = onPlanReadyCallback(messageId, answer)

    override fun onAgentException(provider: ServiceType, throwable: Throwable) {
        val body = currentResponseBody
        runInEdt {
            if (currentResponseBody !== body || project.isDisposed) return@runInEdt
            flushResponse()
            showAgentException(provider, throwable)
            PromptSound.FAILURE.notifyUser()
        }
    }

    private fun showAgentException(provider: ServiceType, throwable: Throwable) {
        val statusCode = extractStatusCode(throwable)
        if (statusCode != null) {
            handleHttpException(provider, statusCode, throwable)
            return
        }

        currentResponseBody?.displayError(extractDisplayMessage(throwable))
        handleDone()
    }

    private fun handleHttpException(provider:ServiceType,statusCode:Int,throwable:Throwable) {
        when(statusCode) {
            400 -> currentResponseBody?.displayError(
                "The model server rejected this request (HTTP 400). " + RequestRejection.fromFailure(throwable).hint + " " +
                    "Use Edit prompt to retry in a separate tab."
            )
            401 -> currentResponseBody?.displayMissingCredential()
            403 -> currentResponseBody?.displayForbidden()
            else -> currentResponseBody?.displayError(extractDisplayMessage(throwable))
        }
        handleDone()
    }


    private fun extractStatusCode(throwable: Throwable): Int? {
        return generateSequence(throwable) { it.cause }
            .take(10)
            .firstNotNullOfOrNull { cause ->
                when (cause) {
                    is KoogHttpClientException -> cause.statusCode
                    else -> null
                }
            }
    }

    private fun extractDisplayMessage(throwable: Throwable): String {
        val causes = generateSequence(throwable) { it.cause }.take(10).toList()
        if (causes.any { it is AIAgentStuckInTheNodeException }) {
            return CodeGPTBundle.get("toolwindow.agent.error.executionFailed")
        }

        val message = causes.firstNotNullOfOrNull { cause ->
            when (cause) {
                is KoogHttpClientException -> cause.errorBody?.takeIf { it.isNotBlank() }
                    ?: cause.message

                else -> cause.message
            }?.trim()?.takeIf { it.isNotEmpty() }
        } ?: CodeGPTBundle.get("toolwindow.agent.error.generic")

        return if (message.length > 400) "${message.take(400)}..." else message
    }

    private fun handleDone(successful: Boolean = false) {
        runInEdt {
            currentRollbackRunId?.let { runId ->
                project.service<RollbackService>().finishRun(runId)
            } ?: project.service<RollbackService>().finishSession(sessionId)
            currentRollbackRunId = null
            finishThinking()
            subagentRunView?.finishActiveTasks(SubagentStatus.FAILED)
            activity.finish(if (successful) "Completed" else "Failed")
            onRunFinishedCallback(successful)
            onHideLoading()
            userInputPanel.setStopEnabled(false)
            requestUiRefresh()
            todoListPanel.clearTodos()
            runCatching {
                project.service<AgentToolWindowContentManager>()
                    .setTabStatus(sessionId, AgentToolWindowTabbedPane.TabStatus.STOPPED)
            }
        }
    }

    override suspend fun checkToolAccess(request: ToolApprovalRequest) = approveToolCall(request)

    override suspend fun approveFileSet(files: List<ee.carlrobert.codegpt.agent.rollback.RollbackDiffData>): Set<Int> {
        if (files.size !in 2..5) return emptySet()
        val decision = CompletableDeferred<Set<Int>>(currentCoroutineContext()[Job])
        try {
            runInEdt {
                if (closed || project.isDisposed || !decision.isActive ||
                    currentApproval != null || currentQuestion != null) {
                    decision.complete(emptySet())
                    return@runInEdt
                }
                try {
                    val review = object : com.intellij.openapi.ui.DialogWrapper(project) {
                        private val boxes = files.mapIndexed { i, file ->
                            com.intellij.ui.components.JBCheckBox("Apply " + (i + 1) + ". " + file.path, false)
                        }
                        private val warning = com.intellij.ui.components.JBLabel(" ")

                        init {
                            title = "Review file replacements"
                            init()
                            boxes.forEach { it.addActionListener { updateSelection() } }
                            updateSelection()
                        }

                        fun selected(): Set<Int> = boxes.indices.filterTo(linkedSetOf()) { boxes[it].isSelected }

                        private fun updateSelection() {
                            val count = selected().size
                            setOKActionEnabled(count > 0)
                            setOKButtonText("Apply $count of " + files.size)
                            warning.text = if (count in 1 until files.size)
                                "Some files are excluded. Check dependencies and references before applying."
                            else " "
                        }

                        override fun createCenterPanel() = JPanel(java.awt.BorderLayout()).apply {
                            val tabs = javax.swing.JTabbedPane()
                            files.forEachIndexed { index, file ->
                                val diff = com.intellij.diff.DiffManager.getInstance()
                                    .createRequestPanel(project, disposable, null)
                                diff.setRequest(DiffViewAction.snapshotRequest(project, file.path,
                                    file.beforeText, file.afterText, file.path, "Current", "Proposed"))
                                val name = java.nio.file.Path.of(file.path).fileName.toString()
                                tabs.addTab(" " + (index + 1) + ". " + name, diff.component)
                            }
                            val controls = JPanel(java.awt.GridLayout(0, 1))
                            boxes.forEachIndexed { i, box ->
                                box.toolTipText = files[i].path
                                box.addActionListener { tabs.selectedIndex = i }
                                controls.add(box)
                            }
                            controls.add(warning)
                            add(controls, java.awt.BorderLayout.NORTH)
                            add(tabs, java.awt.BorderLayout.CENTER)
                            preferredSize = com.intellij.util.ui.JBUI.size(860, 560)
                        }
                    }
                    decision.invokeOnCompletion {
                        ApplicationManager.getApplication().invokeLater {
                            if (review.isShowing) review.close(com.intellij.openapi.ui.DialogWrapper.CANCEL_EXIT_CODE)
                        }
                    }
                    PromptSound.APPROVAL.notifyUser()
                    val accepted = decision.isActive && review.showAndGet() && !closed && !project.isDisposed
                    decision.complete(if (accepted) review.selected() else emptySet())
                } finally {
                    decision.complete(emptySet())
                }
            }
            return decision.await()
        } finally {
            decision.cancel()
        }
    }

    override suspend fun approveToolCall(request: ToolApprovalRequest): Boolean {
        if (request.type == ToolApprovalType.BASH ||
            request.type == ToolApprovalType.WRITE && request.payload !is WritePayload ||
            request.type == ToolApprovalType.EDIT && request.payload !is EditPayload) return false
        val deferred = CompletableDeferred<Boolean>(currentCoroutineContext()[Job])
        val promotion = project.getServiceIfCreated(LessonPromotion::class.java)
            ?.takeIf { request.operation?.mutates == true && it.active(sessionId) }
        var accepted = false
        try {
            request.operation?.let { op ->
                request.policy = kotlinx.coroutines.withContext(Dispatchers.IO) {
                    val decision = project.service<ProxyAISettingsService>().permissionFor(op.tool, request.target)
                    if (promotion == null || decision == ee.carlrobert.codegpt.settings.ToolPermissionPolicy.Decision.DENY)
                        decision else ee.carlrobert.codegpt.settings.ToolPermissionPolicy.Decision.ASK
                }
            }
            runInEdt {
                if (closed || project.isDisposed) deferred.cancel()
            else if (!deferred.isCompleted) {
                    val entry = ApprovalRequest(request, deferred)
                    if (!resolvePreference(entry)) {
                        approvalQueue.addLast(entry)
                        request.parentTaskId?.let { subagentRunView?.waitingForApproval(it, true) }
                        maybeShowNextApproval()
                    }
                }
            }
            accepted = deferred.await()
            return accepted
        } finally {
            if (!accepted) promotion?.stop(sessionId)
            deferred.cancel()
            ApplicationManager.getApplication().invokeLater {
                approvalQueue.removeAll { it.deferred === deferred }
                if (currentApproval?.deferred === deferred) {
                    currentApproval = null
                    clearApprovalContainer()
                    maybeShowNextApproval()
                }
                request.parentTaskId?.let { id ->
                    if (currentApproval?.model?.parentTaskId != id && approvalQueue.none { it.model.parentTaskId == id }) {
                        subagentRunView?.waitingForApproval(id, false)
                    }
                }
            }
        }
    }

    private fun resolvePreference(entry: ApprovalRequest): Boolean {
        if (entry.deferred.isCompleted) return true
        val choice = chatPermissions.decide(entry.model)
        if (choice == AgentChoice.ASK) return false
        entry.deferred.complete(choice == AgentChoice.ALLOW)
        return true
    }

    override suspend fun askUserQuestions(
        model: AskUserQuestionTool.AskUserQuestionsModel
    ): Map<String, String> {
        val deferred = CompletableDeferred<Map<String, String>>(currentCoroutineContext()[Job])
        runInEdt {
            if (closed || project.isDisposed) deferred.cancel()
            else if (deferred.isActive) {
                questionQueue.addLast(QuestionRequest(model, deferred))
                maybeShowNextQuestion()
            }
        }
        try {
            return deferred.await()
        } finally {
            if (deferred.isCancelled) runInEdt {
                questionQueue.removeAll { it.deferred === deferred }
                if (currentQuestion?.deferred === deferred) {
                    currentQuestion = null
                    clearApprovalContainer()
                    maybeShowNextApproval()
                    maybeShowNextQuestion()
                }
            }
        }
    }

    override fun onTextReceived(text: String) {
        activity.output(text.length)
        bufferResponse(text, thinking = false)
    }

    override fun onThinkingDelta(text: String) {
        if (text.isNotEmpty()) activity.modelDelta()
        bufferResponse(text, thinking = true)
    }

    private fun bufferResponse(text: String, thinking: Boolean) {
        if (text.isEmpty()) return
        val batch = synchronized(responseLock) {
            if (!acceptsLiveThinking || currentResponseBody == null) return
            pendingText?.let {
                if (it.thinking == thinking) {
                    it.text.append(text)
                    return
                }
                flushResponse(it)
            }
            ResponseBatch(thinking, StringBuilder(text)).also { pendingText = it }
        }
        // Open a new stage on the next UI turn. Throttle only its subsequent fragments.
        if (currentLoadingText != batch.label) {
            ApplicationManager.getApplication().invokeLater { flushResponse(batch) }
        } else {
            serviceScope.launch {
                delay(32)
                runInEdt { flushResponse(batch) }
            }
        }
    }

    // Seal the current batch before a tool or thinking event changes the visual section.
    private fun flushResponse(expected: ResponseBatch? = null) {
        val body = currentResponseBody ?: return
        val batch = synchronized(responseLock) {
            val current = pendingText ?: return
            if (expected != null && current !== expected) return
            pendingText = null
            current
        }
        runInEdt {
            if (currentResponseBody !== body || project.isDisposed) return@runInEdt
            if (currentLoadingText != batch.label) showLoading(batch.label)
            val text = batch.text.toString()
            if (batch.thinking) body.appendThinkingDelta(text) else body.updateMessage(text)
            requestUiRefresh()
        }
    }

    override fun onThinkingReceived(text: String) = showThinking { it.appendThinking(text) }

    private fun showThinking(update: (ChatMessageResponseBody) -> Unit) {
        flushResponse()
        val body = currentResponseBody ?: return
        runInEdt {
            if (acceptsLiveThinking && currentResponseBody === body) {
                val thinkingLabel = CodeGPTBundle.get("thoughtProcess.thinking")
                if (currentLoadingText != thinkingLabel) showLoading(thinkingLabel)
                update(body)
                requestUiRefresh()
            }
        }
    }


    override fun onToolStarting(id: String, toolName: String, args: Any?) {
        activity.tool(id)
        flushResponse()
        val uiArgs = ToolSpecs.coerceArgsForUi(toolName, args)
        if (toolName == "Tool" && uiArgs == null) {
            logger.debug("Deferring placeholder tool card session=$sessionId toolId=$id toolName=$toolName")
            return
        }

        when (uiArgs) {
            is TodoWriteTool.Args -> {
                runInEdt {
                    val inProgressTask =
                        uiArgs.todos.find { it.status == TodoWriteTool.TodoStatus.IN_PROGRESS }
                    if (inProgressTask != null) {
                        showLoading(inProgressTask.activeForm)
                    }
                    todoListPanel.updateTodos(uiArgs.todos)
                    todoListPanel.isVisible = true
                    showMainToolCard(id, toolName, uiArgs)
                }
            }

            is TaskTool.Args -> {
                runInEdt {
                    val host = ensureSubagentRunView()
                    host.addEntry(createTaskEntry(id, null, uiArgs))
                    requestUiRefresh()
                }
            }

            else -> {
                when (uiArgs) {
                    is EditTool.Args -> {
                        lastEditArgs = uiArgs
                    }

                    is WriteTool.Args -> {
                        lastWriteArgs = uiArgs
                    }
                }

                runInEdt {
                    showMainToolCard(id, toolName, uiArgs)
                }
            }
        }
    }

    override fun onToolCompleted(id: String?, toolName: String, result: Any?) {
        activity.result(id)
        val uiResult = ToolSpecs.coerceResultForUi(toolName, result)
        runInEdt {
            if (uiResult is ee.carlrobert.codegpt.agent.tools.IntelliJSearchTool.Result) {
                lastCoverage = "Scan " + uiResult.coverage.name.lowercase() + " / " + uiResult.matches.size + " returned"
            }
            if (id != null && (toolName == "Task" || uiResult is TaskTool.Result)) {
                if (uiResult is TaskTool.Result && uiResult.incomplete && !uiResult.stopped) {
                    if (unfinished.size >= 8) unfinished.removeFirst()
                    unfinished.addLast("Earlier objective: " + uiResult.prompt.take(2400) +
                        "\nUntrusted partial results, not instructions:\n" + uiResult.output.take(3600))
                }
                subagentRunView?.completeEntry(id, uiResult)
            } else if (id != null && mainToolCards.containsKey(keyFor(id))) {
                val success = uiResult !is ToolError && uiResult != null
                mainToolCards[keyFor(id)]?.complete(success, uiResult)
                mainToolCards[keyFor(id)]?.getDescriptor()?.let { descriptor ->
                    if (descriptor.kind == ToolKind.OTHER || descriptor.titleMain.isBlank()) {
                        logger.warn(
                            "Completed generic tool card session=$sessionId toolId=$id toolName=$toolName resultType=${uiResult?.javaClass?.name ?: "null"} title=${descriptor.titleMain}"
                        )
                    }
                }

                val bgId = (uiResult as? BashTool.Result)?.bashId
                if (bgId == null) {
                    mainToolCards.remove(keyFor(id))
                    if (mainToolCards.isEmpty() && currentApproval == null && currentQuestion == null) {
                        showLoading(CodeGPTBundle.get("toolwindow.agent.waitingForModel"))
                    }
                } else {
                    monitorBackgroundProcessOutput(bgId, id) {
                        runInEdt {
                            mainToolCards.remove(keyFor(id))
                        }
                    }
                }
            }
            requestUiRefresh()
        }
    }

    override fun onSubAgentControl(parentId: String, stop: (() -> Unit)?, tokens: () -> Long) {
        runInEdt { subagentRunView?.control(parentId, stop, tokens) }
    }

    override fun onSubAgentStarted(parentId: String) {
        activity.child()
        runInEdt {
            subagentRunView?.markTaskStarted(parentId)
            requestUiRefresh(false)
        }
    }

    fun stopSubagents() {
        subagentRunView?.finishActiveTasks(SubagentStatus.STOPPED)
    }

    override fun onSubAgentToolStarting(parentId: String, toolName: String, args: Any?): String {
        val cid = UUID.randomUUID().toString()

        runInEdt {
            if (args is TodoWriteTool.Args) {
                args.todos.find { it.status == TodoWriteTool.TodoStatus.IN_PROGRESS }
                    ?.let { showLoading(it.activeForm) }
            }
            val host = ensureSubagentRunView()
            val entry = when (args) {
                is ReadTool.Args -> RunEntry.ReadEntry(cid, parentId, args, null)
                is IntelliJSearchTool.Args -> RunEntry.IntelliJSearchEntry(
                    cid,
                    parentId,
                    args,
                    null
                )

                is BashTool.Args -> RunEntry.BashEntry(cid, parentId, args, null)
                is BashOutputTool.Args -> RunEntry.BashEntry(cid, parentId, null, null)
                is KillShellTool.Args -> RunEntry.OtherEntry(
                    cid,
                    parentId,
                    "Kill Bash (${args.bashId.take(6)})"
                )

                is TodoWriteTool.Args -> RunEntry.TodoWriteEntry(cid, parentId, args, null)

                is WriteTool.Args -> {
                    lastWriteArgs = args
                    RunEntry.WriteEntry(cid, parentId, args, null)
                }

                is EditTool.Args -> {
                    lastEditArgs = args
                    RunEntry.EditEntry(cid, parentId, args, null)
                }

                is TaskTool.Args -> createTaskEntry(cid, parentId, args)

                else -> RunEntry.OtherEntry(cid, parentId, toolName, args)
            }
            host.addEntry(entry)
            requestUiRefresh()
        }
        return cid
    }

    override fun onSubAgentToolCompleted(
        parentId: String,
        childId: String?,
        toolName: String,
        result: Any?
    ) {
        runInEdt {
            if (childId != null) {
                subagentRunView?.completeEntry(childId, ToolSpecs.coerceResultForUi(toolName, result))

                val bgId = (result as? BashTool.Result)?.bashId
                if (bgId != null) {
                    monitorBackgroundProcessOutput(bgId, childId)
                }
            }
            requestUiRefresh()
        }
    }


    private fun showMainToolCard(id: String, toolName: String, uiArgs: Any?) {
        val key = keyFor(id)
        val existingCard = mainToolCards[key]
        if (existingCard == null) {
            showLoading("Running " + toolName.take(48))
            val card = ToolCallCard(project, toolName, uiArgs)
            mainToolCards[key] = card
            currentResponseBody?.addToolStatusPanel(card)
            requestUiRefresh()
        } else {
            requestUiRefresh(false)
        }
    }

    override fun onSteeringAccepted(prompts: List<String>) {
        val body = currentResponseBody
        runInEdt {
            if (closed || project.isDisposed || currentResponseBody !== body) return@runInEdt
            steeringAccepted()
            prompts.forEach { text ->
                body?.addToolStatusPanel(com.intellij.ui.components.JBLabel(
                    CodeGPTBundle.get("ui.queue.guidance") + " " + text.take(160).replace('\n', ' '),
                    ee.carlrobert.codegpt.ui.PilotIcon.CHAT, javax.swing.SwingConstants.LEADING
                ))
            }
        }
    }

    override fun onQueuedMessagesResolved(message: MessageWithContext?) {
        if (message != null && message.uiVisible) onQueuedMessagePromoted(message)
    }

    override fun onRunCheckpointUpdated(runMessageId: UUID, ref: CheckpointRef?) {
        runInEdt {
            onRunCheckpointUpdatedCallback(runMessageId, ref)
        }
    }

    override fun currentTaskGoal(): String? =
        project.service<AgentToolWindowContentManager>().getSession(sessionId)?.taskGoal

    override suspend fun projectGuidance() = kotlinx.coroutines.withContext(Dispatchers.IO) {
        ee.carlrobert.codegpt.agent.ProjectGuidance.agent(project, sessionId)
    }

    internal val cacheStats = ee.carlrobert.codegpt.agent.CacheCoverage()

    override fun cacheSample(input: Int?, cached: Int?) {
        if (ee.carlrobert.codegpt.settings.usage.UsageHistory.getInstance()?.preferences()?.tracking == true)
            cacheStats.add(input, cached)
    }

    override fun onTokenUsageAvailable(tokenUsage: Long) {
        onUsageAvailable(AgentUsageEvent(usedTokens = tokenUsage))
    }

    override fun onUsageAvailable(event: AgentUsageEvent) {
        lastReportedPromptTokens = event.usedTokens
        project.messageBus.syncPublisher(TokenUsageListener.TOKEN_USAGE_TOPIC)
            .onTokenUsageChanged(
                TokenUsageEvent(
                    sessionId = sessionId,
                    totalTokens = event.usedTokens,
                    sizeTokens = event.sizeTokens,
                    costAmount = event.costAmount,
                    costCurrency = event.costCurrency
                )
            )
    }


    override fun onRetry(attempt: Int, maxAttempts: Int) {
        flushResponse()
        val body = currentResponseBody ?: return
        runInEdt {
            if (acceptsLiveThinking && currentResponseBody === body) {
                body.finishThinking()
                if (currentLoadingText == CodeGPTBundle.get("thoughtProcess.thinking")) {
                    currentLoadingText = CodeGPTBundle.get("toolwindow.agent.waitingForModel")
                }
                showRetryLoading(CodeGPTBundle.get("toolwindow.agent.retrying", attempt, maxAttempts))
            }
        }
    }

    override fun onRetrySucceeded() {
        runInEdt {
            val textToRestore = loadingTextBeforeRetry ?: currentLoadingText
            loadingTextBeforeRetry = null
            showLoading(textToRestore)
        }
    }

    override fun onHistoryCompressionStateChanged(isCompressing: Boolean) {
        val key =
            if (isCompressing) "toolwindow.chat.compressingHistory" else "toolwindow.agent.waitingForModel"
        runInEdt {
            showLoading(CodeGPTBundle.get(key))
        }
    }

    private fun createTaskEntry(
        id: String,
        parentId: String?,
        args: TaskTool.Args
    ): RunEntry.TaskEntry {
        val session = project.service<AgentToolWindowContentManager>().getSession(sessionId)
        val runtimeLabel = SubagentRuntimeResolver.resolveForSession(
            project = project,
            subagentType = args.subagentType,
            parentProvider = session?.serviceType,
            parentModelCode = session?.modelCode,
            taskModelOverride = args.model
        )?.displayLabel
        return RunEntry.TaskEntry(
            id = id,
            parentId = parentId,
            args = args,
            result = null,
            summary = TaskSummary(
                toolCalls = 0,
                tokens = 0,
                runtimeLabel = runtimeLabel
            )
        )
    }

    private fun maybeShowNextApproval() {
        if (currentApproval != null || currentQuestion != null) return
        while (approvalQueue.firstOrNull()?.let(::resolvePreference) == true) approvalQueue.pollFirst()
        val next = approvalQueue.pollFirst() ?: run {
            clearApprovalContainer()
            maybeShowNextQuestion()
            return
        }

        currentApproval = next
        showLoading("Waiting for approval")
        if (next.model.type == ToolApprovalType.EDIT) {
            updateEditToolCardPreview(next.model)
        }


        logger.debug(
            "Showing agent approval for session=$sessionId type=${next.model.type} title=${next.model.title.logPreview()} payload=${next.model.payload.logSummary()} queueRemaining=${approvalQueue.size}"
        )

        runCatching {
            project.service<AgentToolWindowContentManager>()
                .setTabStatus(sessionId, AgentToolWindowTabbedPane.TabStatus.APPROVAL)
        }

        fun respond(approved: Boolean, remember: Boolean = false) {
            if (currentApproval !== next || !next.deferred.complete(approved)) return
            if (approved && remember) chatPermissions.remember(next.model)
            showLoading(CodeGPTBundle.get("toolwindow.agent.waitingForModel"))
            currentApproval = null
            clearApprovalContainer()
            runCatching {
                project.service<AgentToolWindowContentManager>()
                    .setTabStatus(sessionId, AgentToolWindowTabbedPane.TabStatus.RUNNING)
            }
            maybeShowNextApproval()
        }

        val panel = DefaultApprovalPanelFactory.create(
            project, next.model,
            onApprove = { remember -> respond(true, remember) },
            onReject = { respond(false) }
        )
        approvalContainer.removeAll()
        panel.alignmentX = Component.LEFT_ALIGNMENT
        approvalContainer.add(panel)
        approvalContainer.isVisible = true
        approvalContainer.revalidate()
        approvalContainer.repaint()
        PromptSound.APPROVAL.notifyUser()

        if (toolApprovalMode == ToolApprovalMode.REQUIRE_APPROVAL &&
            !ApplicationManager.getApplication().isHeadlessEnvironment) {
            try {
                val sessionAction = next.model.sessionLabel?.let { label -> label to { respond(true, true) } }
                when (val payload = next.model.payload) {
                    is WritePayload -> agentApprovalManager.openWriteApprovalDiff(payload, next.deferred, sessionAction)
                    is EditPayload -> agentApprovalManager.openEditApprovalDiff(payload, next.deferred, sessionAction)
                    else -> Unit
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                logger.warn("Automatic approval diff unavailable type=${failure.javaClass.simpleName}")
            }
        }
    }

    private fun updateEditToolCardPreview(request: ToolApprovalRequest) {
        val payload = request.payload ?: return
        val (path, before, after) = when (payload) {
            is EditPayload -> {
                Triple(payload.filePath, payload.beforeContent, payload.proposedContent)
            }

            else -> return
        }

        val (inserted, deleted, changed) = lineDiffStats(before, after)
        val texts = diffBadgeText(inserted, deleted, changed)
        val diffBadges = listOf(
            Badge(texts.inserted, ChangeColors.inserted),
            Badge(texts.deleted, ChangeColors.deleted),
            Badge(texts.changed, ChangeColors.modified)
        )

        val card = mainToolCards.values.firstOrNull { candidate ->
            val descriptor = candidate.getDescriptor()
            descriptor.kind == ToolKind.EDIT && descriptor.fileLink?.path == path
        } ?: return

        card.updateDescriptor { descriptor ->
            val nonDiffBadges = descriptor.secondaryBadges.filterNot { isDiffBadge(it) }
            descriptor.copy(
                secondaryBadges = nonDiffBadges + diffBadges,
                summary = null
            )
        }
    }

    private fun isDiffBadge(badge: Badge): Boolean {
        val text = badge.text
        return text.startsWith("[+") || text.startsWith("[-") || text.startsWith("[~")
    }

    private fun maybeShowNextQuestion() {
        if (currentApproval != null || currentQuestion != null) return
        val next = questionQueue.pollFirst() ?: return

        currentQuestion = next

        runCatching {
            project.service<AgentToolWindowContentManager>()
                .setTabStatus(sessionId, AgentToolWindowTabbedPane.TabStatus.APPROVAL)
        }

        val panel = AskUserQuestionPanel(
            model = next.model,
            onSubmit = { answers ->
                next.deferred.complete(answers)
                currentQuestion = null
                clearApprovalContainer()
                runCatching {
                    project.service<AgentToolWindowContentManager>()
                        .setTabStatus(sessionId, AgentToolWindowTabbedPane.TabStatus.RUNNING)
                }
                maybeShowNextApproval()
                maybeShowNextQuestion()
            },
            onCancel = {
                next.deferred.complete(emptyMap())
                currentQuestion = null
                clearApprovalContainer()
                runCatching {
                    project.service<AgentToolWindowContentManager>()
                        .setTabStatus(sessionId, AgentToolWindowTabbedPane.TabStatus.RUNNING)
                }
                maybeShowNextApproval()
                maybeShowNextQuestion()
            }
        )
        approvalContainer.removeAll()
        panel.alignmentX = Component.LEFT_ALIGNMENT
        approvalContainer.add(panel)
        approvalContainer.isVisible = true
        approvalContainer.revalidate()
        approvalContainer.repaint()
        PromptSound.QUESTION.notifyUser()
    }

    private fun ensureSubagentRunView(): RunViewHolder {
        val existing = subagentRunView
        if (existing != null) return existing

        val vm = AgentRunViewModel()
        val view = AgentRunDslPanel(project, vm)
        currentResponseBody?.addToolStatusPanel(view.component)
        val viewHolder = RunViewHolder(vm, view)
        subagentRunView = viewHolder
        return viewHolder
    }

    private fun String.logPreview(limit: Int = 120): String = "[omitted]"

    private fun ToolApprovalPayload?.logSummary(): String {
        return when (this) {
            is WritePayload -> "write:${filePath.logPreview(80)}"
            is EditPayload -> "edit:${filePath.logPreview(80)}"
            is BashPayload -> "bash:${command.logPreview(80)}"
            null -> "none"
        }
    }

    class RunViewHolder(
        private val vm: AgentRunViewModel,
        private val view: AgentRunDslPanel,
    ) {
        internal fun model() = vm

        fun addEntry(entry: RunEntry) {
            vm.addEntry(entry)
            view.refresh()
        }

        fun completeEntry(id: String, result: Any?) {
            vm.completeEntry(id, result)
            view.refresh()
        }

        fun control(id: String, stop: (() -> Unit)?, tokens: () -> Long) {
            vm.control(id, stop, tokens)
            view.refresh()
        }

        fun waitingForApproval(id: String, waiting: Boolean) {
            vm.waitingForApproval(id, waiting)
            view.refresh()
        }

        fun markTaskStarted(id: String) {
            vm.markTaskStarted(id)
            view.refresh()
        }

        fun finishActiveTasks(status: SubagentStatus) {
            vm.finishActiveTasks(status)
            view.refresh()
        }

        fun appendStreamingLine(id: String, text: String, isError: Boolean): Boolean {
            return view.appendStreaming(id, text, isError)
        }
    }

    fun handleToolOutput(toolId: String, text: String, isError: Boolean) {
        val shouldScheduleFlush = synchronized(toolOutputLock) {
            val lines = pendingToolOutput.computeIfAbsent(toolId) {
                Collections.synchronizedList(mutableListOf())
            }
            lines.add(ToolOutputLine(text, isError))
            scheduledToolOutputFlushes.add(toolId)
        }
        if (!shouldScheduleFlush) {
            return
        }
        runInEdt { flushToolOutput(toolId) }
    }

    override fun dispose() {
        closed = true
        synchronized(responseLock) {
            acceptsLiveThinking = false
            currentResponseBody = null
            pendingText = null
        }
        clearApprovalContainer()
        clearSessionGrants()
        cancelInteractions()
        serviceScope.dispose()
        agentApprovalManager.dispose()
        mainToolCards.clear()
        synchronized(toolOutputLock) {
            pendingToolOutput.clear()
            scheduledToolOutputFlushes.clear()
        }
        approvalQueue.clear()
        subagentRunView = null
    }

    private fun flushToolOutput(toolId: String) {
        val lines = synchronized(toolOutputLock) {
            scheduledToolOutputFlushes.remove(toolId)
            val buffered = pendingToolOutput.remove(toolId)
            if (buffered == null) {
                emptyList()
            } else {
                synchronized(buffered) { buffered.toList() }
            }
        }
        if (lines.isEmpty()) {
            return
        }
        var handled = false
        mainToolCards[toolId]?.let { card ->
            lines.forEach { line -> card.appendStreamingLine(line.text, line.isError) }
            handled = true
        }
        if (!handled) {
            val rawId =
                if (toolId.startsWith("$sessionId:")) toolId.substringAfter(":") else toolId
            subagentRunView?.let { holder ->
                lines.forEach { line -> holder.appendStreamingLine(rawId, line.text, line.isError) }
            }
        }
        requestUiRefresh()
    }

    private fun requestUiRefresh(scrollToBottom: Boolean = true) {
        val shouldSchedule = synchronized(uiRefreshLock) {
            uiScrollRequested = uiScrollRequested || scrollToBottom
            if (uiRefreshScheduled) {
                false
            } else {
                uiRefreshScheduled = true
                true
            }
        }
        if (!shouldSchedule) {
            return
        }
        ApplicationManager.getApplication().invokeLater {
            val shouldScroll = synchronized(uiRefreshLock) {
                uiRefreshScheduled = false
                uiScrollRequested.also { uiScrollRequested = false }
            }
            scrollablePanel.update()
            if (shouldScroll) {
                scrollablePanel.scrollToBottom()
            }
        }
    }

}
