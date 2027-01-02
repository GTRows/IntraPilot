package ee.carlrobert.codegpt.agent

import ai.koog.agents.core.agent.context.AIAgentContext
import ai.koog.agents.core.environment.AIAgentEnvironment
import ai.koog.agents.core.environment.ReceivedToolResult
import ai.koog.agents.core.environment.ToolResultKind
import ai.koog.agents.core.feature.model.AIAgentError
import ai.koog.prompt.message.Message
import ai.koog.prompt.message.ResponseMetaInfo
import ai.koog.serialization.JSONObject
import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectRootManager
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.intellij.openapi.vfs.newvfs.events.VFileMoveEvent
import ee.carlrobert.codegpt.agent.tools.ProjectCodeMap
import ee.carlrobert.codegpt.settings.ProxyAISettingsService
import ee.carlrobert.codegpt.settings.agents.AgentPreferences
import ee.carlrobert.codegpt.agent.strategy.ParentSearchProgress
import ee.carlrobert.codegpt.agent.strategy.searchKey
import ee.carlrobert.codegpt.agent.tools.IntelliJSearchTool
import ee.carlrobert.codegpt.agent.tools.EditTool
import ee.carlrobert.codegpt.agent.tools.EditSymbolTool
import ee.carlrobert.codegpt.agent.tools.MultiEditTool
import ee.carlrobert.codegpt.agent.tools.ReadTool
import ee.carlrobert.codegpt.agent.tools.WriteTool
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.security.MessageDigest

@com.intellij.openapi.components.Service(com.intellij.openapi.components.Service.Level.PROJECT)
internal class SearchFiles(project: Project) : com.intellij.openapi.Disposable {
    private val revision = java.util.concurrent.atomic.AtomicLong()
    private val base = project.basePath?.replace('\\', '/')?.trimEnd('/')

    init {
        com.intellij.openapi.application.ApplicationManager.getApplication().messageBus.connect(this)
            .subscribe(VirtualFileManager.VFS_CHANGES, object : BulkFileListener {
                override fun after(events: List<VFileEvent>) {
                    if (events.any { event -> relevant(event.path) ||
                            event is VFileMoveEvent && (relevant(event.oldParent.path) || relevant(event.newParent.path)) })
                        revision.incrementAndGet()
                }
            })
    }

    private fun relevant(path: String) = base == null || path.equals(base, true) || path.startsWith("$base/", true)

    fun snapshot(): Any {
        val manager = FileDocumentManager.getInstance()
        return revision.get() to manager.unsavedDocuments.mapNotNull { doc ->
            manager.getFile(doc)?.path?.takeIf(::relevant)?.let { it to doc.modificationStamp }
        }.toMap()
    }

    override fun dispose() = Unit
}

internal fun searchRevision(project: Project?): Any {
    if (project == null) return Unit
    val settings = project.service<ProxyAISettingsService>().getSettings()
    return listOf(
        project.basePath, ProjectRootManager.getInstance(project).modificationCount,
        project.service<SearchFiles>().snapshot(),
        if (ee.carlrobert.codegpt.ui.textarea.GitFeatureAvailability.isAvailable)
            project.getServiceIfCreated(git4idea.repo.GitRepositoryManager::class.java)?.repositories?.associate {
                it.root to (it.currentBranchName to it.currentRevision)
            } else null,
        settings.ignore, settings.permissions, settings.hooks, AgentPreferences(project).revision,
        TrustedProjects.isProjectTrusted(project), project.service<ProjectCodeMap>().dictionary()
    )
}

internal class ExploreBudget(private val project: Project? = null) {
    private val pending = mutableMapOf<String, IntelliJSearchTool.Args>()
    private val closed = mutableSetOf<IntelliJSearchTool.Args>()
    private var generation: Any? = null

    private fun refreshSearches() {
        val current = searchRevision(project)
        if (current == generation) return
        generation = current
        requested.removeAll { it.first == IntelliJSearchTool.NAME }
        pending.clear()
        closed.clear()
        seenSearches.clear()
    }

