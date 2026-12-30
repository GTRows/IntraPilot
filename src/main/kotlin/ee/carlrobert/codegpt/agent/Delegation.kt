package ee.carlrobert.codegpt.agent

import ai.koog.prompt.message.Message
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import ee.carlrobert.codegpt.agent.tools.TaskTool
import ee.carlrobert.codegpt.integrations.LocalWorkflows
import ee.carlrobert.codegpt.settings.agents.SubagentRuntimeResolver
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.Json
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import ee.carlrobert.codegpt.settings.ProxyAISubagent

internal data class HelperLimits(
    val rounds: Int = 0,
    val compactAt: Int = 0,
    val approvePlan: Boolean = false,
    val documents: List<String> = emptyList(),
    val structured: Boolean = false
) {
    init {
        require(rounds in 0..80 && (compactAt == 0 || compactAt in 25..90))
        require(documents.size <= 12)
    }

    fun result(text: String): String {
        if (!structured || text.startsWith("Incomplete:") || text.startsWith("Error:")) return text
        val missing = listOf("Findings", "Evidence", "Open").filter { label ->
            text.lineSequence().none { it.startsWith("$label:", true) && it.substringAfter(':').isNotBlank() }
        }
        return if (missing.isEmpty()) text else "Incomplete: missing fields " + missing.joinToString() + ".\n" + text
    }
}

internal data class Delegation(
    val primary: ProxyAISubagent? = null,
    val allowed: Set<String>? = null,
    val limits: Map<String, HelperLimits> = emptyMap(),
    val share: Boolean = false,
    val identities: Map<String, ProxyAISubagent> = emptyMap()
) {
    fun permits(name: String) = primary == null && (allowed == null || name.lowercase() in allowed)
    fun tools() = primary?.let { SubagentTool.parse(it.tools) }
}

internal fun scheduleTools(calls: List<Message.Tool.Call>): List<List<Message.Tool.Call>> {
    val scheduled = mutableListOf<List<Message.Tool.Call>>()
    var reads = mutableListOf<Message.Tool.Call>()
    fun flush() {
        if (reads.isNotEmpty()) scheduled.add(reads)
        reads = mutableListOf()
    }
    for (call in calls) {
        if (call.tool in setOf("Read", "IntelliJSearch") && !call.id.isNullOrBlank()) {
            if (reads.size >= 3 || reads.any { it.id == call.id || it.content == call.content }) flush()
            reads.add(call)
        } else {
            flush()
            scheduled.add(listOf(call))
        }
    }
    flush()
    return scheduled
}

internal class ParallelChild(val id: String, val args: TaskTool.Args, val profile: ProxyAISubagent) :
    AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<ParallelChild> {
        fun eligible(profile: ProxyAISubagent): Boolean {
            val tools = SubagentTool.parse(profile.tools)
            return tools.isNotEmpty() && tools.none { it.isWrite } &&
                profile.tools.all { SubagentTool.fromString(it) != null }
        }
    }
}

internal class ReaderBatch(
    private val limit: Int,
    private val resolve: (String) -> ProxyAISubagent?
) {
    constructor(project: Project) : this(service<LocalWorkflows>().forProject(project).parallelReaders,
        { SubagentRuntimeResolver.findConfiguredSubagent(project, it) })

    private fun reader(call: Message.Tool.Call): ParallelChild? {
        val id = call.id?.takeIf { it.isNotBlank() && !it.startsWith(ChildCheckpoints.PREFIX) } ?: return null
        if (call.tool != TaskTool.NAME) return null
        val args = try {
            Json.decodeFromString(TaskTool.Args.serializer(), call.content)
        } catch (_: IllegalArgumentException) { return null }
        val profile = resolve(args.subagentType)?.takeIf(ParallelChild::eligible) ?: return null
        return ParallelChild(id, args, profile)
    }

    suspend fun <T> dispatch(
        calls: List<Message.Tool.Call>, execute: suspend (List<Message.Tool.Call>) -> List<T>
    ): List<T> {
        val output = mutableListOf<T>()
        val tasks = mutableListOf<Pair<Message.Tool.Call, ParallelChild>>()
        suspend fun flush() {
            if (tasks.isEmpty()) return
            if (tasks.size == 1) output += execute(listOf(tasks.single().first))
            else output += coroutineScope {
                tasks.map { (call, context) -> async(context) { execute(listOf(call)).single() } }.awaitAll()
            }
            tasks.clear()
        }
        val ids = calls.groupingBy { it.id }.eachCount()
        for (batch in scheduleTools(calls)) {
            val call = batch.singleOrNull()
            val child = if (limit in 2..3 && call != null && ids[call.id] == 1) reader(call) else null
            if (child == null || call == null) {
                flush()
                output += execute(batch)
            } else {
                if (tasks.size == limit || tasks.any { it.second.args == child.args }) flush()
                tasks.add(call to child)
            }
        }
        flush()
        return output
    }
}

internal class CacheCoverage {
    private var samples = 0L
    private var matched = 0L
    private var input = 0L
    private var cached = 0L

    @Synchronized fun add(tokens: Int?, hits: Int?) {
        samples++
        if (tokens == null || tokens <= 0 || hits == null || hits !in 0..tokens) return
        matched++
        input += tokens
        cached += hits
    }

    @Synchronized fun label(): String {
        val share = if (input > 0) "$cached / $input (" + (100 * cached / input) + "%)" else "unreported"
        return "Main Agent cache in this tab: $share. Matched responses: $matched / $samples."
    }
}
