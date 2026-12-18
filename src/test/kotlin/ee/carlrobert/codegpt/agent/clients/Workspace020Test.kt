package ee.carlrobert.codegpt.agent.clients

import ee.carlrobert.codegpt.agent.*
import ai.koog.prompt.message.Message
import ai.koog.prompt.message.RequestMetaInfo
import ai.koog.prompt.message.ResponseMetaInfo
import ee.carlrobert.codegpt.toolwindow.agent.WorkingSets
import org.junit.Test

class Workspace020Test {
    @Test fun scheduleNeverOverlapsWritesOrReordersCalls() {
        val tools = listOf("Read", "IntelliJSearch", "Read", "Read", "Write", "Edit", "Task", "Read")
        val calls = tools.mapIndexed { i, name -> Message.Tool.Call("$i", name, "$i", ResponseMetaInfo.Empty) }
        val batches = scheduleTools(calls)
        check(batches.map { it.size } == listOf(3, 1, 1, 1, 1, 1))
        check(batches.flatten() == calls)
        check(scheduleTools(listOf(calls[0], calls[0])).size == 2)
    }

    @Test fun profileBoundsAndRequiredFieldsFailClosed() {
        val limits = HelperLimits(2, 50, structured = true)
        check(limits.result("Findings: one").startsWith("Incomplete:"))
        val complete = "Findings: none\nEvidence: synthetic\nOpen: unknown"
        check(limits.result(complete) == complete)
        check(runCatching { HelperLimits(-1) }.isFailure)
        val policy = Delegation(allowed = setOf("explore"))
        check(policy.permits("Explore") && !policy.permits("general-purpose"))
    }

    @Test fun missingCacheIsNotAZeroSample() {
        val cache = CacheCoverage()
        cache.add(10, null)
        check("unreported" in cache.label())
        cache.add(40, 30)
        cache.add(10, 11)
        check("75%" in cache.label() && "1 / 3" in cache.label())
    }

    @Test fun transcriptOmitsSelectedTurnAndRejectsStaleRanges() {
        val turns = listOf("before" to "one", "skip" to "two", "after" to "three")
        val prompts = turns.map { it.first }
        fun excerpt(before: Boolean) = ee.carlrobert.codegpt.toolwindow.agent.selectedTranscript(turns, prompts, 1, before)!!
        check("one" in excerpt(true) && "two" !in excerpt(true) && "three" !in excerpt(true))
        check("one" !in excerpt(false) && "two" !in excerpt(false) && "three" in excerpt(false))
        check(ee.carlrobert.codegpt.toolwindow.agent.selectedTranscript(turns, prompts.reversed(), 1, true) == null)
    }

    @Test fun searchProjectionKeepsNewestResultAndRespectsBoundaries() {
        val block = "Pattern: sample\nScope: project\nTotal matches: 5\n" + "project/file.ext sample\n".repeat(100)
        fun pair(id: String, scope: String = "demo", result: String = block) = listOf<Message>(
            Message.Tool.Call(id, "IntelliJSearch", """{"pattern":"sample","mode":"text","path":"$scope"}""",
                ResponseMetaInfo.Empty),
            Message.Tool.Result(id, "IntelliJSearch", result, RequestMetaInfo.Empty))
        val history = pair("a") + pair("b")
        val reduced = projectRepeatedReads(history)
        check(reduced.size == 4 && reduced.last().content == block && reduced[1].content.length < 128)
        check((reduced[1] as Message.Tool.Result).id == "a" && history[1].content == block)
        val edit = Message.Tool.Call("e", "Edit", "{}", ResponseMetaInfo.Empty)
        val user = Message.User("Next", RequestMetaInfo.Empty)
        for (other in listOf(pair("b", "another"), pair("b", result = block + "changed"),
            listOf(edit) + pair("b"), listOf(user) + pair("b"))) {
            val original = pair("a") + other
            check(projectRepeatedReads(original) === original)
        }
        val long = (0..99).flatMap { pair(it.toString()) }
        val compact = projectRepeatedReads(long)
        check(compact.count { it.content == block } == 1 && compact.size == long.size)
        println("SearchProjection before=" + long.sumOf { it.content.length } + " after=" + compact.sumOf { it.content.length })
    }

    private val page = "1\t" + "sample".repeat(64)
    private fun read(id: String, args: String = "same", result: String = page) = listOf<Message>(
        Message.Tool.Call(id, "Read", args, ResponseMetaInfo.Empty),
        Message.Tool.Result(id, "Read", result, RequestMetaInfo.Empty)
    )

    @Test fun projectionKeepsPairsAndLastPageWithoutMutatingHistory() {
        val history = read("a") + read("b") + read("c")
        val projected = projectRepeatedReads(history)
        check(projected.size == history.size)
        check(projected.filterIsInstance<Message.Tool.Result>().map { it.id } == listOf("a", "b", "c"))
        check(projected.count { it.content == page } == 1 && projected.last().content == page)
        check(history.count { it.content == page } == 3)
        check(projectRepeatedReads(history.take(2)) == history.take(2))
    }

    @Test fun distinctTargetsEditsFailuresAndChangingDocumentsStayIntact() {
        val edit = Message.Tool.Call("e", "Edit", "{}", ResponseMetaInfo.Empty)
        val error = "Error reading file " + page
        for (history in listOf(read("1") + edit + read("2"), read("1") + read("2", "other"),
            read("1") + read("2", result = page + "x"), read("1", result = error) + read("2", result = error))) {
            check(projectRepeatedReads(history) === history)
        }
    }

    @Test fun groupsAreBoundedRelativeNamesOnly() {
        check(WorkingSets.decode("""{"A":["src/App.java","src/Other.java"]}""")["A"]?.size == 2)
        check(WorkingSets.decode("""{"A":["../outside"]}""").isEmpty())
        check(WorkingSets.decode("""{"A":["./relative"]}""").isEmpty())
        check(WorkingSets.decode(" ".repeat(65537)).isEmpty())
    }

    @Test fun equivalentReadsShareOnlyIdenticalContent() {
        val history = read("a", """{"file_path":"A.kt","limit":10}""") +
            read("b", """{"limit":10,"offset":1,"file_path":"A.kt"}""") +
            read("c", """{"limit":1,"column":2001,"file_path":"A.kt"}""")
        check(projectRepeatedReads(history).count { it.content == page } == 2)
        check(history.count { it.content == page } == 3)
    }

}