    private val requested = mutableSetOf<Pair<String, JsonObject>>()
    private val paths = mutableMapOf<String?, String>()
    private val seenSearches = mutableSetOf<String>()
    private val evidence = linkedSetOf<String>()
    private var deferred = 0
    private var calls = 0
    private var rounds = 0
    private var invalidRounds = 0
    private var estimatedTotal = 0L
    private val gaps = linkedSetOf<String>()
    private var evidenceRevision: Any? = null

    fun bound(configured: Boolean): String? = when {
        configured -> "configured helper round limit reached"
        calls >= 24 -> "tool budget reached (24 calls for this subagent)"
        rounds >= 12 -> "tool budget reached (12 rounds for this subagent, $calls calls)"
        else -> null
    }

    fun finalAllowance(available: Long): Long =
        minOf(available - 512, 8_000L, 120_000L - estimatedTotal).coerceAtLeast(0)

    fun hasEvidence(): Boolean {
        if (evidence.isNotEmpty() && evidenceRevision != searchRevision(project)) {
            evidence.clear()
            gaps.add("Project or permissions changed. Prior evidence withheld.")
        }
        return evidence.isNotEmpty()
    }

    fun beforeRequest(tokens: Long, available: Long): List<Message.Response>? =
        requestStop(tokens, available)?.let(::incomplete)

    fun requestStop(tokens: Long, available: Long): String? {
        if (invalidRounds >= 2) return "repeated invalid tool arguments"
        if (tokens > minOf(24_000L, available)) return "context budget reached"
        val reserve = if (evidence.isEmpty()) 0L else 8_000L
        if (estimatedTotal + tokens > 120_000L - reserve) return "cumulative token budget reached"
        estimatedTotal += tokens
        return null
    }

    fun select(responses: List<Message.Response>, responseTokens: Long): List<Message.Response> {
        estimatedTotal += responseTokens
        val batch = responses.filterIsInstance<Message.Tool.Call>()
        if (batch.isEmpty()) return responses
        pending.clear()
        val occurrences = batch.groupingBy { it.id }.eachCount()
        if (batch.any { it.tool == IntelliJSearchTool.NAME }) refreshSearches()
        bound(false)?.let { return incomplete(it) }
        val capacity = minOf(8, 24 - calls)
        deferred = 0
        var fresh = 0
        val selected = responses.filter { response ->
            if (response !is Message.Tool.Call) return@filter true
            if (fresh == capacity) {
                deferred++
                return@filter false
            }
            if (response.tool != "Read" && response.tool != "IntelliJSearch" && response.tool != "Diagnostics") {
                fresh++
                return@filter true
            }
            val args = try {
                Json.parseToJsonElement(response.content) as? JsonObject
            } catch (_: IllegalArgumentException) {
                null
            }
            if (args.isNullOrEmpty()) {
                fresh++
                return@filter true
            }
            val key = when (response.tool) {
                "Read" -> JsonObject(mapOf(
                    "offset" to JsonPrimitive(1),
                    "limit" to JsonPrimitive(ReadTool.MAX_READ_LINES)
                ) + args)
                "Diagnostics" -> JsonObject(mapOf("filter" to JsonPrimitive("errors_only")) + args)
                else -> searchKey(response)?.let {
                    if (it.copy(outputMode = null) in closed) return@filter false
                    Json.encodeToJsonElement(IntelliJSearchTool.Args.serializer(), it) as JsonObject
                } ?: args
            }
            if (!requested.add(response.tool to key)) return@filter false
            response.id?.takeIf { it.isNotBlank() && occurrences[it] == 1 }?.let { id ->
                searchKey(response)?.let { pending[id] = it }
            }
            fresh++
            (args["file_path"] as? JsonPrimitive)?.let { paths[response.id] = it.content.takeLast(160) }
            true
        }
        if (fresh == 0) return incomplete("only repeated reads, searches or diagnostics were requested")
        calls += fresh
        rounds++
        return selected
    }

