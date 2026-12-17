// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.agent.strategy

import ai.koog.agents.core.agent.session.AIAgentLLMWriteSession
import ai.koog.agents.core.dsl.extension.HistoryCompressionStrategy
import ai.koog.prompt.dsl.Prompt
import ai.koog.prompt.executor.model.PromptExecutor
import ai.koog.prompt.message.Message
import ai.koog.prompt.tokenizer.PromptTokenizer
import ee.carlrobert.codegpt.agent.history.AgentContextCompaction
import kotlinx.coroutines.withTimeoutOrNull

fun buildHistoryTooBigPredicate(maxPromptTokens: Long): (Prompt, PromptTokenizer) -> Boolean =
    { prompt, tokenizer ->
        val reportedUsage = prompt.latestTokenUsage
        val estimatedFromReported = if (reportedUsage > 0) {
            // The reported total ends at the last response and excludes newly appended tool results.
            val unsentTokens = prompt.messages.asReversed().asSequence()
                .takeWhile { it !is Message.Response }
                .sumOf { tokenizer.tokenCountFor(it).toLong() }
            reportedUsage.toLong() + unsentTokens
        } else {
            0L
        }
        estimatedFromReported >= maxPromptTokens || tokenizer.tokenCountFor(prompt).toLong() >= maxPromptTokens
    }

internal fun codeAgentCompression(
    executor: PromptExecutor,
    keepRecent: () -> Int = { 1 },
    onCompacted: () -> Unit = {}
): HistoryCompressionStrategy =
    object : HistoryCompressionStrategy() {
        override suspend fun compress(llmSession: AIAgentLLMWriteSession, memoryMessages: List<Message>) {
            val model = llmSession.model
            val available = (model.contextLength ?: 128_000L) - (model.maxOutputTokens ?: 0L)
            val inputChars = (available - 512L).coerceIn(0L, 24_000L).toInt()
            val history = llmSession.prompt.messages
            val plan = AgentContextCompaction.plan(history, inputChars, forContinuation = true,
                keepRecent = keepRecent(), retainedTokenLimit = AgentContextCompaction.retainedBudget(available))
                ?: return
            val summary = withTimeoutOrNull(45_000) {
                executor.execute(plan.createSummaryPrompt(), model, emptyList())
                    .filterIsInstance<Message.Assistant>().joinToString("\n") { it.content }
            } ?: return
            val compacted = plan.withSummary(summary) ?: return
            val missingMemory = memoryMessages.filterIsInstance<Message.System>().filterNot(compacted::contains)
            val instructions = compacted.takeWhile { it is Message.System }
            llmSession.rewritePrompt {
                it.copy(messages = instructions + missingMemory + compacted.drop(instructions.size))
            }
            onCompacted()
        }
    }
