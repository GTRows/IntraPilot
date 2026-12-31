package ee.carlrobert.codegpt.agent.learning

import ai.koog.agents.core.environment.ReceivedToolResult
import ai.koog.agents.core.environment.ToolResultKind
import ai.koog.prompt.message.Message
import ai.koog.prompt.message.ResponseMetaInfo
import ai.koog.prompt.streaming.StreamFrame
import ee.carlrobert.codegpt.agent.strategy.cleanResponse
import ai.koog.serialization.JSONObject
import ai.koog.serialization.typeToken
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import ee.carlrobert.codegpt.agent.AgentRunMode
import ee.carlrobert.codegpt.agent.MessageWithContext
import ee.carlrobert.codegpt.agent.koogJsonSerializer
import ee.carlrobert.codegpt.agent.tools.EditTool
import ee.carlrobert.codegpt.agent.tools.IntelliJSearchTool
import ee.carlrobert.codegpt.agent.tools.ReadTool
import ee.carlrobert.codegpt.conversations.Conversation
import ee.carlrobert.codegpt.toolwindow.agent.AgentSession
import java.util.UUID

class TurnEvidenceTest : BasePlatformTestCase() {
    private val messageId = UUID.randomUUID()
    private val revision = SourceRevision("src/Example.java", "src", "original")
    private val read = ReadTool.Result.Success(revision.relative, "private body", 3, false, "java")

    private fun turn(current: () -> Boolean = { true }, source: (String) -> SourceRevision? = { revision }) =
        TurnEvidence("main", messageId, 7L, current, resolve = source)

    private fun call(id: String, tool: String = "Read") =
        Message.Tool.Call(id, tool, """{"pattern":"method","mode":"callers"}""", ResponseMetaInfo.Empty)

    private inline fun <reified T : Any> result(id: String, tool: String, value: T) =
        ReceivedToolResult(id, tool, JSONObject(emptyMap()), tool, "private fields",
            ToolResultKind.Success, koogJsonSerializer.encodeToJSONElement(value, typeToken<T>()))

    private fun observation(id: String, value: ReadTool.Result = read) = result(id, "Read", value)

    fun testTechnicalReceiptsAreBoundedAndSeparateFromLessons() {
        val page = read.copy(content = "1\tclass Example {}", lineCount = 1)
        fun collect(proof: ReadTool.Result.Success, enabled: Boolean = true, outcome: TerminalOutcome = TerminalOutcome.ANSWER,
                    interrupt: Boolean = false): Map<SourceRevision, String> {
            val turn = TurnEvidence("main", messageId, 7L, { true }, evidence = enabled) { revision }
            turn.observe(listOf(call("1")), listOf(observation("1", proof)))
            if (interrupt) turn.reject()
            turn.finish(outcome)
            val sources = turn.takeSources()
            assertTrue(turn.takeSources().isEmpty())
            return sources
        }
        assertEquals(JavaEvidence.sourceDigest("class Example {}"), collect(page)[revision])
        assertTrue(collect(page, enabled = false).isEmpty())
        assertTrue(collect(page, interrupt = true).isEmpty())
        assertTrue(collect(page, outcome = TerminalOutcome.INCOMPLETE).isEmpty())
        for (invalid in listOf(page.copy(unsaved = true), page.copy(truncated = true),
            page.copy(clipped = true), page.copy(startLine = 2), page.copy(endLine = 1))) {
            assertTrue(collect(invalid).isEmpty())
        }
    }

    fun testOnlyCleanProviderTerminationCanSupplyEvidence() {
        val text = Message.Assistant("reply", ResponseMetaInfo.Empty)
        val delta = StreamFrame.TextDelta("reply")
        assertFalse(cleanResponse(listOf(text), listOf(delta)))
        for (reason in listOf(null, "length", "content_filter", "unknown", "stop")) {
            assertEquals(reason == "stop", cleanResponse(listOf(text.copy(finishReason = reason))))
            assertEquals(reason == "stop", cleanResponse(listOf(text), listOf(delta, StreamFrame.End(reason))))
        }
        val stop = StreamFrame.End("stop")
        assertFalse(cleanResponse(listOf(text), listOf(delta, stop, stop)))
        assertFalse(cleanResponse(listOf(text), listOf(stop, delta)))
        assertTrue(cleanResponse(listOf(call("a")), listOf(StreamFrame.End("tool_calls"))))
    }

    fun testOnlyOrdinaryVisibleBuildTurnsCanCollect() {
        val regular = AgentSession("main", Conversation())
        val input = MessageWithContext("task")
        assertTrue(TurnEvidence.eligible(regular, input))
        val temporary = Conversation().apply { isTemporary = true }
        assertFalse(TurnEvidence.eligible(AgentSession("fork", temporary), input))
        assertFalse(TurnEvidence.eligible(AgentSession("plan", temporary, mode = AgentRunMode.PLAN), input))
        assertFalse(TurnEvidence.eligible(regular, MessageWithContext("skill", uiVisible = false)))
        assertFalse(TurnEvidence.eligible(regular, MessageWithContext("task").apply { readOnly = true }))
        assertFalse(TurnEvidence.eligible(regular, MessageWithContext("task").apply { delegateTo = "helper" }))
        assertFalse(TurnEvidence.eligible(regular, MessageWithContext("task").apply { resumeChild = UUID.randomUUID() }))
        regular.scheduled = true
        assertFalse(TurnEvidence.eligible(regular, input))
    }