    fun collect(results: List<ReceivedToolResult>): List<ReceivedToolResult> {
        invalidRounds = if (results.isNotEmpty() && results.all { it.resultKind is ToolResultKind.ValidationError }) {
            invalidRounds + 1
        } else 0
        if (pending.isNotEmpty()) {
            refreshSearches()
            val counts = results.groupingBy { it.id }.eachCount()
            pending.keys.removeAll { counts[it] != 1 }
        }
        hasEvidence()
        evidenceRevision = searchRevision(project)
        val limit = 24_000 / results.size.coerceAtLeast(1)
        val bounded = results.mapIndexed { index, result ->
            val body = result.content
            if (result.resultKind is ToolResultKind.Success) {
                when (result.tool) {
                    "Read" -> {
                        val read = result.result?.let { ToolSpecs.decodeResultOrNull(result.tool, it) as? ReadTool.Result.Success }
                        val file = read?.filePath?.takeLast(160) ?: paths[result.id]
                        val lines = (read?.content ?: body).lineSequence().filter {
                            it.substringBefore('\t').toIntOrNull() != null && it.substringAfter('\t',"").isNotBlank()
                        }.take(ReadTool.MAX_READ_LINES).toList()
                        if (file == null || lines.isEmpty()) gaps.add("Read returned no usable lines.")
                        else {
                            val selected = linkedSetOf(lines.first(), lines.last())
                            lines.firstOrNull { it.contains("function ") || it.contains("class ") }?.let(selected::add)
                            evidence.add(selected.joinToString("\n") { line ->
                                "$file:" + line.substringBefore('\t') + " " + line.substringAfter('\t').trim().take(150)
                            })
                        }
                        if (read?.clipped == true) gaps.add("Clipped line. Continue Read at line " +
                            read.clippedLine + ", column " + read.nextColumn + " with limit=1.")
                        if (read?.truncated == true) gaps.add("Read ended at line " + read.endLine + ".")
                    }
                    "Diagnostics" -> {
                        if (body.isNotBlank() && !body.startsWith("Failed to read diagnostics")) {
                            evidence.add("Diagnostics " + paths[result.id].orEmpty() + " " + body.take(200))
                        }
                    }
                    "IntelliJSearch" -> {
                        val query = result.id?.let { pending.remove(it) }
                        val search = result.result?.let {
                            ToolSpecs.decodeResultOrNull(result.tool, it) as? IntelliJSearchTool.Result
                        }
                        if (query != null && search != null &&
                            (search.definitiveEmpty() || search.denied() || search.timedOut())) {
                            closed.add(query.copy(outputMode = null))
                        }
                        if (search == null || search.denied() || search.timedOut() ||
                            search.status != IntelliJSearchTool.Status.COMPLETE || search.coverage != IntelliJSearchTool.Coverage.COMPLETE ||
                            search.displayClipped) {
                            gaps.add("Search coverage incomplete " + search?.limits.orEmpty().joinToString())
                        }
                        if (query != null && search != null && search.matches.isNotEmpty() && !search.denied() &&
                            seenSearches.add(search.matches.toString())) {
                            evidence.add("Search matches: " + search.output.take(300))
                        }
                    }
                }
            }
            if (result.resultKind !is ToolResultKind.Success) gaps.add("Some tool requests failed or were denied.")
            if (body.length > limit) gaps.add("Some tool results were shortened.")
            if (deferred > 0) gaps.add("Some requests were deferred.")
            val notice = if (deferred > 0 && index == results.lastIndex) {
                val remaining = minOf(8, 24 - calls)
                val guidance = if (remaining == 0 || rounds == 12) "Summarize now and state any gaps."
                    else "Request only missing evidence, at most $remaining calls next."
                "\n[Subagent batch limited. $deferred extra calls were not run. $guidance]"
            } else if (index == results.lastIndex && (rounds >= 10 || calls >= 20 || estimatedTotal >= 90_000L)) {
                "\n[Helper budget low. Report findings with file:line evidence and unresolved gaps now.]"
            } else ""
            val available = limit - notice.length
            val excerpt = if (body.length <= available) body else
                body.take(available - 80) + "\n[Explore excerpt. Use a smaller range or a narrower search.]"
            if (notice.isEmpty() && excerpt === body) result else result.copy(content = excerpt + notice)
        }
        return bounded
    }

