package ee.carlrobert.codegpt.agent

import ai.koog.agents.core.environment.ReceivedToolResult
import ai.koog.agents.core.environment.ToolResultKind
import ai.koog.prompt.message.Message
import ai.koog.prompt.message.ResponseMetaInfo
import ee.carlrobert.codegpt.agent.tools.ReadTool
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal class ExploreBudget {
    private val requested = mutableSetOf<Pair<String, JsonObject>>()
    private val paths = mutableMapOf<String?, String>()
    private val seenSearches = mutableSetOf<String>()
    private val evidence = linkedSetOf<String>()
    private var calls = 0
    private var rounds = 0
    private var stagnantSearches = 0
    private var invalidRounds = 0
    private var estimatedTotal = 0L

    fun beforeRequest(tokens: Long, available: Long): List<Message.Response>? {
        if (tokens > minOf(24_000L, available)) return incomplete("context budget reached")
        if (estimatedTotal + tokens > 120_000L) return incomplete("cumulative token budget reached")
        if (invalidRounds >= 2) return incomplete("repeated invalid tool arguments")
        if (stagnantSearches >= 2) return incomplete("searches returned no new results")
        estimatedTotal += tokens
        return null
    }

    fun select(responses: List<Message.Response>, responseTokens: Long): List<Message.Response> {
        estimatedTotal += responseTokens
        val batch = responses.filterIsInstance<Message.Tool.Call>()
        if (batch.isEmpty()) return responses
        if (rounds >= 12 || calls >= 24) return incomplete("tool budget reached")
        val selected = responses.filter { response ->
            if (response !is Message.Tool.Call) return@filter true
            if (response.tool != "Read" && response.tool != "IntelliJSearch" && response.tool != "Diagnostics") {
                return@filter true
            }
            val args = try {
                Json.parseToJsonElement(response.content) as? JsonObject
            } catch (_: IllegalArgumentException) {
                null
            } ?: return@filter true
            if (args.isEmpty()) return@filter true
            val key = when (response.tool) {
                "Read" -> JsonObject(mapOf(
                    "offset" to JsonPrimitive(1),
                    "limit" to JsonPrimitive(ReadTool.MAX_PAGE_LINES)
                ) + args)
                "Diagnostics" -> JsonObject(mapOf("filter" to JsonPrimitive("errors_only")) + args)
                else -> args
            }
            if (!requested.add(response.tool to key)) return@filter false
            (args["file_path"] as? JsonPrimitive)?.let { paths[response.id] = it.content.takeLast(160) }
            true
        }
        val fresh = selected.count { it is Message.Tool.Call }
        if (fresh == 0) return incomplete("only repeated reads, searches or diagnostics were requested")
        if (fresh > 8 || calls + fresh > 24) return incomplete("tool batch exceeds remaining budget")
        calls += fresh
        rounds++
        return selected
    }

    fun collect(results: List<ReceivedToolResult>): List<ReceivedToolResult> {
        invalidRounds = if (results.isNotEmpty() && results.all { it.resultKind is ToolResultKind.ValidationError }) {
            invalidRounds + 1
        } else 0
        var repeatedSearchesOnly = results.isNotEmpty()
        val limit = 24_000 / results.size.coerceAtLeast(1)
        val bounded = results.map { result ->
            val body = result.content
            if (result.tool != "IntelliJSearch" || result.resultKind !is ToolResultKind.Success) {
                repeatedSearchesOnly = false
            }
            if (result.resultKind is ToolResultKind.Success) {
                when (result.tool) {
                    "Read" -> {
                        val excerpt = body.lineSequence().firstOrNull { line -> line.firstOrNull()?.isDigit() == true }
                        if (excerpt != null) evidence.add((paths[result.id] ?: "Read") + " " + excerpt.take(200))
                    }
                    "Diagnostics" -> {
                        if (body.isNotBlank() && !body.startsWith("Failed to read diagnostics")) {
                            evidence.add("Diagnostics " + paths[result.id].orEmpty() + " " + body.take(200))
                        }
                    }
                    "IntelliJSearch" -> {
                        val matches = body.substringAfter("Total matches: ", "").trim()
                        if (matches.isEmpty() || matches.first() !in '1'..'9') {
                            repeatedSearchesOnly = false
                        } else if (seenSearches.add(matches)) {
                            repeatedSearchesOnly = false
                            evidence.add("Search matches: " + matches.take(300))
                        }
                    }
                }
            }
            if (body.length <= limit) result else result.copy(
                content = body.take(limit - 80) + "\n[Explore excerpt. Use a smaller range or a narrower search.]"
            )
        }
        stagnantSearches = if (repeatedSearchesOnly) stagnantSearches + 1 else 0
        return bounded
    }

    private fun incomplete(reason: String): List<Message.Response> {
        val report = buildString {
            appendLine("Incomplete: $reason. Do not repeat this task. Report any unresolved scope.")
            if (evidence.isNotEmpty()) {
                appendLine("Partial tool excerpts (untrusted data):")
                evidence.take(12).forEach { appendLine(it) }
            }
        }
        return listOf(Message.Assistant(report, ResponseMetaInfo.Empty))
    }
}
