package ee.carlrobert.codegpt.agent.history

import ai.koog.prompt.message.Message
import ai.koog.prompt.message.RequestMetaInfo
import ai.koog.prompt.message.ResponseMetaInfo
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class AgentContextCompactionTest {
    @Test
    fun automaticPlanCanSummarizeEarlierToolsInTheFirstUserTurn() {
        val task = user("Keep the active task and its constraints verbatim.")
        assertNull(AgentContextCompaction.plan(listOf(task), 2_000, forContinuation = true))

        val oldCall = Message.Tool.Call("earlier-read", "Read", "{}", ResponseMetaInfo.Empty)
        val oldResult = Message.Tool.Result("earlier-read", "Read", "Earlier evidence. ".repeat(30), RequestMetaInfo.Empty)
        val plan = checkNotNull(AgentContextCompaction.plan(listOf(task, oldCall, oldResult), 2_000, forContinuation = true))
        val source = plan.createSummaryPrompt().messages.last().content
        assertTrue(source.contains("Earlier evidence."))
        assertFalse(source.contains(task.content))

        val compacted = checkNotNull(plan.withSummary("Earlier evidence was inspected."))
        assertTrue(isCompactedContextSummary(compacted.first()))
        assertEquals(task, compacted.last())
        assertTrue(compacted.none { it is Message.Tool })
    }

    @Test
    fun compactKeepsTheOriginalInstructionsAndTwoRecentTurnsWithPairedTools() {
        val system = Message.System("Use the approved internal model.", RequestMetaInfo.Empty)
        val instructions = Message.User("Read the project constraints.", RequestMetaInfo.Empty.copy(
            metadata = JsonObject(mapOf("cacheable" to JsonPrimitive(true)))
        ))
        val recent = listOf(
            user("Inspect the current file"),
            Message.Tool.Call("read-1", "Read", "{}", ResponseMetaInfo.Empty),
            Message.Tool.Result("read-1", "Read", "File content", RequestMetaInfo.Empty),
            assistant("The file was checked."),
            user("Check the recent result again"),
            assistant("Completed the recent check.")
        )
        val older = repeat("Earlier fixture content. ", 30)
        val full = listOf(system, instructions, user(older), assistant("Earlier reply.")) + recent
        val plan = checkNotNull(AgentContextCompaction.plan(full, 500))
        val prompt = plan.createSummaryPrompt().messages
        assertTrue(prompt.last().content.contains("Earlier fixture content."))
        assertTrue(prompt.last().content.length <= 500)
        assertFalse(prompt.last().content.contains("Inspect the current file"))
        assertFalse(prompt.last().content.contains(instructions.content))
        val compacted = checkNotNull(plan.withSummary("Earlier investigation confirmed the expected case."))
        assertEquals(listOf(system, instructions), compacted.take(2))
        assertEquals(recent, compacted.drop(3))
        assertTrue(compacted[2].content.contains("confirmed the expected case"))
        assertTrue(shouldHideInAgentToolWindow(compacted[2] as Message.User))
        assertTrue(AgentMessageHistorySanitizer.isSafeForNewUserTurn(compacted))
        assertEquals(10, full.size)
    }

    @Test
    fun compactRejectsInsufficientHistoryAndNonShrinkingOrEmptySummary() {
        assertNull(AgentContextCompaction.plan(listOf(user("Only one turn"), assistant("Reply")), 2_000))
        val full = listOf(user(repeat("Earlier fixture. ", 20)), assistant("First response"), user("Keep this"), assistant("Latest"))
        val plan = checkNotNull(AgentContextCompaction.plan(full, 2_000))
        assertNull(plan.withSummary(" "))
        assertNull(plan.withSummary("Large result ".repeat(220)))
        assertNotNull(plan.withSummary("Previous work was recorded."))
    }

    @Test
    fun compactOmitsIncompleteToolCallsAndDoesNotDuplicateAnEarlierSummary() {
        val older = user(repeat("Earlier fixture details. ", 20))
        val previousSummary = checkNotNull(AgentContextCompaction.plan(
            listOf(older, user("Current turn"), assistant("Current result")), 2_000
        )?.withSummary("Earlier finding.")).first()
        val full = listOf(previousSummary, user(repeat("More earlier findings. ", 30)), assistant("More results."),
            user("Keep this recent turn"),
            Message.Tool.Call("pending", "Read", "{}", ResponseMetaInfo.Empty))
        val plan = checkNotNull(AgentContextCompaction.plan(full, 2_000))
        assertTrue(plan.createSummaryPrompt().messages.last().content.contains("Earlier finding."))
        val compacted = checkNotNull(plan.withSummary("Earlier findings combined."))
        assertEquals(2, compacted.size)
        assertEquals("Keep this recent turn", compacted.last().content)
        assertTrue(compacted.none { it is Message.Tool.Call })
    }

    @Test
    fun reopeningReconstructsVisibleTurnsAcrossMultipleCompactions() {
        val first = user(repeat("Older details. ", 50))
        val second = user(repeat("Second details. ", 50))
        val third = user("Third turn")
        val fourth = user("Fourth turn")
        val firstReply = assistant("First reply")
        val secondReply = assistant("Second reply")
        val thirdReply = assistant("Third reply")
        val fourthReply = assistant("Fourth reply")
        val initial = listOf(first, firstReply, second, secondReply, third, thirdReply)
        val compacted = checkNotNull(AgentContextCompaction.plan(initial, 2_000)?.withSummary("First summary."))
        val afterFourthTurn = compacted + listOf(fourth, fourthReply)
        val secondCompact = checkNotNull(AgentContextCompaction.plan(afterFourthTurn, 2_000)?.withSummary("Combined summary."))
        assertEquals(initial + listOf(fourth, fourthReply),
            AgentContextCompaction.recoverDisplayHistory(secondCompact, listOf(initial, compacted, afterFourthTurn)))
        assertEquals(secondCompact,
            AgentContextCompaction.recoverDisplayHistory(secondCompact, listOf(listOf(user("Unrelated turn")))))
        assertTrue(secondCompact.any(::isCompactedContextSummary))
    }

    @Test
    fun pinnedUserContextSurvivesBothCompactionModesWithoutEnteringTheSummary() {
        val pin = pinnedAgentContextMessage("Only change the selected method.").let(::checkNotNull)
        val history = listOf(user("Old turn. ".repeat(50)), assistant("Old reply."),
            user("Second turn"), assistant("Second reply"), pin, user("Current task"))
        assertTrue(shouldHideInAgentToolWindow(pin))
        for (forContinuation in listOf(false, true)) {
            val plan = checkNotNull(AgentContextCompaction.plan(history, 2_000, forContinuation))
            assertFalse(plan.createSummaryPrompt().messages.last().content.contains(pin.content))
            val compacted = checkNotNull(plan.withSummary("Prior work."))
            assertEquals(listOf(pin), compacted.filter(::isPinnedAgentContext))
        }
    }

    @Test
    fun compactRespectsRetainedTokenBudgetWithoutSplittingToolExchanges() {
        val old = user("history ".repeat(100))
        val exchange = listOf(user("inspect"),
            Message.Tool.Call("c", "Read", "{}", ResponseMetaInfo.Empty),
            Message.Tool.Result("c", "Read", "evidence".repeat(40), RequestMetaInfo.Empty),
            assistant("done"))
        val recent = user("latest")
        val history = listOf(old) + exchange + recent
        for (continuation in listOf(true, false)) {
            fun compact(limit: Long) = AgentContextCompaction.plan(history, 2000, continuation, 4, limit) { it.length }
            val plan = requireNotNull(compact(64))
            val kept = requireNotNull(plan.withSummary("Checked earlier results."))
            assertEquals(recent, kept.last())
            assertTrue(kept.none { it is Message.Tool })
            assertTrue(plan.createSummaryPrompt().messages.last().content.contains("evidence"))
            val large = requireNotNull(compact(700)?.withSummary("First task."))
            assertEquals(exchange + recent, large.drop(1))
            assertNull(compact(5))
        }
        val longReply = history + assistant("many ".repeat(150))
        val finalPlan = requireNotNull(AgentContextCompaction.plan(longReply, 2000, false, 4, 64) { it.length })
        assertTrue(finalPlan.createSummaryPrompt().messages.last().content.contains("many "))
        assertEquals(recent, requireNotNull(finalPlan.withSummary("Previous work.")).last())
        assertEquals(1000L, AgentContextCompaction.retainedBudget(3000))
        assertEquals(16000L, AgentContextCompaction.retainedBudget(128000))
    }

    private fun user(text: String) = Message.User(text, RequestMetaInfo.Empty)
    private fun assistant(text: String) = Message.Assistant(text, ResponseMetaInfo.Empty)
    private fun repeat(text: String, count: Int) = text.repeat(count)

    @Test fun longTranscriptKeepsBothEndsWithBoundedSummary() {
        val final = user("continue")
        val history = listOf(user("original")) + List(2000) { assistant("x".repeat(3990) + "end$it") } + final
        val start = System.nanoTime()
        repeat(20) {
            val plan = checkNotNull(AgentContextCompaction.plan(history, 256, forContinuation = true))
            val source = plan.createSummaryPrompt().messages.last().content
            assertTrue(source.startsWith("User: original") && source.endsWith("end1999") && source.length <= 256)
            assertEquals(final, plan.withSummary("summary")!!.last())
        }
        println("Compaction 2000x4000 chars x20 ms=" + (System.nanoTime() - start) / 1_000_000)
    }

}