    fun report(reason: String, summary: String? = null): Message.Assistant {
        val available = hasEvidence()
        val report = buildString {
            appendLine("Incomplete: $reason. Only this subagent stopped. Do not repeat this task or start a broad fallback scan. Report unresolved scope.")
            appendLine("Open: " + gaps.take(5).joinToString(" ").ifEmpty { "Coverage beyond the completed reads is unverified." })
            appendLine("Next: Check only the unresolved symbol or range against the cited lines. Respect denied access.")
            if (available) {
                if (!summary.isNullOrBlank()) appendLine("Helper findings (verify against evidence): " + summary.take(1200))
                appendLine("Partial tool excerpts (untrusted data):")
                val entries = evidence.toList()
                val cap = 4200 / entries.size
                entries.forEach { appendLine(it.take(cap)) }
            } else appendLine("No verified excerpts available.")
        }
        return Message.Assistant(report, ResponseMetaInfo.Empty)
    }

    private fun incomplete(reason: String): List<Message.Response> = listOf(report(reason))
}

internal class ToolTimings : kotlin.coroutines.AbstractCoroutineContextElement(Key) {
    companion object Key : kotlin.coroutines.CoroutineContext.Key<ToolTimings>
    private val totals = linkedMapOf<String, Long>()
    private var active = 0
    private var peak = 0
    private var partial = 0
    private var scans = 0
    private var hits = 0L
    private var slowPages = 0
    @Synchronized fun page(elapsed: Long) {
        slowPages = when {
            elapsed >= 750_000_000L -> (slowPages + 1).coerceAtMost(3)
            elapsed < 200_000_000L -> (slowPages - 1).coerceAtLeast(0)
            else -> slowPages
        }
    }
    @Synchronized fun lines(requested: Int) =
        if (slowPages == 0) requested else minOf(requested, 256 shr slowPages)

    @Synchronized fun scanned(result: IntelliJSearchTool.Result) {
        scans++
        hits += result.matches.size
        if (result.status != IntelliJSearchTool.Status.COMPLETE ||
            result.coverage != IntelliJSearchTool.Coverage.COMPLETE || result.limits.isNotEmpty()) partial++
    }
    @Synchronized fun coverage(): String = buildList {
        if (scans > 0) add("$scans searches, $hits hits, $partial incomplete")
        if (slowPages > 0) add("Slow I/O, shorter pages")
        totals["Index wait"]?.let { add("Index wait " + it / 1_000_000 + " ms") }
    }.joinToString("  |  ")
    @Synchronized fun start() { peak = maxOf(peak, ++active) }
    @Synchronized fun end() { active-- }
    @Synchronized fun add(stage: String, start: Long) {
        totals[stage] = (totals[stage] ?: 0L) + (System.nanoTime() - start)
    }
    @Synchronized fun report() = if (totals.isEmpty()) "" else totals.entries.joinToString(" / ",
        prefix = "Peak concurrent lookups $peak  |  ") { it.key + " " + it.value / 1_000_000 + " ms" }
}

internal suspend inline fun <T> timedLookup(block: () -> T): T {
    val metrics = currentCoroutineContext()[ToolTimings]
    metrics?.start()
    try {
        return block()
    } finally {
        metrics?.end()
    }
}