    fun testRepeatedOriginProducesOneReceiptAndLateCompletionRevokesIt() {
        val evidence = turn()
        evidence.observe(listOf(call("one"), call("two")), listOf(observation("two"), observation("one")))
        evidence.finish(TerminalOutcome.ANSWER)
        val candidate = requireNotNull(evidence.seal())
        assertEquals(messageId, candidate.messageId)
        assertEquals(listOf(revision.relative), candidate.sources)
        assertFalse(candidate.toString().contains("private"))
        assertFalse(turn().generation == candidate.id)
        assertNull(evidence.seal())
        assertTrue(evidence.fresh())
        evidence.observe(listOf(call("late")), listOf(observation("late")))
        assertFalse(evidence.fresh())
    }

    fun testIncompleteFailedAmbiguousAndDirtyTurnsHaveNoReview() {
        for (value in listOf(read.copy(clipped = true), read.copy(truncated = true), read.copy(unsaved = true),
            read.copy(lineCount = 0), ReadTool.Result.Error("ignored", "denied"))) {
            val evidence = turn()
            evidence.observe(listOf(call("a")), listOf(observation("a", value)))
            evidence.finish(TerminalOutcome.ANSWER)
            assertNull(evidence.seal())
        }
        for (results in listOf(listOf(observation("a"), observation("a")),
            listOf(observation("b"), observation("other")), listOf(observation("a")))) {
            val evidence = turn()
            evidence.observe(listOf(call("a"), call("b")), results)
            evidence.finish(TerminalOutcome.ANSWER)
            assertNull(evidence.seal())
        }
        val duplicate = turn()
        repeat(2) { duplicate.observe(listOf(call("a")), listOf(observation("a"))) }
        duplicate.finish(TerminalOutcome.EXIT)
        assertNull(duplicate.seal())
        val unfinished = turn()
        unfinished.observe(listOf(call("a")), listOf(observation("a")))
        assertNull(unfinished.seal())
        unfinished.finish(TerminalOutcome.INCOMPLETE)
        assertNull(unfinished.seal())
    }

    fun testSupersessionPermissionAndSourceChangesInvalidateEvidence() {
        var active = true
        var source: SourceRevision? = revision
        fun completed() = turn({ active }) { source }.apply {
            observe(listOf(call("a")), listOf(observation("a")))
            finish(TerminalOutcome.ANSWER)
        }
        val changedInFlight = turn()
        changedInFlight.observe(listOf(call("a")), listOf(observation("a")), before = -1L)
        changedInFlight.finish(TerminalOutcome.ANSWER)
        assertNull(changedInFlight.seal())
        val superseded = completed()
        active = false
        assertNull(superseded.seal())
        active = true
        for (changed in listOf(revision.copy(stamp = "recreated"), revision.copy(stamp = "edited"),
            revision.copy(root = "other"), null)) {
            source = revision
            val evidence = completed()
            assertNotNull(evidence.seal())
            source = changed
            assertFalse(evidence.fresh())
        }
    }

    fun testConfirmedSaveAloneDoesNotEstablishAnOutcome() {
        fun changed() = turn { revision.copy(relative = it) }.apply {
            val edit = EditTool.Result.Success(revision.relative, 1, "saved")
            observe(listOf(call("edit", "Edit")), listOf(result<EditTool.Result>("edit", "Edit", edit)))
        }
        val onlySave = changed()
        onlySave.finish(TerminalOutcome.ANSWER)
        assertNull(onlySave.seal())
        val linked = changed()
        val consumer = "src/Consumer.java"
        val search = IntelliJSearchTool.Result("method", "project", 1,
            listOf(IntelliJSearchTool.SearchMatch(consumer, 8, 3, "private", null)), "private",
            resolution = IntelliJSearchTool.Coverage.COMPLETE, evidence = IntelliJSearchTool.Evidence.RESOLVED)
        linked.observe(listOf(call("search", "IntelliJSearch")), listOf(result("search", "IntelliJSearch", search)))
        linked.finish(TerminalOutcome.EXIT)
        assertNull(linked.seal())
        val verified = changed()
        verified.observe(listOf(call("source")), listOf(observation("source", read.copy(filePath = consumer))))
        verified.finish(TerminalOutcome.ANSWER)
        val candidate = requireNotNull(verified.seal())
        assertEquals(revision.relative, candidate.changed)
        assertEquals(listOf(consumer), candidate.reads)
    }
}
