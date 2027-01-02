package ee.carlrobert.codegpt.integrations

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class WikiTreeTest {
    private val mapper = IntegrationPolicy.mapper
    private val provider = IntegrationProvider.CONFLUENCE
    private val base = "https://docs.invalid/wiki"
    private val connection = IntegrationConnection(true, base)
    private val options = WikiOptions(enabled = true, tree = true, index = true, binding = "fixture")
    private val policy = """{"version":1,"integrations":[
        {"provider":"CONFLUENCE","baseUrl":"$base","scope":"DOC","addresses":["10.20.30.40"],
        "credentialVersion":"synthetic-review-grant","pageIds":["1","2"],"treeRootIds":["1"],"deniedPageIds":["9"],
        "research":["RESEARCH","TREE","INDEX"]},
        {"provider":"CONFLUENCE","baseUrl":"$base","scope":"OPS","addresses":["10.20.30.40"],
        "credentialVersion":"synthetic-review-grant","pageIds":["8"],"treeRootIds":["8"],
        "research":["RESEARCH","TREE","INDEX"]}]}"""
    private fun grants(raw: String = policy, key: String = "") =
        IntegrationPolicy.wiki(connection.copy(scope = key),raw.toByteArray())

    private fun link(id: String) = IntegrationLink(provider, "$base/pages/viewpage.action?pageId=$id")
    private var index = WikiIndex()
    private val children = mutableMapOf("1" to listOf("2"), "2" to listOf("3"), "8" to listOf("7"))
    private val parents = mutableMapOf("2" to listOf("1"), "3" to listOf("1","2"), "7" to listOf("8"))
    private val text = mutableMapOf<String,String>()
    private val versions = mutableMapOf<String,Int>()
    private val attempts = mutableListOf<String>()
    private val starts = mutableListOf<Int>()
    private var restricted = ""
    private var moved = ""
    private var cancelled = ""
    private var truncated = ""
    private var malformed = false

    private fun node(id: String, body: Boolean = false): Map<String,Any> = mapOf(
        "id" to id, "type" to "page", "status" to "current", "title" to "Page $id",
        "version" to mapOf("number" to (versions[id] ?: 1)),
        "space" to mapOf("key" to if (id in listOf("7","8")) "OPS" else "DOC"),
        "ancestors" to (if (body && moved == id) listOf("99") else parents[id].orEmpty()).map { mapOf("id" to it) }
    )

    private fun engine(o: WikiOptions = options, grants: List<ApprovedIntegration> = grants()) =
        WikiTree(grants,o,index) { approval, req, route ->
            assertEquals("docs.invalid", req.uri.host)
            assertEquals("application/json", req.accept)
            val relative = req.uri.path.substringAfter("/rest/api/content/")
            if (relative == "search") {
                assertNull(route)
                assertTrue(req.uri.query.contains("space = \"DOC\""))
                mapper.writeValueAsBytes(mapOf("results" to listOf(node("1"))))
            } else {
                requireNotNull(route)
                assertTrue(route.permits(approval,relative,req.uri.rawQuery))
                assertFalse(route.permits(approval,"99",req.uri.rawQuery))
                assertFalse(route.permits(approval,route.id + "/child/attachment",req.uri.rawQuery))
                assertFalse(route.permits(approval.copy(scope = "OTHER"),relative,req.uri.rawQuery))
                val id = route.id
                if (relative == id) {
                    attempts.add(id)
                    if (id == restricted) throw IntegrationIssue("httpError",403)
                    if (id == cancelled) throw CancellationException()
                    val storage = mapOf("value" to (text[id] ?: "Value $id"), "truncated" to (id == truncated))
                    mapper.writeValueAsBytes(node(id,true) + mapOf("body" to mapOf("storage" to storage)))
                } else {
                    val start = req.uri.query.substringAfter("start=").substringBefore("&").toInt()
                    starts.add(start)
                    val all = children[id].orEmpty()
                    val batch = all.drop(start).take(25)
                    mapper.writeValueAsBytes(mapOf("start" to if (malformed) -1 else start,
                        "results" to batch.map { node(it) }, "size" to batch.size,
                        "_links" to if (all.size > start + batch.size) mapOf("next" to "https://other.invalid/")
                            else emptyMap<String,String>()))
                }
            }
        }

    internal suspend fun manyRoots(links: List<IntegrationLink>, count: Int, width: Int, persistent: Boolean, delivery: WikiDelivery = WikiDelivery(), failNote: Boolean = false): String {
        delivery.bind {}
        val roots = (100 until 100 + count).map(Int::toString)
        roots.forEach { id ->
            children[id] = (1..width).map { id + "0" + it }.onEach { parents[it] = listOf(id) }
        }
        val seen = mutableListOf<String>()
        val local = listOf(IntegrationPolicy.research(connection, "opaque").single())
        val result = WikiBatch.scan(links, index, base, 4096,
            { engine(options.copy(index = persistent), local) }, {}, {}, {}, delivery) { _, evidence ->
                if (failNote && evidence.contains("Value 10601\n")) throw SectionProblem(NoteIssue.TIMEOUT)
                seen.add(evidence)
                "CITATION " + seen.size
            }
        val prefix = result.substringAfter("requestId=").substringBefore(":N")
        for (n in listOf(1, count * (width + 1) / 2, count * (width + 1))) {
            assertTrue(delivery.select("$prefix:$n"))
            assertTrue(requireNotNull(delivery.take()).contains("Value " + attempts[n - 1]))
        }
        delivery.offerOverview()
        assertFalse(delivery.select("$prefix:0"))
        if (failNote) {
            assertTrue(result.contains("PARTIAL") && result.contains("TIMEOUT") && result.contains("Root 18/18"))
            assertEquals(listOf(link("106")), WikiBatch.resume(base,index))
            return result
        }
        val body = seen.joinToString("")
        val all = roots.flatMap { listOf(it) + children.getValue(it) }
        assertEquals(count * (width + 1), all.size)
        assertEquals(all, Regex("""Value (\d+)""").findAll(body).map { it.groupValues[1] }.toList())
        assertTrue(seen.size > 1 && !result.contains("CITATION"))
        assertTrue(index.pendingRoots.isEmpty() && index.walks.isEmpty())
        assertTrue(result.contains("Root $count/$count") && result.contains("unique=" + (width + 1)))
        return result
    }

    @Test fun automaticBatchesKeepLongIndependentNotesAndDrainTransientGaps() = runBlocking {
        val roots = (100..115).map(Int::toString)
        children["100"] = (10000..10595).map(Int::toString).onEach {
            parents[it] = listOf("100")
            text[it] = "Value $it " + "a".repeat(6650)
        }
        val local = listOf(IntegrationPolicy.research(connection, "opaque").single())
        val delivery = WikiDelivery().apply { bind {}; budget(3000) }
        val events = mutableListOf<String>()
        var requests = 0
        var transient = 0
        val expected = mutableListOf<String>()
        val result = WikiBatch.scan(roots.map(::link), index, base, 4096,
            { engine(options, local) }, {}, {}, { events.add(it) }, delivery) { location, input ->
            assertFalse(location.contains("UNIQUE_"))
            requests++
            if ("Value 10299 " in input && ++transient <= 2) throw SectionProblem(NoteIssue.TRANSIENT)
            val answer = "UNIQUE_$requests " + "b".repeat(2989) + "\uD834\uDD1E" +
                "c".repeat(1700) + " END_$requests"
            expected.add(answer)
            answer
        }
        assertTrue(result.take(1200), result.startsWith("Traversal complete."))
        assertTrue(result.contains("missingNotes=0") && result.contains("Root 16/16"))
        assertFalse(result.contains("UNIQUE_") || result.contains("TOO_LONG"))
        assertTrue(index.pendingRoots.isEmpty() && index.walks.isEmpty())
        assertTrue("requests=$requests transient=$transient", requests > 1024 && transient == 3)
        assertTrue(events.any { "Automatically continuing analysis batch" in it })
        assertTrue(events.any { "Automatic continuation of an open note range" in it })
        assertTrue(events.none { "UNIQUE_" in it })
        assertTrue(delivery.summary()!!.contains("attempted=612"))
        assertTrue(starts.any { it >= 575 })
        val token = result.substringAfter("requestId=").substringBefore(":N")
        val preview = delivery.take()!!
        delivery.acknowledge()
        for (n in listOf(0, expected.size / 2, expected.lastIndex)) {
            assertTrue(preview.contains(expected[n].substringBefore(" ")))
            assertTrue(delivery.select("$token:batch:${n / 7 + 1}"))
            assertTrue(delivery.take()!!.contains(expected[n].substringBefore(" ")))
            delivery.acknowledge()
            val reconstructed = (1..2).joinToString("") { part ->
                assertTrue(delivery.select("$token:note:${2 * n + part}"))
                val section = delivery.take()!!
                assertTrue(section.contains("part $part/2"))
                delivery.acknowledge()
                section.substringAfter("part $part/2\n")
            }
            assertEquals(expected[n], reconstructed)
        }
        assertTrue(delivery.summary()!!.contains("uniqueNotePartsDelivered=6/"))
        assertFalse(delivery.select("$token:gap:1"))
        assertFalse(delivery.select("$token:note:0"))
    }

    @Test fun changedOrDeniedBodyCannotBeRetriedOrRecalled() = runBlocking {
        for (deny in listOf(false, true)) {
            index = WikiIndex()
            restricted = ""
            text["1"] = "obsolete".repeat(5000)
            versions["1"] = 1
            val delivery = WikiDelivery().apply { bind {} }
            var failures = 0
            val result = WikiBatch.scan(listOf(link("1"), link("8")),index,base,4000,
                { engine() }, {}, {}, {}, delivery) { location, part ->
                if ("obsolete" in part && "inputChars=1-" in location) {
                    if (deny) restricted = "1" else {
                        versions["1"] = 2
                        text["1"] = "new revision"
                    }
                    failures++
                    throw SectionProblem(NoteIssue.TIMEOUT)
                }
                if ("obsolete" in part) "old citation" else "new citation"
            }
            assertEquals(2, failures)
            assertTrue(result.contains("Root 2/2") && result.contains("SOURCE_CHANGED"))
            assertEquals(listOf(link("1")), WikiBatch.resume(base, index))
            val token = result.substringAfter("requestId=").substringBefore(":N")
            assertTrue(delivery.select("$token:1"))
            assertTrue(delivery.take()!!.contains("Source changed or unavailable"))
            assertTrue(delivery.select("$token:note:1"))
            assertFalse(delivery.take()!!.contains("old citation"))
        }
    }

    @Test fun legacyReceiptAndNumericQueueSurviveUpgradeWithoutReplayingTheFirstRange() = runBlocking {
        text["1"] = "x".repeat(9500)
        val store = WikiLibrary().also { it.save("fixture",options) }
        fun save() = store.remember("fixture",options,store.revision("fixture"),index)
        var legacy = ""
        var seen = 0
        val path = requireNotNull(WikiBatch.savedPath(base,link("1")))
        val interrupted = runCatching {
            WikiBatch.scan(listOf(link("1")),index,base,2000,{ engine() },{},::save,{}) { location, part ->
                if (++seen == 2) throw CancellationException()
                legacy = fingerprint("$path|0|${location.substringBefore(" inputChars=").substringAfter('[')}|$part")
                "first"
            }
        }.exceptionOrNull()
        assertTrue(interrupted is CancellationException)
        index = store.index("fixture",options)
        index.walks.values.single().noteReceipts = linkedSetOf(legacy)
        save()
        index = WikiLibrary().also { it.loadState(store.state) }.index("fixture", options)
        val result = WikiBatch.scan(WikiBatch.resume(base,index),index,base,2000,
            { engine() },{},::save,{}, WikiDelivery().apply { bind {} }) { location, _ ->
            assertFalse(location.contains("inputChars=1-"))
            "next"
        }
        assertTrue(result.contains("previouslyAcknowledged=1"))
        assertTrue(index.pendingRoots.isEmpty() && index.walks.isEmpty())
    }

    @Test fun transientRecheckRestoresOnlyTheSameDigestAndStalePreviewsStayIsolated() {
        val coverage = WikiCoverage()
        val row = mapper.readTree(mapper.writeValueAsBytes(node("1")))
        coverage.before("1", "DOC", null)
        coverage.observe("1", "first", row)
        coverage.section("1", 1, 0, 100, 100, false)
        coverage.failed("1", WikiGap.TRANSIENT)
        assertFalse(coverage.current("1", "first"))
        coverage.observe("1", "first", row)
        assertTrue(coverage.current("1", "first"))
        assertTrue(coverage.report().contains("full=1"))
        coverage.failed("1", WikiGap.TRANSIENT)
        coverage.observe("1", "second", row)
        assertFalse(coverage.current("1", "first"))
        val book = WikiNoteBook()
        book.add("one", "obsolete") { false }
        book.add("two", "fresh") { true }
        val batch = book.batch(1)!!
        assertTrue(batch.startsWith("Batch 1") && batch.contains("fresh") && !batch.contains("obsolete"))
    }

    @Test fun cancellationInRecoveryDoesNotConsumeThePendingQueue() = runBlocking {
        text["1"] = "source".repeat(1200)
        val store = WikiLibrary().also { it.save("fixture",options) }
        var attempts = 0
        val failure = runCatching {
            WikiBatch.scan(listOf(link("1"),link("8")),index,base,2000, { engine() }, {},
                { store.remember("fixture",options,store.revision("fixture"),index) }, {}) { location, _ ->
                if (location.startsWith("root=1 ") && "inputChars=1-" in location) {
                    if (++attempts == 3) throw CancellationException()
                    throw SectionProblem(NoteIssue.TRANSIENT)
                }
                "receipt"
            }
        }.exceptionOrNull()
        assertTrue(failure is CancellationException)
        index = store.index("fixture",options)
        assertEquals(listOf(link("1")),WikiBatch.resume(base,index))
        val received = mutableListOf<String>()
        WikiBatch.scan(WikiBatch.resume(base,index),index,base,2000,{ engine() },{},{},{}) { location, _ ->
            received.add(location)
            "ok"
        }
        assertEquals(1, received.size)
        assertTrue(index.pendingRoots.isEmpty())
    }

    @Test fun truncatedResponsesSplitAndAuthorizationStopsRecovery() = runBlocking {
        assertTrue(truncatedNote("length") && truncatedNote("max_output_tokens"))
        assertFalse(truncatedNote("stop"))
        val calls = mutableListOf<String>()
        val notes = WikiSectionNotes({}, null) { _, part ->
            if (part.length > 300) throw SectionProblem(NoteIssue.TRUNCATED)
            calls.add(part)
            "ok"
        }
        assertTrue(notes.submit("a".repeat(4096),"fixture"))
        assertEquals(4096, calls.sumOf { it.length })
        val denied = WikiSectionNotes({},null) { _, _ -> throw WikiScopeProblem() }
        assertTrue(runCatching { denied.submit("private","fixture") }.exceptionOrNull() is WikiScopeProblem)
        assertEquals(1, denied.calls)
        val book = WikiNoteBook()
        book.width = 512
        val value = "a".repeat(511) + "\uD834\uDD1E" + "b".repeat(5000)
        assertTrue(book.add("fixture",value) { true })
        assertEquals(value,(1..book.size).joinToString("") { book.record(it)!!.substringAfter('\n') })
        assertFalse(book.record(1)!!.last().isHighSurrogate())
    }

    @Test fun sectionProblemsAreBoundedDistinctAndDoNotLeakInputs() = runBlocking {
        val events = mutableListOf<String>()
        for (reason in listOf(NoteIssue.EMPTY, NoteIssue.THINKING_ONLY, NoteIssue.TIMEOUT, NoteIssue.TRANSIENT)) {
            var count = 0
            val notes = WikiSectionNotes({ events.add(it) }, null) { _, _ ->
                if (++count == 2) "ok" else when (reason) {
                    NoteIssue.EMPTY -> " "
                    NoteIssue.THINKING_ONLY -> "<think>hidden-text</think>"
                    NoteIssue.TIMEOUT -> throw java.net.SocketTimeoutException("hidden-text")
                    else -> throw java.io.IOException("hidden-text")
                }
            }
            assertTrue(notes.submit("hidden-text", "fixture"))
            assertEquals(2, count)
            assertTrue(events.any { it.contains("reason=$reason ") })
        }
        val delivery = WikiDelivery().apply { bind {} }
        val pieces = mutableListOf<String>()
        val notes = WikiSectionNotes({ events.add(it) }, delivery) { _, text ->
            if (text.length > 600) throw SectionProblem(NoteIssue.CONTEXT) else {
                pieces.add(text)
                "citation-${pieces.size}"
            }
        }
        val input = "x".repeat(511) + "\uD834\uDD1E" + "y".repeat(511)
        assertTrue(notes.submit(input, "fixture"))
        assertEquals(3, notes.calls)
        assertEquals(input, pieces.joinToString(""))
        assertTrue(pieces.none { it.last().isHighSurrogate() })
        assertTrue(events.none { it.contains("hidden-text") })
        val receipts = mutableSetOf<String>()
        val split = WikiSectionNotes({}, null) { _, part ->
            if (part.length > 600) throw SectionProblem(NoteIssue.CONTEXT)
            if (part.startsWith("b")) throw SectionProblem(NoteIssue.TIMEOUT)
            "valid"
        }
        val pair = "a".repeat(512) + "b".repeat(512)
        assertFalse(split.submit(pair, "fixture", key = "receipt", receipts = receipts))
        val resumed = WikiSectionNotes({}, null) { _, part ->
            assertEquals("b".repeat(512), part)
            "recovered"
        }
        assertTrue(resumed.submit(pair, "fixture", key = "receipt", receipts = receipts))
        assertEquals(1, resumed.calls)
        val permanent = WikiSectionNotes({}, null) { _, _ -> "" }
        assertFalse(permanent.submit("z".repeat(5000), "fixture"))
        assertEquals(8, permanent.calls)
        fun http(code: Int) = ai.koog.http.client.KoogHttpClientException(clientName = "fixture",
            statusCode = code, errorBody = null, message = "hidden-text", cause = null)
        assertEquals(WikiGap.AUTH, (sectionFailure(http(403)) as WikiScopeProblem).gap)
        assertEquals(NoteIssue.TRANSIENT, (sectionFailure(http(503)) as SectionProblem).issue)
        assertEquals(NoteIssue.TIMEOUT, (sectionFailure(http(504)) as SectionProblem).issue)
        assertTrue(sectionFailure(CancellationException()) is CancellationException)
    }

    @Test fun failedNotesKeepOnlyAffectedRootAndRecoverAfterLegacyResume() = runBlocking {
        val roots = (100..117).map(Int::toString)
        roots.forEach { root ->
            children[root] = (1..10).map { root + "0" + it }.onEach { parents[it] = listOf(root) }
        }
        val local = listOf(IntegrationPolicy.research(connection, "opaque").single())
        val store = WikiLibrary()
        store.save("fixture", options)
        index.pendingRoots = roots.map { requireNotNull(WikiBatch.savedPath(base,link(it))) }.toMutableList()
        store.remember("fixture", options, store.revision("fixture"), index)
        index = store.index("fixture", options)
        val events = mutableListOf<String>()
        val delivery = WikiDelivery().apply { bind {} }
        val accepted = mutableListOf<String>()
        fun save() = store.remember("fixture", options, store.revision("fixture"), index)
        val result = WikiBatch.scan(WikiBatch.resume(base, index), index, base, 1600,
            { engine(options, local) }, {}, ::save, { events.add(it) }, delivery) { _, part ->
            if (part.contains("Value 10101\n")) throw SectionProblem(NoteIssue.TIMEOUT)
            accepted.add(part)
            "ok"
        }
        assertTrue(result, result.startsWith("PARTIAL"))
        assertTrue(result, result.contains("missingNotes=1") && result.contains("TIMEOUT"))
        assertTrue(accepted.any { "Value 117010" in it })
        assertEquals(198, delivery.count)
        assertTrue(delivery.summary()!!.contains("attempted=198"))
        val gap = delivery.manifest().substringAfter("requestId=").substringBefore(":N") + ":gap:1"
        assertTrue(delivery.select(gap))
        assertTrue(delivery.take()!!.contains("TIMEOUT"))
        delivery.acknowledge()
        val token = delivery.manifest().substringAfter("requestId=").substringBefore(":N")
        assertTrue(delivery.select("$token:note:1"))
        assertTrue(delivery.take()!!.contains("ok"))
        delivery.acknowledge()
        assertTrue(delivery.summary()!!.contains("mainModelReceipts=2"))
        assertTrue(delivery.interrupted().contains("attempted=198"))
        val fresh = WikiLibrary().also { it.loadState(store.state) }
        index = fresh.index("fixture", options)
        assertEquals(listOf(link("101")), WikiBatch.resume(base, index))
        assertFalse(store.state.indexes.values.single().contains("Value "))
        val retry = mutableListOf<String>()
        val tail = WikiBatch.scan(WikiBatch.resume(base,index),index,base,1600,
            { engine(options,local) }, {}, {}, {}) { _, part -> retry.add(part); "restored" }
        assertEquals(1, retry.size)
        assertTrue(tail.contains("Traversal complete."))
        assertTrue(index.pendingRoots.isEmpty() && index.walks.isEmpty())
        assertTrue(events.any { it.contains("stage=notes") })
    }

    @Test fun cancellationBetweenBufferedRootsKeepsTheUnconfirmedRootOnly() = runBlocking {
        val store = WikiLibrary().also { it.save("fixture", options) }
        var calls = 0
        text["1"] = "A".repeat(350)
        text["8"] = "B".repeat(350)
        val error = runCatching {
            WikiBatch.scan(listOf(link("1"), link("8")), index, base, 1024, { engine() }, {},
                { store.remember("fixture",options,store.revision("fixture"),index) }, {}) { _, part ->
                if (part.contains("Value 7")) throw CancellationException()
                calls++
                "acknowledged"
            }
        }.exceptionOrNull()
        assertTrue(error is CancellationException)
        assertEquals(1, calls)
        assertEquals(listOf(link("8")), WikiBatch.resume(base,store.index("fixture", options)))
    }

    @Test fun interruptedRangeRetainsPriorReceiptAndRejectsStaleEvidence() = runBlocking {
        text["1"] = "body".repeat(2000)
        val store = WikiLibrary().also { it.save("fixture", options) }
        fun save() = store.remember("fixture", options, store.revision("fixture"), index)
        var requests = 0
        val error = runCatching {
            WikiBatch.scan(listOf(link("1")), index, base, 2000, { engine() }, {}, ::save, {}) { _, _ ->
                if (++requests == 2) throw CancellationException()
                "notes"
            }
        }.exceptionOrNull()
        assertTrue(error is CancellationException)
        val saved = store.state.indexes.values.single()
        assertFalse(saved.contains("bodybody") || saved.contains("notes"))
        index = store.index("fixture", options)
        val firstResume = WikiBatch.scan(WikiBatch.resume(base, index), index, base, 2000,
            { engine() }, {}, ::save, {}) { _, _ -> throw SectionProblem(NoteIssue.TIMEOUT) }
        assertTrue(firstResume.contains("PARTIAL"))
        assertEquals(listOf(link("1")), WikiBatch.resume(base, index))
        index = store.index("fixture", options)
        versions["1"] = 2
        val recovered = mutableListOf<String>()
        WikiBatch.scan(WikiBatch.resume(base, index), index, base, 2000,
            { engine() }, {}, ::save, {}) { _, part -> recovered.add(part); "ok" }
        assertTrue(recovered.first().contains("Page 1 v2"))
        assertTrue(index.pendingRoots.isEmpty())
    }

    @Test fun invalidTopicHandlesDoNotIssueRequestsOrReplaceTreeResults() = runBlocking {
        searchRows = (100..139).map(Int::toString)
        val session = topic()
        val hits = session.ask("search")
        val n = traffic.size
        assertTrue(session.accepts("search", hits.next(), 0))
        assertFalse(session.accepts("page", hits.next(), 0))
        assertFalse(session.accepts("search", hits.handle(), 0))
        assertFalse(session.accepts("children", "expired:5", 0))
        assertFalse(session.accepts("section", hits.handle(), -1))
        assertEquals(n, traffic.size)
        val links = (100..116).map { link(it.toString()) }
        val input = links.joinToString("\n") { it.url } + "\n" + links.first().url + "\nhttps://external.invalid/unapproved"
        assertTrue(IntegrationReader.linkCounts(input, links).contains(
            "submitted=19 accepted=17 duplicate=1 unsupportedOrExcluded=1"))
    }

    @Test fun fiftyRootsAcrossGroups() = runBlocking {
        manyRoots((100..149).map { link(it.toString()) }, 50, 1, false)
        Unit
    }

    @Test fun automaticallyResumeLongDeepBodiesWithoutDiskAndReportDeniedRoots() = runBlocking {
        text["2"] = "abcdefghij".repeat(12000)
        restricted = "8"
        val received = StringBuilder()
        val result = WikiBatch.scan(listOf(link("8"),link("1"),link("1"),link("3")), index, base, 3000,
            { engine(options.copy(index = false),listOf(IntegrationPolicy.research(connection, "opaque").single())) },
            {}, {}, {}) { _, chunk -> received.append(chunk); "done" }
        assertTrue(result.contains("PARTIAL") && result.contains("Root 3/3") && result.contains("unique=3"))
        assertTrue(received.contains("parent 2 | page 3 v1"))
        assertEquals(12000, Regex("abcdefghij").findAll(received.toString().substringAfter("Page 2\n")
            .replace(Regex("(?s)\nRoot 1 [|].*?Page 2\n"), "")).count())
        assertTrue(index.walks.isEmpty())
    }

    @Test fun interruptedScanUsesOnlyAcknowledgedCursorAndNumericRootsAfterRestart() = runBlocking {
        children["1"] = (100..215).map { it.toString() }.onEach { parents[it] = listOf("1") }
        val store = WikiLibrary()
        store.save("fixture",options)
        var calls = 0
        val seen = StringBuilder()
        try {
            WikiBatch.scan(listOf(link("1"),link("8")), index, base, 20000, { engine() }, {},
                { store.remember("fixture",options,store.revision("fixture"),index) }, {}) { _, chunk ->
                    if (++calls == 2) throw CancellationException()
                    seen.append(chunk)
                    "notes"
                }
            fail("Expected cancellation")
        } catch (_: CancellationException) {}
        val fresh = WikiLibrary()
        fresh.loadState(store.state)
        index = fresh.index("fixture",options)
        assertFalse(store.state.indexes.values.single().contains("Value "))
        assertTrue(fresh.index("other",options).pendingRoots.isEmpty())
        assertTrue(fresh.index("fixture",options.copy(binding="changed")).pendingRoots.isEmpty())
        val roots = WikiBatch.resume(base,index)
        assertEquals(listOf(link("1"),link("8")), roots)
        WikiBatch.scan(roots, index, base, 20000, { engine() }, {}, {}, {}) { _, chunk ->
            seen.append(chunk)
            "notes"
        }
        assertEquals(listOf("1") + children.getValue("1") + listOf("8","7"),
            Regex("""Value (\d+)""").findAll(seen).map { it.groupValues[1] }.toList())
        assertTrue(index.walks.isEmpty() && index.pendingRoots.isEmpty())
    }

    @Test fun smallScanIsInlineAndCheckpointRemainsUntilModelReceipt() = runBlocking {
        val delivery = WikiDelivery()
        val store = WikiLibrary()
        store.save("fixture", options)
        val revision = store.revision("fixture")
        var allowed = true
        delivery.bind { check(allowed) }
        delivery.onAcknowledged { previous, confirmed ->
            store.confirm("fixture", options, revision, previous, confirmed)
        }
        val result = WikiBatch.scan(listOf(link("1")), index, base, 5000, { engine() }, {},
            { store.remember("fixture", options, revision, index) }, {}, delivery) { _, _ -> error("Unexpected model") }
        assertFalse(result.contains("Value 1"))
        assertEquals(listOf(link("1")), WikiBatch.resume(base, store.index("fixture", options)))
        assertTrue(requireNotNull(delivery.take()).contains("Value 3"))
        delivery.acknowledge()
        assertTrue(store.index("fixture", options).pendingRoots.isEmpty())
        assertFalse(store.state.indexes.values.single().contains("Value "))
        val prefix = result.substringAfter("requestId=").substringBefore(":N")
        assertTrue(delivery.select("$prefix:1"))
        allowed = false
        assertTrue(requireNotNull(delivery.take()).contains("Access changed"))
    }

    @Test fun stalledRootDoesNotStarveIndependentTree() = runBlocking {
        var slices = 0
        val result = WikiBatch.scan(listOf(link("1"), link("8")), index, base, 4000, {
            if (++slices <= 2) WikiTree(grants(),options,index) { _, _, _ -> throw IntegrationIssue("timeout") }
            else engine()
        }, {}, {}, {}) { _, _ -> error("Unexpected analysis") }
        assertTrue(result.contains("stalled") && result.contains("Value 7"))
        assertEquals(listOf(link("1")), WikiBatch.resume(base, index))
        assertEquals(3, slices)
    }

    private val topicOptions = options.copy(topics = true)
    private var stopped = false
    private var unavailable = false
    private val traffic = mutableListOf<String>()
    private var searchRows = (100..124).map(Int::toString)
    private fun topic(o: WikiOptions = topicOptions, managed: List<ApprovedIntegration>? = null): WikiResearch {
        val c = connection.copy(searchSpace = true)
        val binding = WikiBinding(c, managed ?: listOf(IntegrationPolicy.research(c, "opaque").single()), o.binding)
        return WikiResearch(o, binding) { grant, get, route ->
            if (stopped) throw CancellationException()
            assertEquals("docs.invalid", get.uri.host)
            val path = get.uri.path.substringAfter("/rest/api/content/")
            val query = get.uri.rawQuery
            traffic.add(path)
            fun listing(all: List<String>, limit: Int): ByteArray {
                val start = query.substringAfter("start=").substringBefore("&").toInt()
                val rows = all.drop(start).take(limit)
                return mapper.writeValueAsBytes(mapOf("start" to start, "size" to rows.size,
                    "results" to rows.map { node(it) }, "totalSize" to all.size,
                    "_links" to if (start + rows.size < all.size) mapOf("next" to "https://outside.invalid") else emptyMap()))
            }
            if (path == "search") {
                if (unavailable && grant.scope == "DOC") throw IntegrationIssue("httpError",403)
                assertTrue(query.contains("expand=space,ancestors,version"))
                listing(searchRows, 20)
            } else {
                val actual = requireNotNull(route)
                assertTrue(actual.permits(grant, path, query))
                if (path.endsWith("/child/page")) {
                    if (restricted == path) throw IntegrationIssue("httpError",403)
                    listing(children[actual.id].orEmpty(), 25)
                }
                else {
                    if (restricted == path) throw IntegrationIssue("httpError",403)
                    val body = mapOf("value" to (text[path] ?: "Value $path"), "truncated" to (path == truncated))
                    mapper.writeValueAsBytes(node(path,true) + mapOf("body" to mapOf("storage" to body)))
                }
            }
        }
    }

    private suspend fun WikiResearch.ask(action: String, handle: String = "", offset: Int = 0) =
        request(action, if (action == "search" && handle.isEmpty()) "demo terms" else "", handle, offset)

    private fun ResearchResult.handle(n: Int = 0) =
        Regex("handle=([a-z0-9-]+)").findAll(evidence).toList()[n].groupValues[1]
    private fun ResearchResult.next() = Regex("next=([a-z0-9-]+)").find(status)!!.groupValues[1]

    @Test fun listingIsNotBodyCoverageAndOnlyExplicitDenialsAreCounted() = runBlocking {
        searchRows = listOf("1", "4")
        for ((n, id) in searchRows.withIndex()) {
            children[id] = (100+n*21..120+n*21).map(Int::toString).onEach { parents[it] = listOf(id) }
        }
        children["1"] = children.getValue("1") + "100"
        val session = topic()
        val hits = session.ask("search")
        assertTrue(hits.status.contains("searchHits=2 listingRows=0 edges=0 children=0"))
        val first = session.ask("children", hits.handle())
        session.ask("children", hits.handle(1))
        session.ask("children", hits.handle())
        val before = traffic.size
        val report = session.checked("page", "", "expired", 0)
        assertTrue(report.status.contains("reason=INVALID_HANDLE"))
        assertTrue(report.status.contains("unread=42 denied=0"))
        assertEquals("", report.evidence)
        val invalid = runCatching { session.ask("page","expired-2") }.exceptionOrNull()
        assertEquals(WikiGap.INVALID_HANDLE, (invalid as WikiScopeProblem).gap)
        assertEquals(before, traffic.size)
        session.ask("page", first.handle())
        session.ask("page", first.handle())
        restricted = "101"
        repeat(2) {
            val failure = runCatching { session.ask("page", first.handle(1)) }.exceptionOrNull()
            assertEquals(WikiGap.DENIED, WikiGap.classify(requireNotNull(failure) as Exception))
        }
        assertEquals(1, traffic.count { it == "101" })
        val denied = session.checked("section", "", first.handle(1), 0)
        assertTrue(denied.status.contains("reason=DENIED"))
        assertTrue(denied.status.contains("unread=40 denied=1"))
        assertEquals(1, traffic.count { it == "101" })
        truncated = "102"
        val status = session.ask("page", first.handle(2)).status
        assertTrue(status, status.contains("listingRows=43 edges=42 children=42 childBodies[full=1 partial=1 unread=39 denied=1 unknown=0]"))
        assertTrue(status.contains("attempted=3 requests=4"))
        assertEquals(WikiGap.UNKNOWN, WikiGap.classify(IntegrationIssue("httpError",404)))
        assertEquals(WikiGap.TRANSIENT, WikiGap.classify(IntegrationIssue("timeout")))
        assertFalse(WikiGap.classify(IllegalStateException("private")).report().contains("private"))
    }

    @Test fun previouslyIssuedIndependentSearchHitHonorsDeniedListing() = runBlocking {
        searchRows = listOf("1","2")
        val session = topic()
        val hits = session.ask("search")
        restricted = "1/child/page"
        val denial = session.checked("children", "", hits.handle(), 0)
        assertTrue(denial.status.contains("reason=DENIED"))
        assertTrue(denial.status.contains("attempted=0"))
        val before = traffic.size
        val skipped = session.checked("page", "", hits.handle(1), 0)
        assertTrue(skipped.status.contains("reason=SCOPE"))
        assertTrue(skipped.status.contains("unread=2 denied=0"))
        assertEquals(before, traffic.size)
        assertFalse(session.ask("search").evidence.contains("page=2 "))
    }

    @Test fun staleChildHandleCannotTraverseABlockedParent() = runBlocking {
        searchRows = listOf("1")
        val session = topic()
        val root = session.ask("search").handle()
        val child = session.ask("children", root).handle()
        restricted = "1"
        assertTrue(runCatching { session.ask("page", root) }.isFailure)
        val before = traffic.size
        assertTrue(runCatching { session.ask("children", child) }.isFailure)
        assertTrue(runCatching { session.ask("page", child) }.isFailure)
        assertEquals(before, traffic.size)
        assertTrue(session.coverage.report().contains("unread=1 denied=0"))
    }

    @Test fun outOfOrderSectionsAndRevisionGapsStayDistinct() = runBlocking {
        searchRows = listOf("1")
        text["1"] = "a".repeat(5001)
        val session = topic()
        val handle = session.ask("search").handle()
        val tail = session.checked("section", "", handle, 5000)
        assertTrue(tail.status.contains("full=0 partial=1"))
        val complete = session.checked("page", "", handle, 0)
        assertTrue(complete.status.contains("full=1 partial=0"))
        versions["1"] = 2
        val changed = session.checked("page", "", handle, 0)
        assertTrue(changed.status.contains("reason=REVISION_CHANGED"))
        assertTrue(changed.status.contains("denied=0 unknown=1"))
        assertEquals("", changed.evidence)
    }

    @Test fun topicSelectionReachesThirdResultAndLastSectionUnderOnePageBudget() = runBlocking {
        val session = topic(topicOptions.copy(maxPages = 1))
        text["102"] = "x".repeat(12500) + "LAST-CODE"
        val first = session.ask("search")
        assertEquals(listOf("search"), traffic)
        assertTrue(first.status.contains("0/1"))
        val later = session.ask("search", first.next())
        assertTrue(later.evidence.contains("page=124"))
        assertEquals(later.handle(), session.ask("search", first.next()).handle())
        val handle = first.handle(2)
        assertTrue(session.ask("handles").evidence.contains(handle))
        val page = session.ask("page", handle)
        assertTrue(page.status.contains("offset=5000"))
        val middle = session.ask("section", handle, 5000)
        val last = session.ask("section", handle, 10000)
        assertTrue(last.evidence.endsWith("LAST-CODE") && last.status.contains("Page 102 v1"))
        assertEquals(text["102"], listOf(page,middle,last).joinToString("") { it.evidence.substringAfter('\n') })
        assertTrue(runCatching { session.ask("page", first.handle()) }.exceptionOrNull() is WikiScopeProblem)
        assertFalse("100" in traffic)
        Unit
    }

    @Test fun topicListsPastUnrelatedParentAndPreservesReferenceBoundary() = runBlocking {
        searchRows = listOf("1")
        children["1"] = (100..124).map(Int::toString).onEach { parents[it] = listOf("1") } + "2"
        children["3"] = listOf("1")
        text["3"] = "nested-evidence"
        val session = topic()
        val parent = session.ask("search").handle()
        val childList = session.ask("children", parent)
        val child = session.ask("children",childList.next()).handle()
        val leaf = session.ask("children",child).handle()
        assertFalse(traffic.contains("1"))
        assertTrue(session.ask("page",leaf).evidence.endsWith("nested-evidence"))
        assertFalse("2" in traffic)
        assertTrue(session.ask("children",leaf).status.contains("PARTIAL"))
        val o = topicOptions.copy(links = true)
        val managed = topic(o, listOf(grants().first().copy(research = o.features())))
        text["1"] = """<ri:page ri:content-id="2"/><a href="https://other.invalid/3">other</a>"""
        val report = managed.ask("page", managed.ask("search").handle())
        assertTrue(report.evidence.contains("Reference from 1 to 2"))
        assertFalse(report.evidence.contains("child="))
    }

    @Test fun interactivePolicyChecksDenyAncestorsAndRejectStaleOrInventedHandles() = runBlocking {
        searchRows = listOf("1","2","9","8")
        parents["2"] = listOf("9")
        val session = topic(topicOptions.copy(tree = false), grants())
        val first = session.ask("search")
        assertTrue(first.status.contains("PARTIAL") && !first.evidence.contains("page=2"))
        val count = traffic.size
        assertTrue(runCatching { session.ask("page","1") }.isFailure)
        assertTrue(runCatching { session.ask("children", first.handle()) }.isFailure)
        assertEquals(count,traffic.size)
        versions["1"] = 2
        assertTrue(runCatching { session.ask("page",first.handle()) }.exceptionOrNull() is WikiScopeProblem)
        val updated = session.ask("search").handle()
        assertNotEquals(updated, first.handle())
        parents["1"] = listOf("9")
        assertTrue(runCatching { session.ask("page",updated) }.isFailure)
        unavailable = true
        val next = topic(topicOptions,grants())
        assertTrue(next.ask("search", next.ask("search").next()).evidence.contains("page=8"))
        stopped = true
        assertTrue(runCatching { topic().ask("search") }.exceptionOrNull() is CancellationException)
    }

    @Test fun directAndShallowModesStopBeforeFurtherNetworkCalls() = runBlocking {
        val direct = options.copy(mode = WikiMode.DIRECT, tree = false)
        assertEquals(1, engine(direct).explore(listOf(link("1"))).pages.size)
        assertTrue(starts.isEmpty())
        val shallow = engine(options.copy(mode = WikiMode.RESEARCH)).explore(listOf(link("1")))
        assertEquals(listOf("1","2"), shallow.pages.map { it.id })
        assertTrue(shallow.partial)
        assertEquals(listOf(0),starts)
        starts.clear()
        assertTrue(engine(options.copy(maxPages = 1)).explore(listOf(link("1"))).partial)
        assertTrue(starts.isEmpty())
        val bounded = topic(topicOptions.copy(maxCalls = 1))
        val h = bounded.ask("search").handle()
        assertTrue(runCatching { bounded.ask("page",h) }.exceptionOrNull() is WikiScopeProblem)
        val legacy = mapper.readValue("""{"enabled":true,"tree":true}""", WikiOptions::class.java)
        assertFalse(legacy.interactive())
        assertEquals("",legacy.scopeSuffix())
        assertEquals(24,legacy.depth())
        Unit
    }

    @Test fun overlappingTreesKeepBothRelationsWithoutDuplicatingEvidence() = runBlocking {
        val delivery = WikiDelivery()
        delivery.bind {}
        val grant = listOf(IntegrationPolicy.research(connection,"opaque").single())
        val result = WikiBatch.scan(listOf(link("1"), link("2")),index,base,10000,
            { engine(options, grant) }, {}, {}, {}, delivery) { _, _ -> error("unexpected analysis") }
        assertEquals(3, delivery.count)
        val actual = requireNotNull(delivery.take())
        assertEquals(1, Regex("Value 3").findAll(actual).count())
        assertTrue(actual.contains("Root 1 | parent 2 | page 3") && actual.contains("Root 2 | parent 2 | page 3"))
        assertTrue(result.contains("shared=2"))
    }

    @Test fun overlappingLongBodiesKeepUniqueCharactersAcrossUnequalSliceBoundaries() = runBlocking {
        children["2"] = listOf("3", "4")
        parents["4"] = listOf("1", "2")
        text["4"] = "a".repeat(40000)
        text["1"] = "p".repeat(8200)
        text["2"] = "Z".repeat(70000)
        val local = listOf(IntegrationPolicy.research(connection,"opaque").single())
        val actual = StringBuilder()
        val result = WikiBatch.scan(listOf(link("1"), link("2")),index,base,4096,
            { engine(options, local) }, {}, {}, {}) { _, part ->
            actual.append(part)
            "OK"
        }
        assertEquals(70000, actual.count { it == 'Z' })
        assertTrue(actual.contains("Root 2 | parent - | page 2"))
        assertTrue(result.contains("shared=3"))
    }

    @Test fun deepTraversalVisitsGrandchildrenOfAllEighteenRoots() = runBlocking {
        val roots = (100..117).map(Int::toString)
        val expected = mutableSetOf<String>()
        for (root in roots) {
            expected.add(root)
            children[root] = (1..10).map { root + "0" + it }.onEach { child ->
                parents[child] = listOf(root)
                children[child] = listOf(child + "8")
                parents[child + "8"] = listOf(root, child)
                expected.add(child)
                expected.add(child + "8")
            }
        }
        val local = listOf(IntegrationPolicy.research(connection,"opaque").single())
        val actual = StringBuilder()
        val result = WikiBatch.scan(roots.map(::link),index,base,4096,
            { engine(options.copy(mode = WikiMode.DEEP),local) }, {}, {}, {}) { _, part ->
            actual.append(part)
            "OK"
        }
        val seen = Regex("""Value (\d+)""").findAll(actual).map { it.groupValues[1] }.toList()
        assertEquals(378, seen.size)
        assertEquals(expected, seen.toSet())
        assertTrue(result.contains("Root 18/18") && result.contains("Traversal complete."))
    }

    @Test fun managedSpacesAndRootsAreExplicit() {
        assertEquals(listOf("DOC","OPS"), grants().map { it.scope })
        assertEquals("DOC",grants(key = "DOC").single().scope)
        for (invalid in listOf(policy.replaceFirst("TREE","LINKS"), policy.replaceFirst("""["1"]""","""["4"]"""),
            policy.replaceFirst("""["9"]""","""["1"]"""), policy.replaceFirst("10.20.30.40","10.20.30.41"),
            policy.replaceFirst("synthetic-review-grant","other-synthetic-binding"), policy.replace("OPS","DOC"))) {
            assertThrows(Exception::class.java) { grants(invalid) }
        }
    }

    @Test fun localTokenUsesSubmittedRootsAndPinsTheirCanonicalSpaces() = runBlocking {
        val local = IntegrationPolicy.research(connection, "opaque").single()
        assertTrue(local.local && local.pageIds.isEmpty() && local.treeRootIds.isEmpty())
        val report = engine(grants = listOf(local)).explore(listOf(link("1"),link("8"),link("1")))
        assertFalse(report.render(),report.partial)
        assertEquals(setOf("1","2","3","8","7"),attempts.toSet())
        attempts.clear()
        children["1"] = listOf("8")
        parents["8"] = listOf("1")
        assertTrue(engine(grants = listOf(local)).explore(listOf(link("1"))).partial)
        assertEquals(listOf("1"),attempts)
    }

    @Test fun localReadFiltersBeforeBodyAndPreservesLegacyGrant() = runBlocking {
        val options = WikiOptions(enabled = true)
        val filtered = connection.copy(filters = ScopeFilters("DOC,OPS","OPS"))
        val binding = researchBinding("project",options,filtered,"opaque")
        val local = binding.grants.single()
        val plan = IntegrationReader.plan(local,"8")
        val requests = mutableListOf<String>()
        assertTrue(runCatching {
            IntegrationReader.execute(local,plan) {
                requests.add(it.uri.query)
                mapper.writeValueAsBytes(node("8"))
            }
        }.isFailure)
        assertEquals(listOf("expand=space"),requests)
        assertEquals(listOf("DOC"),IntegrationPolicy.wiki(filtered,policy.toByteArray()).map { it.scope })
        assertFalse(connection.bindingSnapshot().contains("filters"))
        assertNotEquals(connection.bindingSnapshot(),filtered.bindingSnapshot())
        assertNotEquals(binding.digest,researchBinding("project",options,filtered,"other").digest)
        assertTrue(runCatching { researchBinding("project",options,filtered,null) }.isFailure)
        assertTrue(runCatching { researchBinding("project",options.copy(review=true),filtered,"opaque") }.isFailure)
    }

    @Test fun managedPresenceOrMalformedPolicyCannotEnableLocalSiteAccess() {
        fun missing(): Nothing = throw ee.carlrobert.codegpt.agent.clients.MissingConnectionApprovalFile()
        assertNull(SitePolicy.managed { missing() })
        for (marker in listOf("approved-integrations.json","approved-connections.json","require-managed-sites")) {
            assertThrows(Exception::class.java) { SitePolicy.managed { if (it == marker) byteArrayOf() else missing() } }
        }
        assertThrows(Exception::class.java) { SitePolicy.managed { error("unreadable") } }
        val site = CustomSite(java.util.UUID.randomUUID().toString(),"https://docs.invalid")
        val addr = java.net.InetAddress.getByAddress(byteArrayOf(11,22,33,5))
        assertTrue(SitePolicy.local(site,"") { listOf(addr) }.local)
        assertThrows(Exception::class.java) {
            SitePolicy.local(site,"") { listOf(addr,java.net.InetAddress.getLoopbackAddress()) }
        }
        for (restricted in listOf(byteArrayOf(-58,18,0,8),byteArrayOf(-64,0,2,5),byteArrayOf(100,70,1,2))) {
            assertThrows(Exception::class.java) {
                SitePolicy.local(site,"") { listOf(addr,java.net.InetAddress.getByAddress(restricted)) }
            }
        }
        val library = SiteLibrary()
        library.save("project",listOf(site))
        library.approve("project",site,"")
        assertTrue(library.approved("project",site,""))
        assertFalse(library.approved("copy",site,""))
        assertFalse(library.approved("project",site.copy(allow = "/help"),""))
        assertFalse(library.approved("project",site,"changed"))
        library.save("project",emptyList())
        assertFalse(library.approved("project",site,""))
    }

    @Test fun approvedGetUsesOnlyCanonicalPathsAndIsolatedBindings() {
        val id = java.util.UUID.randomUUID().toString()
        val baseUrl = "https://api.figma.com/v1/files"
        val site = CustomSite(id,baseUrl,SiteAuth.FIGMA,"/A1,/B2","/B2","Explain")
        val bytes = """{"version":1,"sites":[{"baseUrl":"$baseUrl","auth":"FIGMA","binding":"$id","addresses":["192.0.2.5"]}]}""".toByteArray()
        val grant = SiteGrant.parse(site,bytes)
        assertEquals(1,grant.resolve("api.figma.com").size)
        assertNotEquals(site.key("first"),site.key("second"))
        assertEquals(site.base + "/A1",site.target("https://www.figma.com/design/A1/Example?node-id=123").toString())
        for (bad in listOf("/B2","/A1/..","/A1?prompt=bad","/A1%2f","/A1#fragment","/A1//x","/A11"))
            assertThrows(Exception::class.java) { site.target(site.base + bad) }
        assertThrows(Exception::class.java) { grant.resolve("other.invalid") }
        assertThrows(Exception::class.java) { SiteGrant.parse(site,byteArrayOf()) }
        assertThrows(Exception::class.java) { site.target("https://www.figma.com.example/design/A1/Title") }
        val secret = "synthetic-marker"
        for (body in listOf("x".repeat(11996) + secret,"""{"name":"synthetic\u002dmarker"}"""))
            assertThrows(Exception::class.java) { IntegrationReader.siteExcerpt(site,body.toByteArray(),secret) }
        val result = IntegrationReader.siteExcerpt(site,("\uFEFF" + """{"token":"hidden","name":"Example"}""").toByteArray(),secret)
        assertFalse("hidden" in result)
        assertTrue("Example" in result)
    }

    @Test fun canonicalMultiSpaceAndOverlappingRoots() = runBlocking {
        val urls = "$base/display/DOC/Page+1#part $base/spaces/OPS/pages/8/Title " +
            "$base/pages/viewpage.action?pageId=2 https://other.invalid/wiki/display/DOC/Page+1"
        val links = IntegrationReader.links(urls, mapOf(provider to connection))
        assertEquals(3, links.size)
        val report = engine().explore(links + link("1"))
        assertFalse(report.render(), report.partial)
        assertEquals(setOf("1","2","3","7","8"),attempts.toSet())
        assertEquals(5,attempts.size)
        assertTrue(report.render().contains("Fully read: 5"))
        assertTrue(index.walks.isEmpty())
    }

    @Test fun oldAllowlistAndSpaceRestrictionNeverExpand() = runBlocking {
        val g = grants(key = "DOC").single().copy(treeRootIds = emptySet())
        val report = engine(grants = listOf(g)).explore(listOf(link("1"),link("8"),link("3")))
        assertTrue(report.partial)
        assertEquals(listOf("1","2"),attempts)
        assertFalse(report.render().contains("Value 3"))
    }

    @Test fun forgedRoutesCyclesAndFreeLinksCannotAuthorizePages() = runBlocking {
        children["1"] = listOf("1","4","7","9","2")
        parents["9"] = listOf("1")
        children["3"] = listOf("1")
        text["1"] = """<a href="$base/pages/viewpage.action?pageId=5">link</a>"""
        val result = engine().explore(listOf(link("1")))
        assertTrue(result.partial)
        assertEquals(listOf("1","2","3"), attempts)
        assertTrue(index.walks.isEmpty())
    }

    @Test fun pagingResumesAfterReloadAndIgnoresRemoteNext() = runBlocking {
        children["1"] = (100..350).map { it.toString() }.onEach { parents[it] = listOf("1") }
        val seen = mutableListOf<String>()
        val store = WikiLibrary()
        store.save("fixture",options)
        var turns = 0
        do {
            val result = engine().explore(listOf(link("1")))
            assertTrue(++turns <= 8)
            seen.addAll(result.pages.map { it.id })
            assertEquals(index.walks.isNotEmpty(),result.partial)
            store.remember("fixture",options,store.revision("fixture"),index)
            assertFalse(store.state.indexes.values.single().contains("Value "))
            val fresh = WikiLibrary()
            fresh.loadState(store.state)
            index = fresh.index("fixture",options)
            assertTrue(fresh.index("other",options).walks.isEmpty())
            assertTrue(fresh.index("fixture",options.copy(binding="changed")).walks.isEmpty())
        } while (index.walks.isNotEmpty())
        assertTrue(starts.any { it >= 200 })
        assertEquals(listOf("1") + children.getValue("1"),seen)
        assertTrue(turns > 1)
    }

    @Test fun clippedBodyIsNotCompleteAndVersionRestarts() = runBlocking {
        text["2"] = "old".repeat(17000)
        val first = engine().explore(listOf(link("1")))
        assertTrue(first.partial)
        assertTrue("2" !in index.entries)
        assertTrue(first.render().length <= 32000)
        versions["2"] = 3
        text["2"] = "Updated"
        val second = engine().explore(listOf(link("1")))
        assertTrue(second.render().contains("Updated"))
        assertFalse(second.render().contains("oldold"))
        assertEquals(3,index.entries.getValue("2").version)
        assertTrue(index.walks.isEmpty())
    }

    @Test fun longBodyContinuationsDoNotRepeatOrDropText() = runBlocking {
        val body = "abcdefghij".repeat(8000)
        text["1"] = body
        val chunks = mutableListOf<String>()
        do {
            val report = engine().explore(listOf(link("1")))
            assertTrue(chunks.size < 6)
            val page = report.pages.single { it.id == "1" }
            assertTrue(report.render().contains(page.text))
            chunks.add(page.text)
        } while (index.walks.isNotEmpty())
        assertEquals(body, chunks.joinToString(""))
    }

    @Test fun movedOrDeniedPageNeverReusesPriorBody() = runBlocking {
        text["2"] = "private".repeat(6000)
        engine().explore(listOf(link("1")))
        moved = "2"
        val result = engine().explore(listOf(link("1")))
        assertTrue(result.partial)
        assertFalse(result.render().contains("private"))
        assertTrue("3" !in attempts)
        restricted = "1"
        assertTrue(engine().explore(listOf(link("1"))).pages.isEmpty())
    }

    @Test fun partialBodiesAndMalformedPagingStayPartial() = runBlocking {
        truncated = "2"
        val report = engine().explore(listOf(link("1")))
        assertTrue(report.partial)
        assertFalse("2" in index.entries)
        malformed = true
        assertTrue(engine().explore(listOf(link("1"))).partial)
    }

    @Test fun resumedAccessMustReenterTheCurrentParentListing() = runBlocking {
        text["2"] = "private".repeat(6000)
        engine().explore(listOf(link("1")))
        attempts.clear()
        children.clear()
        val result = engine().explore(listOf(link("1")))
        assertFalse(result.render().contains("private"))
        assertTrue(result.partial)
        assertEquals(listOf("1"), attempts)
        assertTrue(index.walks.isEmpty())
    }

    @Test fun policyRevisionAndForgetInvalidateProgress() = runBlocking {
        text["1"] = "First ".repeat(6000)
        engine().explore(listOf(link("1")))
        val old = index.walks.keys.single()
        val result = engine(grants = grants(policy + " ")).explore(listOf(link("1")))
        assertTrue(result.partial)
        assertEquals(2, index.walks.size)
        assertTrue(old in index.walks)
        val library = WikiLibrary()
        library.save("A",options)
        val rev = library.revision("A")
        library.remember("A",options,rev,index)
        library.clear("A")
        assertTrue(library.index("A",options).walks.isEmpty())
        assertThrows(IllegalStateException::class.java) { library.remember("A",options,rev,index) }
        Unit
    }

    @Test fun temporaryScanAndCancellationCannotSave() {
        text["2"] = "value".repeat(6000)
        val result = runBlocking { engine(options.copy(index = false)).explore(listOf(link("1"))) }
        assertTrue(result.partial)
        assertTrue(index.walks.isEmpty() && index.entries.isEmpty())
        cancelled = "2"
        assertThrows(CancellationException::class.java) { runBlocking { engine().explore(listOf(link("1"))) } }
        assertTrue(index.walks.isEmpty())
    }
}