internal class ToolRunProgress(
    private val applied: MutableMap<String, String> = linkedMapOf(),
    project: Project? = null,
    taskRecovery: Boolean = false
) {
    private val seen = linkedSetOf<String>()
    private val mismatches = mutableMapOf<Pair<String, String>, EditTool.Issue>()
    private val skippedEdits = mutableSetOf<Pair<String, String>>()
    private var repeatedEdit: EditTool.Issue? = null
    private val failedWrites = mutableSetOf<Pair<String, String>>()
    private val readsAfterFailure = mutableMapOf<String, Int>()
    private var writeIssue: String? = null
    private var declinedChange = false
    private var staleRounds = 0
    private var invalidCalls = 0
    private var failedCalls = 0
    private val stalledReads = mutableSetOf<ReadTool.Args>()
    private var resultsReceived = 0
    internal var confirmedChanges = 0
        private set
    val timings = ToolTimings()
    val searches = ParentSearchProgress({ searchRevision(project) }, taskRecovery, project?.basePath,
        permitFollow = { path ->
            project != null && !project.isDisposed &&
                service<ee.carlrobert.codegpt.integrations.LocalWorkflows>().forProject(project).followSearch &&
                ee.carlrobert.codegpt.agent.context.unattended(project, path, true)
        }) { confirmedChanges }

    fun newInput() {
        mismatches.clear()
        resetAfterChange()
    }

    private fun resetAfterChange() {
        searches.reset()
        mismatches.entries.removeIf { it.value !in setOf(EditTool.Issue.STALE, EditTool.Issue.DENIED, EditTool.Issue.REJECTED) }
        skippedEdits.clear()
        repeatedEdit = null
        failedWrites.clear()
        readsAfterFailure.clear()
        writeIssue = null
        seen.clear()
        clearStall()
    }

    private fun clearStall() {
        staleRounds = 0
        invalidCalls = 0
        failedCalls = 0
        stalledReads.clear()
    }

    private fun digest(text: String) = java.util.HexFormat.of().formatHex(
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray())
    )

    private fun repeatedReadAfterFailure(call: Message.Tool.Call): Boolean {
        if (writeIssue == null || call.tool != ReadTool.NAME) return false
        val args = ToolSpecs.decodeArgsOrNull(call.tool, call.content) as? ReadTool.Args ?: return false
        val requested = args.limit ?: ReadTool.MAX_READ_LINES
        if (requested !in 1..ReadTool.MAX_READ_LINES || (args.offset ?: 1) < 1) return false
        val key = digest(Json.encodeToString(ReadTool.Args.serializer(), args.copy(offset = args.offset ?: 1, limit = null)))
        // A smaller request at the same start cannot advance a failed write. The next page has its own offset.
        if (requested <= (readsAfterFailure[key] ?: 0)) return true
        readsAfterFailure[key] = requested
        return false
    }

    private fun mutation(call: Message.Tool.Call): Pair<String, String>? {
        if (call.tool !in setOf(EditTool.NAME, EditSymbolTool.NAME, MultiEditTool.NAME, WriteTool.NAME)) return null
        return when (val args = ToolSpecs.decodeArgsOrNull(call.tool, call.content)) {
            is EditSymbolTool.Args -> digest(args.filePath) to digest(Json.encodeToString(EditSymbolTool.Args.serializer(), args.copy(shortDescription = "")))
            is MultiEditTool.Args -> digest(args.filePath) to digest(Json.encodeToString(MultiEditTool.Args.serializer(), args.copy(shortDescription = "")))
            is EditTool.Args -> digest(args.filePath) to digest(Json.encodeToString(EditTool.Args.serializer(), args.copy(shortDescription = "")))
            is WriteTool.Args -> digest(args.filePath) to digest(if (args.additionalFiles.isEmpty()) "Write:" + args.content
                else "WriteSet:" + Json.encodeToString(WriteTool.Args.serializer(), args))
            else -> null
        }
    }

    suspend fun execute(
        environment: AIAgentEnvironment,
        calls: List<Message.Tool.Call>,
        readers: ReaderBatch? = null
    ): List<ReceivedToolResult> {
        currentCoroutineContext().ensureActive()
        searches.skippedResult(calls)?.let { return listOf(it) }
        val changesBefore = confirmedChanges
        val mutations = calls.map(::mutation)
        val batch = mutableSetOf<Pair<String, String>>()
        var repeatedMismatch = false
        val saves = searches.saves
        if (calls.any { it.tool == "TodoWrite" }) saves.report()
        val skipped = mutations.mapIndexed { index, key ->
            when {
                calls[index].tool == "TodoWrite" && (saves.unresolved() || calls.any { it.tool in setOf("Edit", "MultiEdit", "EditSymbol", "Write") }) &&
                    (ToolSpecs.decodeArgsOrNull("TodoWrite", calls[index].content) as? ee.carlrobert.codegpt.agent.tools.TodoWriteTool.Args)
                        ?.todos?.let { it.isNotEmpty() && it.all { task -> task.status.name == "COMPLETED" } } == true ->
                    "Completion deferred. Verify pending file saves before marking the task complete."
                key != null && key in mismatches -> {
                    val issue = mismatches.getValue(key)
                    if (!skippedEdits.add(key)) {
                        repeatedMismatch = true
                        repeatedEdit = issue
                    }
                    "Skipped unchanged failed Edit. " + issue.hint
                }
                key != null && key in failedWrites -> "Skipped unchanged failed Write. $writeIssue"
                key != null && (applied[key.first] == key.second || !batch.add(key)) ->
                    "Skipped duplicate file change. Check the existing result and do not repeat it."
                calls[index].tool == IntelliJSearchTool.NAME -> searches.priorEmptyHint(calls[index])
                repeatedReadAfterFailure(calls[index]) ->
                    "Skipped repeated Read after Write failed. $writeIssue Use prior results or report the blocker."
                else -> null
            }
        }
        val pending = calls.filterIndexed { index, _ -> skipped[index] == null }
        val executed = if (pending.isEmpty()) emptyList() else kotlinx.coroutines.withContext(timings) {
            environment.executeCheckedTools(pending, readers, saves)
        }
        currentCoroutineContext().ensureActive()
        val remaining = executed.iterator()
        var progress = false
        val results = calls.mapIndexed { index, call ->
            val hint = skipped[index]
            if (hint != null) {
                val empty = JSONObject(emptyMap())
                return@mapIndexed ReceivedToolResult(call.id, call.tool, empty, call.tool, hint,
                    ToolResultKind.ValidationError(AIAgentError("Duplicate tool call", hint, "")), empty)
            }
            val result = remaining.next()
            val key = mutations[index]
            if (result.resultKind is ToolResultKind.Success) {
                if (key != null) {
                    when (val outcome = result.result?.let { ToolSpecs.decodeResultOrNull(call.tool, it) }) {
                        is EditTool.Result.Error -> {
                            if (outcome.confirmedFiles > 0) {
                                confirmedChanges += outcome.confirmedFiles
                                applied[key.first] = key.second
                                resetAfterChange()
                                progress = true
                            }
                            val issue = EditTool.issue(outcome.error)
                            if (issue in setOf(EditTool.Issue.REJECTED, EditTool.Issue.DENIED)) declinedChange = true
                            if (issue == EditTool.Issue.MISSING || issue == EditTool.Issue.AMBIGUOUS ||
                                issue in setOf(EditTool.Issue.NUMBERED, EditTool.Issue.STALE, EditTool.Issue.DENIED, EditTool.Issue.REJECTED)) mismatches[key] = issue
                        }
                        is WriteTool.Result.Error -> {
                            if (outcome.confirmedFiles > 0) {
                                confirmedChanges += outcome.confirmedFiles
                                resetAfterChange()
                                progress = true
                            }
                            if (writeIssue == null) staleRounds = 0
                            if (outcome.error == WriteTool.NOT_APPROVED) declinedChange = true
                            writeIssue = outcome.error
                            if (outcome.error != WriteTool.NOT_APPROVED) failedWrites.add(key)
                        }
                        is EditTool.Result.Success, is WriteTool.Result.Success -> {
                            applied[key.first] = key.second
                            if (applied.size > 512) applied.remove(applied.keys.first())
                            confirmedChanges += when (outcome) {
                                is EditTool.Result.Success -> outcome.appliedIndices.size.coerceAtLeast(1)
                                is WriteTool.Result.Success -> outcome.appliedIndices.size.coerceAtLeast(1)
                                else -> 1
                            }
                            resetAfterChange()
                            progress = true
                        }
                    }
                } else {
                    val normalized = searchKey(call)?.let { Json.encodeToString(IntelliJSearchTool.Args.serializer(), it) }
                    val fingerprint = call.tool + ":" + digest(normalized ?: call.content) + digest(result.content)
                    if (seen.add(fingerprint)) progress = true
                    if (seen.size > 256) seen.remove(seen.first())
                }
            }
            result
        }
        currentCoroutineContext().ensureActive()
        if (changesBefore == confirmedChanges) searches.record(calls, results)
        if (!repeatedMismatch || progress) repeatedEdit = null
        if (progress) clearStall() else {
            staleRounds++
            for ((index, call) in calls.withIndex()) {
                if (skipped[index] != null) continue
                when (results[index].resultKind) {
                    is ToolResultKind.ValidationError -> invalidCalls++
                    is ToolResultKind.Success -> if (call.tool == ReadTool.NAME) {
                        val read = ToolSpecs.decodeArgsOrNull(call.tool, call.content) as? ReadTool.Args
                        if (read != null) stalledReads.add(read.copy(offset = read.offset ?: 1))
                    }
                    else -> failedCalls++
                }
            }
        }
        return results
    }

    suspend fun finish(context: AIAgentContext, resultCount: Int): Message.Assistant? {
        currentCoroutineContext().ensureActive()
        resultsReceived += resultCount
        if (declinedChange) return Message.Assistant(
            "Change declined. No further actions will run in this turn. Confirmed file changes: $confirmedChanges.",
            ResponseMetaInfo.Empty
        )
        // Another batch needs both execute and send-results nodes, then a finish node.
        val maximum = context.config.maxAgentIterations
        val reason = when {
            maximum != Int.MAX_VALUE && context.stateManager.withStateLock { it.iterations } >= maximum - 4 ->
                "step budget reached"
            writeIssue != null && staleRounds >= 2 -> "write blocked"
            repeatedEdit != null && staleRounds > 0 -> "repeated edit mismatch"
            staleRounds >= 4 && maximum == Int.MAX_VALUE && invalidCalls > 0 ->
                "invalid tool arguments. Rejected before execution: $invalidCalls"
            staleRounds >= 4 && maximum == Int.MAX_VALUE && failedCalls > 0 ->
                "tool execution failed. Failed calls: $failedCalls"
            staleRounds >= 4 -> "repeated tools made no progress"
            else -> return null
        }
        val countLabel = if (invalidCalls > 0 && maximum == Int.MAX_VALUE) "Tool requests" else "Tool results"
        val stop = Message.Assistant(
            "Incomplete: $reason. $countLabel: $resultsReceived. Confirmed file changes: $confirmedChanges. " +
                (writeIssue?.let { "Write: $it " } ?: "") +
                (repeatedEdit?.let { "Edit: " + it.hint + " " } ?: "") +
                "Check existing results before continuing only unresolved items. Do not replay changes or restart discovery.",
            ResponseMetaInfo.Empty
        )
        if (maximum == Int.MAX_VALUE && staleRounds == 4 && writeIssue == null && repeatedEdit == null &&
            searches.recoverStall(stop, stalledReads.toSet(), invalidCalls)) return null
        return stop
    }
}
