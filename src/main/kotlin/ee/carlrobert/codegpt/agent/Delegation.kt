package ee.carlrobert.codegpt.agent

import ai.koog.prompt.message.Message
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
