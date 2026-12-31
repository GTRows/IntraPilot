package ee.carlrobert.codegpt.agent.learning

import ai.koog.agents.core.environment.ReceivedToolResult
import ai.koog.agents.core.environment.ToolResultKind
import ai.koog.prompt.message.Message
import ee.carlrobert.codegpt.agent.AgentRunMode
import ee.carlrobert.codegpt.agent.MessageWithContext
import ee.carlrobert.codegpt.agent.ToolSpecs
import ee.carlrobert.codegpt.agent.tools.EditTool
import ee.carlrobert.codegpt.agent.tools.IntelliJSearchTool
import ee.carlrobert.codegpt.agent.tools.ReadTool
import ee.carlrobert.codegpt.agent.tools.WriteTool
import ee.carlrobert.codegpt.toolwindow.agent.AgentSession
import java.util.UUID
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

internal data class SourceRevision(
    val relative: String, val root: String, val stamp: String
)

internal data class LessonCandidate(
    val id: UUID, val messageId: UUID, val sources: List<String>, val changed: String?, val reads: List<String>,
    val completeReads: Map<String, String> = emptyMap()
)

internal enum class TerminalOutcome { ANSWER, EXIT, INCOMPLETE }

internal class TurnEvidence(
    val sessionId: String,
    val messageId: UUID,
    val epoch: Long,
    private val current: () -> Boolean,
    private val changes: () -> Long = { 0L },
    private val semantic: Boolean = false,
    private val evidence: Boolean = false,
    private val resolve: (String) -> SourceRevision?
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<TurnEvidence> {
        fun eligible(session: AgentSession, message: MessageWithContext) =
            session.mode == AgentRunMode.BUILD && !session.conversation.isTemporary && !session.scheduled &&
                session.delegation.primary == null && message.uiVisible && !message.readOnly &&
                !message.steer && !message.held && message.resumeChild == null && message.delegateTo == null
    }

    private enum class Origin { READ, SAVE, SEARCH_LEAD }

    private data class Receipt(
        val revision: SourceRevision, val origin: Origin, val first: Int?, val last: Int?, val complete: Boolean,
        val digest: String?
    )

    val generation: UUID = UUID.randomUUID()
    private val calls = mutableSetOf<UUID>()
    private val receipts = linkedSetOf<Receipt>()
    private var outcome: TerminalOutcome? = null
    private var sealed = false


    // Independent of manual lesson eligibility. Only typed Read results can supply a receipt.
    private var sourceOutcome: TerminalOutcome? = null
    private val sources = linkedMapOf<SourceRevision, String>()
    private val seenReads = mutableSetOf<String>()
    private var sourcesTaken = false

    private fun observeSources(batch: List<Message.Tool.Call>, results: List<ReceivedToolResult>) {
        if (!evidence || sourceOutcome != null || !current() || sourcesTaken) return
        if (batch.size != results.size || batch.size > 32 || results.distinctBy { it.id }.size != results.size ||
            batch.distinctBy { it.id }.size != batch.size) {
            sourceOutcome = TerminalOutcome.INCOMPLETE
            return
        }
        for (call in batch) {
            if (call.tool != ReadTool.NAME || seenReads.size == 64) continue
            val id = call.id?.takeIf { it.length in 1..256 } ?: continue
            if (!seenReads.add(id)) {
                sourceOutcome = TerminalOutcome.INCOMPLETE
                return
            }
            val result = results.singleOrNull { it.id == id && it.tool == call.tool } ?: continue
            if (result.resultKind !is ToolResultKind.Success) continue
            val page = result.result?.let { ToolSpecs.decodeResultOrNull(result.tool, it) } as? ReadTool.Result.Success ?: continue
            if (!page.filePath.endsWith(".java")) continue
            val digest = JavaEvidence.pageDigest(page) ?: continue
            val path = resolve(page.filePath) ?: continue
            if (sources.size < 6 || path in sources) sources[path] = digest
        }
    }

    fun takeSources(): Map<SourceRevision, String> {
        if (sourcesTaken || sourceOutcome !in setOf(TerminalOutcome.ANSWER, TerminalOutcome.EXIT) || !current()) return emptyMap()
        sourcesTaken = true
        return sources.toMap()
    }

    fun active() = !sealed && outcome == null && current()

    fun finish(result: TerminalOutcome) {
        sourceOutcome = if (sourceOutcome == null && current()) result else TerminalOutcome.INCOMPLETE
        outcome = if (active()) result else TerminalOutcome.INCOMPLETE
    }

    private var rejection: String? = null

    fun status() = "Outcome=$outcome, current=${current()}, sealed=$sealed, calls=${calls.size}, " +
        "complete=${receipts.count { it.complete }}, rejected=$rejection"

    fun reject(reason: String = "interrupted") {
        if (reason == "interrupted") sourceOutcome = TerminalOutcome.INCOMPLETE
        if (rejection == null) rejection = reason
        outcome = TerminalOutcome.INCOMPLETE
        receipts.clear()
    }

    fun sourceGeneration() = changes()

    fun observe(batch: List<Message.Tool.Call>, results: List<ReceivedToolResult>, before: Long = changes()) {
        val after = changes()
        if (before == after) observeSources(batch, results)
        if (before != after && batch.any { it.tool == ReadTool.NAME || it.tool == IntelliJSearchTool.NAME })
            return reject("source changed")
        if (!active() || batch.size != results.size || batch.isEmpty() || calls.size + batch.size > 32) return reject("inactive or invalid batch")
        val paired = results.associateBy { it.id }
        if (paired.size != results.size) return reject("duplicate results")
        for (call in batch) {
            val id = call.id?.takeIf { it.isNotBlank() && it.length <= 256 } ?: return reject("invalid call ID")
            val result = paired[id] ?: return reject("missing result")
            if (result.tool != call.tool || result.resultKind !is ToolResultKind.Success ||
                !calls.add(UUID.nameUUIDFromBytes(id.toByteArray()))) return reject("unpaired or failed tool")
            val value = result.result?.let { ToolSpecs.decodeResultOrNull(result.tool, it) } ?: return reject("untyped result")
            when (value) {
                is ReadTool.Result.Success -> {
                    if (value.unsaved || value.lineCount == 0) continue
                    val start = value.startLine ?: 1
                    record(value.filePath, Origin.READ, start, start + value.lineCount - 1,
                        !value.clipped && !value.truncated, if (semantic) JavaEvidence.pageDigest(value) else null)
                }
                is EditTool.Result.Success -> {
                    if (value.appliedIndices.isNotEmpty() || value.replacementsMade <= 0) return reject()
                    val line = value.editLocations.firstOrNull()?.line
                    record(value.filePath, Origin.SAVE, line, line, true)
                }
                is WriteTool.Result.Success -> {
                    if (value.appliedIndices.isNotEmpty() || value.bytesWritten <= 0) return reject()
                    record(value.filePath, Origin.SAVE, null, null, true)
                }
                is IntelliJSearchTool.Result -> {
                    if (value.status != IntelliJSearchTool.Status.COMPLETE || value.denied() || value.timedOut() ||
                        IntelliJSearchTool.Limit.REWRITTEN in value.limits) return reject()
                    if (value.evidence != IntelliJSearchTool.Evidence.RESOLVED || value.displayClipped ||
                        value.resolution != IntelliJSearchTool.Coverage.COMPLETE) continue
                    val args = ToolSpecs.decodeArgsOrNull(call.tool, call.content) as? IntelliJSearchTool.Args
                        ?: return reject()
                    if (args.mode.lowercase() !in setOf("usages", "callers", "impact")) continue
                    for (hit in value.matches.take(4)) {
                        val line = hit.line ?: continue
                        record(hit.file, Origin.SEARCH_LEAD, line, line, true)
                    }
                }
                // A denied action, opaque success or delegated run cannot prove clean completion.
                else -> return reject("unsupported or unsuccessful result")
            }
            if (receipts.size > 16 || !active() || changes() != after) return reject("batch invalidated")
        }
    }

    private fun record(path: String, origin: Origin, first: Int?, last: Int?, complete: Boolean, digest: String? = null) {
        val source = resolve(path) ?: return reject("unavailable revision")
        if (origin == Origin.SAVE) receipts.removeAll { it.revision.relative == source.relative }
        receipts += Receipt(source, origin, first, last, complete, digest)
    }

    fun seal(): LessonCandidate? {
        if (sealed || outcome !in setOf(TerminalOutcome.ANSWER, TerminalOutcome.EXIT) || !current()) return null
        sealed = true
        val eligible = receipts.filter { it.complete }
        val changed = eligible.filter { it.origin == Origin.SAVE }.map { it.revision.relative }.distinct()
        val reads = eligible.filter { it.origin == Origin.READ }.map { it.revision.relative }.distinct()
        if (changed.size > 1 || reads.isEmpty()) return null
        val paths = (reads + changed).distinct()
        if (paths.size > 6 || !fresh()) {
            rejection = "stale or excessive sources"
            return null
        }
        val whole = eligible.mapNotNull { receipt ->
            receipt.digest?.let { receipt.revision.relative to it }
        }.toMap()
        return LessonCandidate(generation, messageId, paths, changed.singleOrNull(), reads, whole)
    }

    fun fresh() = sealed && outcome != TerminalOutcome.INCOMPLETE && current() &&
        receipts.map { it.revision }.distinct().all { resolve(it.relative) == it } && current()
}
