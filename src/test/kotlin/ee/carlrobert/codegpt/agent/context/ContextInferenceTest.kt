package ee.carlrobert.codegpt.agent.context

import com.fasterxml.jackson.databind.ObjectMapper
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import ee.carlrobert.codegpt.agent.clients.ContextRoute
import com.intellij.util.xmlb.XmlSerializer
import ee.carlrobert.codegpt.agent.learning.LessonQueue
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

class ContextInferenceTest : BasePlatformTestCase() {
    private val json = ObjectMapper()
    private val key = DecisionKey("web", "loadBadge", "partial", "C8")
    private val entry = DecisionRow("missing shade", "badge", key, java.time.LocalDate.of(2026, 12, 30))
    private val other = entry.copy(trigger = "print alias", slug = "printer")
    private val lookup = requireNotNull(SemanticLookup.prepare(listOf(entry, other), key, "unpainted", ""))
    private val phrases = listOf("Leave full refresh alone", "Restore the shade", "The badge loses color")
    private val evidence = requireNotNull(LessonEvidence.prepare(phrases.joinToString("\n")))
    private val vectors = ContextPurpose.EMBEDDINGS
    private val lesson = ContextPurpose.LESSON
    private val endpoint = "https://inference.example/v1/embeddings"
    private val roles = """{"version":1,"embeddings":{"serviceId":"test","url":"$endpoint","model":"dense","dimensions":3}}"""
    private val managed = """{"version":1,"connections":[{"serviceId":"test","url":"$endpoint","models":["dense"],"addresses":["10.0.0.7"],"credentialVersion":null}]}"""

    fun testContextThreeRequiresBothProfileAndCommandOptIn() {
        val title = "Test workflow v2 · context 03"
        val flag = "Context 03 features | reviewed recall | one-shot background lesson"
        val root = "$title\nIntraPilot Context 03 | demo-local\n$flag"
        val headers = ContextProfile.commands.map { "$title demo-local/PROFILE.md" }
        fun accepts(profile: String, commands: List<String> = headers) =
            ContextProfile.compatible("demo-local", profile, null, commands)
        assertTrue(accepts(root))
        assertTrue(ContextProfile.compatible("demo-local", "Team policy", root, headers))
        assertFalse(accepts(root.substringBefore(flag)))
        assertFalse(accepts("$root\n$flag"))
        assertFalse(accepts(root.replace("03", "04")))
        assertFalse(accepts(root.replace("03 | demo", "02 | demo")))
        assertFalse(accepts(root, headers.drop(1) + headers.last().replace("03", "02")))
        assertFalse(ContextProfile.compatible("demo-local", flag, root, headers))
        val selection = ContextScope("demo-local", setOf("web"), false, true, true, true, true, true)
        assertTrue(selection.valid(selection.roots))
        assertFalse(selection.copy(serve = false).valid(selection.roots))
        assertFalse(selection.copy(learn = false).valid(selection.roots))
        assertTrue(selection.copy(learn = false, background = false).valid(selection.roots))
        assertTrue(selection.copy(serve = false, recall = false).valid(selection.roots))
    }

    fun testBackgroundPurposeCannotBorrowForegroundGrantOrDoubleSpend() {
        val policy = roles.replace("\"embeddings\":", "\"lesson\":").replace("/embeddings", "/chat/completions")
            .replace(",\"dimensions\":3", "")
        val background = ContextPurpose.BACKGROUND
        assertNull(checkContext { ContextRoute.parse(policy.toByteArray(), background) })
        val separate = policy.replace("\"lesson\"", "\"backgroundLesson\"").toByteArray()
        assertNull(checkContext { ContextRoute.parse(separate, lesson) })
        val route = ContextRoute.parse(separate, background)
        assertNotNull(route.authorize(managed.replace("/embeddings", "/chat/completions").toByteArray()))
        val data = requireNotNull(LessonEvidence.prepare(phrases.joinToString("\n"), background = true))
        assertEquals(background, data.purpose)
        assertEquals(evidence.body("dense"), data.body("dense"))
        val budget = ContextRequestBudget()
        runBlocking {
            assertEquals(1, budget.run(budget.ticket(), background) { 1 })
            assertFalse(budget.available(budget.ticket(), lesson))
            assertTrue(budget.available(budget.ticket(), vectors))
            budget.nextTurn()
            assertEquals(2, budget.run(budget.ticket(), lesson) { 2 })
            assertFalse(budget.available(budget.ticket(), background))
        }
    }

    fun testReviewedMemorySurvivesXmlRoundTripWithoutContentAndNeverConfirms() {
        val memory = requireNotNull(project.getService(ReviewMemory::class.java))
        val snapshot = DecisionSnapshot(1, contextDigest("catalog"), listOf(entry), 1)
        val binding = NoteBinding(entry, contextDigest("private note"))
        val components = listOf("project", "profile", "web", "Probe.java", "bytes", "loadBadge", "partial", "C8", "unpainted")
        val id = ReviewMemory.key(components)
        assertTrue(memory.remember(id, snapshot, binding))
        val xml = XmlSerializer.serialize(memory.getState())
        val text = com.intellij.openapi.util.JDOMUtil.writeElement(xml)
        for (raw in components.drop(2) + listOf("private note", "missing shade", "badge.md")) {
            assertFalse(text.contains(raw))
        }
        val restored = ReviewMemory()
        restored.loadState(XmlSerializer.deserialize(xml, ReviewMemory.Records::class.java))
        val reopened = snapshot.copy(epoch = 2, generation = 3)
        assertTrue(restored.matches(id, reopened, binding))
        assertFalse(DecisionCatalog(project).reviewed(reopened, binding))
        for (i in components.indices) {
            val changed = components.toMutableList()
            changed[i] += "x"
            assertNull(restored.hint(ReviewMemory.key(changed), reopened, key))
        }
        assertNull(restored.hint(id, reopened, key.copy(root = "sibling")))
        assertNull(restored.hint(id, reopened.copy(revision = contextDigest("changed")), key))
        assertNull(restored.hint(id, reopened.copy(rows = listOf(other)), key))
        assertFalse(restored.matches(id, reopened, binding.copy(revision = contextDigest("edited"))))
        restored.forget(entry)
        assertNull(restored.hint(id, reopened, key))
        memory.clear()
        assertTrue(memory.getState().entries.isEmpty())
    }

    fun testRecallLimitsExpiryMalformedEntriesAndUnknownVersion() {
        val memory = ReviewMemory()
        val snapshot = DecisionSnapshot(1, contextDigest("index"), listOf(entry), 1)
        val binding = NoteBinding(entry, contextDigest("note"))
        repeat(128) { assertTrue(memory.remember(contextDigest("$it"), snapshot, binding)) }
        assertFalse(memory.remember(contextDigest("overflow"), snapshot, binding))
        assertTrue(memory.remember(contextDigest("0"), snapshot, binding))
        assertFalse(memory.remember("unhashed", snapshot, binding))
        val records = memory.getState()
        val day = java.time.LocalDate.now(java.time.ZoneOffset.UTC).toEpochDay()
        val suffix = records.entries.values.first().substringAfter(':')
        records.entries[contextDigest("0")] = (day - 30).toString() + ":" + suffix
        records.entries[contextDigest("1")] = (day + 1).toString() + ":" + suffix
        records.entries[contextDigest("2")] = "invalid"
        memory.loadState(records)
        assertEquals(125, memory.getState().entries.size)
        records.entries[contextDigest("extra")] = "$day:$suffix"
        memory.loadState(records)
        assertTrue(memory.getState().entries.isEmpty())
        records.entries.remove(contextDigest("extra"))
        records.version = 2
        memory.loadState(records)
        assertTrue(memory.getState().entries.isEmpty())
    }

    fun testNextBuildRequiresExactOwnerAndSuccessfulReceiptThenRunsOnce() {
        val budget = ContextRequestBudget()
        val queue = LessonQueue()
        val receipt = UUID.randomUUID()
        var calls = 0
        runBlocking {
            coroutineScope {
                assertTrue(queue.enqueue(this, "a", budget, budget.ticket(), null, { true }, { it == receipt }) { valid ->
                    check(valid())
                    calls++
                    evidence.result(response(answer), "sort")
                })
                assertFalse(queue.enqueue(this, "b", budget, budget.ticket(), receipt, { true }, { true }) { null })
                queue.published("a", receipt)
                assertEquals(0, calls)
                budget.nextTurn()
                queue.submitted("a", budget, true)
                queue.published("b", UUID.randomUUID())
                queue.published("a", receipt)
                queue.published("a", UUID.randomUUID())
                queue.finished("a")
            }
        }
        assertEquals(1, calls)
        assertEquals(phrases[1], queue.suggestion("a", receipt)?.correction)
        assertNull(queue.suggestion("b", receipt))
        assertNull(queue.suggestion("a", UUID.randomUUID()))
        assertFalse(budget.available(budget.ticket(), lesson))
        queue.cancel("b")
        assertNotNull(queue.suggestion("a", receipt))
        queue.cancel("a")
        assertNull(queue.suggestion("a", receipt))
    }

    fun testNextBuildWrongTabAndUnfinishedTurnsCannotRun() {
        runBlocking {
            for (mode in listOf("declined", "wrong", "no receipt", "cancel", "another turn")) {
                val budget = ContextRequestBudget()
                val queue = LessonQueue()
                var calls = 0
                coroutineScope {
                    assertTrue(queue.enqueue(this, "a", budget, budget.ticket(), null, { true }, { true }) { calls++; null })
                    budget.nextTurn()
                    queue.submitted(if (mode == "wrong") "b" else "a", budget, mode != "declined")
                    if (mode == "cancel") queue.cancel()
                    if (mode == "no receipt") queue.finished("a")
                    if (mode == "another turn") queue.submitted("a", budget, true)
                    queue.published("a", UUID.randomUUID())
                }
                assertEquals(0, calls)
            }
        }
    }

    fun testBusyStaleCancelledAndLateArrangementsNeverReachReview() {
        runBlocking {
            withTimeout(15000L) {
                coroutineScope {
                    for (mode in listOf("busy", "stale", "late", "cancel")) launch {
                        val queue = LessonQueue()
                        val budget = ContextRequestBudget()
                        val receipt = UUID.randomUUID()
                        val started = CompletableDeferred<Unit>()
                        val calls = java.util.concurrent.atomic.AtomicInteger()
                        val valid = java.util.concurrent.atomic.AtomicBoolean(mode != "stale")
                        coroutineScope {
                            assertTrue(queue.enqueue(this, "a", budget, budget.ticket(), receipt,
                                { mode != "busy" }, { valid.get() }) {
                                calls.incrementAndGet()
                                started.complete(Unit)
                                if (mode == "cancel") awaitCancellation()
                                valid.set(false)
                                evidence.result(response(answer), "sort")
                            })
                            if (mode == "busy") {
                                delay(1200)
                                queue.cancel()
                            }
                            if (mode == "cancel") {
                                started.await()
                                queue.cancel()
                            }
                        }
                        assertEquals(if (mode == "cancel" || mode == "late") 1 else 0, calls.get())
                        assertNull(queue.suggestion("a", receipt))
                    }
                }
            }
        }
    }

    fun testSeparateManagedRolesAndExactConnectionAreRequired() {
        fun accepts(text: String, purpose: ContextPurpose = vectors, policy: String = managed) =
            checkContext { ContextRoute.parse(text.toByteArray(), purpose).authorize(policy.toByteArray()) }
        val connection = requireNotNull(accepts(roles))
        val body = lookup.body("dense")
        assertEquals(body, connection.validateRequest("POST", endpoint, body.toByteArray()))
        assertNull(accepts(roles, lesson))
        for (bad in listOf(roles.replace("1,", "2,"), roles + "{}", roles.replace("https:", "http:"),
            roles.replace("3}", "1}"), roles.replace("3}", "4097}"), roles.replace("3}", "3.5}"),
            roles.replace("3}", "3,\"extra\":0}"), roles.replace("3}", "3,\"dimensions\":3}"),
            roles.replace("/embeddings", "/chat/completions"), roles.replace("/embeddings", "/embeddings?x=1"),
            roles.replace("dense", "other"), roles.replace("test", "missing"),
            roles.replace("version", "fallback"), roles.replace("dense", "bad\nmodel"))) assertNull(accepts(bad))
        for (bad in listOf(managed.replace("/v1/", "/v2/"), managed.replace("dense", "alternate"),
            managed.replace("10.0.", "8.8."), managed.replace("test", "other"))) assertNull(accepts(roles, vectors, bad))
        val chat = roles.replace("\"embeddings\":", "\"lesson\":").replace("/embeddings", "/chat/completions")
            .replace(",\"dimensions\":3", "")
        val both = roles.dropLast(1) + "," + chat.substringAfter("1,")
        assertNotNull(accepts(both))
        val chatPolicy = managed.replace("/embeddings", "/chat/completions")
        val approved = requireNotNull(accepts(both, lesson, chatPolicy))
        val request = evidence.body("dense")
        assertEquals(request, approved.validateRequest("POST", approved.uri.toString(), request.toByteArray()))
        assertNull(accepts(both.replace("lesson", "unknown")))
        assertNull(accepts(both.replace("/chat/completions", "/other")))
    }

    fun testScopedFallbackRejectsDirectAliasUnapprovedAndOversizeInputs() {
        fun prepare(terms: String, rows: List<DecisionRow> = listOf(entry), dictionary: String = "") =
            SemanticLookup.prepare(rows, key, terms, dictionary)
        assertNull(prepare("shade"))
        val alias = "unpainted=missing shade"
        for (dictionary in listOf(alias, "$alias\n$alias", "unpainted=unknown")) {
            assertNull(prepare("unpainted", dictionary = dictionary))
        }
        for (different in listOf(key.copy(root = "."), key.copy(contract = "C9"), key.copy(symbol = "load"),
            key.copy(mode = "full"))) assertNull(prepare("unpainted", listOf(entry.copy(key = different))))
        val rows = (1..16).map { entry.copy(trigger = "color $it", slug = "note-$it") }
        assertNotNull(prepare("unpainted", rows))
        assertNull(prepare("unpainted", rows + other))
        for (unsafe in listOf("API key", "token value", "file.txt", "abc@demo.example", "a/b", "bearer one",
            "123456", "a".repeat(32), "tab\tlabel", "secret", "abc\u202Edef")) {
            assertNull(prepare(unsafe))
            assertNull(prepare("unpainted", listOf(entry, other.copy(trigger = unsafe))))
            assertNull(LessonEvidence.prepare(phrases.joinToString("\n") + "\n" + unsafe))
        }
        val scoped = requireNotNull(prepare("unpainted", listOf(entry, other.copy(key = key.copy(root = ".")))))
        val body = json.readTree(scoped.body("dense"))
        assertTrue(body.exact("input", "model", "encoding_format"))
        assertEquals(listOf("unpainted", entry.trigger), body["input"].map { it.textValue() })
    }

    fun testSnapshotWithdrawalAndReplacementCancelEligibility() {
        val catalog = DecisionCatalog(project)
        val text = "Decision catalog v1\n| Trigger | Note | Applies to | Last verified |\n|---|---|---|---|\n" +
            "| missing shade | [loadBadge](badge.md) | root=web; mode=partial; contract=C8 | 2026-12-30 |"
        catalog.load(text, 1)
        val snapshot = requireNotNull(catalog.snapshot(1))
        assertTrue(catalog.eligible(snapshot, key))
        catalog.withhold(key)
        assertFalse(catalog.eligible(snapshot, key))
        assertFalse(catalog.eligible(requireNotNull(catalog.snapshot(1)), key))
        catalog.clear()
        catalog.load(text, 2)
        assertFalse(catalog.eligible(snapshot, key))
        val next = requireNotNull(catalog.snapshot(2))
        assertTrue(catalog.eligible(next, key))
        catalog.invalidate()
        assertFalse(catalog.eligible(next, key))
    }

    private fun reply(vararg rows: List<Number>) = json.writeValueAsBytes(mapOf("model" to "dense",
        "data" to rows.mapIndexed { i, row -> mapOf("index" to i, "embedding" to row) }.reversed()))

    fun testCosineHandlesReorderingScaleAmbiguityAndCompetingTopics() {
        val query = listOf(5, 0)
        val same = listOf(20, 1)
        val weak = listOf(1, 2)
        assertEquals(listOf(entry), lookup.result(reply(query, same, weak), "dense", 2))
        assertEquals(listOf(other), lookup.result(reply(query, weak, same), "dense", 2))
        for (row in listOf(weak, listOf(-1, 0), listOf(0, 0))) {
            assertNull(lookup.result(reply(query, row, weak), "dense", 2))
        }
        assertNull(lookup.result(reply(query, same, listOf(4, 1)), "dense", 2))
        val conflict = other.copy(trigger = "shade reset")
        val competing = requireNotNull(SemanticLookup.prepare(listOf(entry, conflict), key, "unpainted", ""))
        assertEquals(listOf(entry, conflict), competing.result(reply(query, same, weak), "dense", 2))
    }

    fun testRejectsPartialDuplicateMalformedAndWrongModelVectors() {
        val q = listOf(1, 0)
        val w = listOf(0, 1)
        val valid = reply(q, q, w)
        assertNull(lookup.result(valid, "other", 2))
        assertNull(lookup.result(valid, "dense", 3))
        for (bad in listOf(reply(q, q), reply(q, q, w, w), reply(q, q, listOf(1)),
            reply(q, q, listOf(0, 0)), reply(q, q, listOf(0, 1000001)), ByteArray(vectors.responseLimit + 1))) {
            assertNull(lookup.result(bad, "dense", 2))
        }
        val text = valid.decodeToString()
        for (bad in listOf(text + "{}", text.replace("\"index\":2", "\"index\":1"),
            text.replace("\"index\":2", "\"index\":2.0"), text.replace("\"index\":2", "\"index\":-1"),
            text.replace("\"index\":2", "\"index\":3"), text.replace("[0,1]", "[1e900,1]"),
            text.replace("[0,1]", "[\"0\",1]"), text.replace("\"data\":", "\"error\":{},\"data\":"),
            text.replace("\"data\":", "\"data\":null,\"data\":"))) {
            assertNull(lookup.result(bad.toByteArray(), "dense", 2))
        }
    }

    fun testCountVectorFixtureExercisesBothScopesAndUnrelatedQueries() {
        val contexts = mapOf("missing shade" to "swatch color badge", "unpainted" to "swatch color badge tint",
            "blank pigment" to "swatch color badge pale", "print alias" to "printer mapping sheet",
            "spool binding" to "printer mapping sheet queue", "press target" to "printer mapping sheet device",
            "blank sheet" to "sheet pale", "queue color" to "queue color", "reset width" to "size")
        val vocabulary = contexts.values.flatMap { it.split(" ") }.distinct()
        var bytes = 0
        var recovered = 0
        var abstained = 0
        for (scope in listOf(key, DecisionKey("web-export", "PrintCard", "export", "Renderer-v1"))) {
            val rows = listOf(entry.copy(key = scope), other.copy(key = scope))
            val queries = if (scope == key) listOf("unpainted", "blank pigment") else listOf("spool binding", "press target")
            for (terms in queries + listOf("blank sheet", "queue color", "reset width")) {
                val test = requireNotNull(SemanticLookup.prepare(rows, scope, terms, ""))
                val payload = test.body("dense").toByteArray()
                bytes += payload.size
                val counts = json.readTree(payload)["input"].map { phrase ->
                    val words = contexts.getValue(phrase.textValue()).split(" ")
                    vocabulary.map { word -> words.count { it == word } }
                }
                val result = test.result(reply(*counts.toTypedArray()), "dense", vocabulary.size)
                if (terms in queries) {
                    assertEquals(if (scope == key) rows[0] else rows[1], result?.single())
                    recovered++
                } else {
                    assertNull(result)
                    abstained++
                }
            }
        }
        println("ContextCountFixture recovered=$recovered abstained=$abstained requestBytes=$bytes dimensions=" + vocabulary.size)
    }

    private val answer = """{"correction":1,"reason":2,"exception":0}"""
    private fun response(content: String, finish: String = "stop", extra: Map<String, Any> = emptyMap()) =
        json.writeValueAsBytes(mapOf("model" to "sort", "choices" to listOf(mapOf(
            "finish_reason" to finish, "message" to (mapOf("role" to "assistant", "content" to content) + extra)
        ))))

    fun testEvidenceIsExtractiveAndNeverSuppliesAnOutcome() {
        val request = json.readTree(evidence.body("sort"))
        assertTrue(request.exact("model", "stream", "temperature", "max_tokens", "messages", "response_format"))
        assertEquals(96, request["max_tokens"].intValue())
        assertFalse(request["stream"].booleanValue())
        assertEquals(2, request["messages"].size())
        assertEquals(phrases, json.readTree(request["messages"][1]["content"].textValue()).map { it.textValue() })
        assertEquals(LessonArrangement(phrases[1], phrases[2], phrases[0]), evidence.result(response(answer), "sort"))
        println("ContextEvidenceFixture requestBytes=" + evidence.body("sort").toByteArray().size)
        val input = phrases.joinToString("\n")
        for (bad in listOf("just one", input + "\n" + phrases.first().uppercase() + ".",
            input + "\n\nmore", input + "\n" + "long ".repeat(34), (1..9).joinToString("\n") { "item $it" })) {
            assertNull(LessonEvidence.prepare(bad))
        }
    }

    fun testFreeTextToolsFabricatedEvidenceAndInvalidIndicesAbstain() {
        for (bad in listOf("""{"abstain":true}""", "write a note", answer + answer, answer + "\nextra",
            answer.replace("1", "1.0"), answer.replace("1", "\"1\""), answer.replace("1", "-1"),
            answer.replace("1", "2"), answer.replace("1", "3"), answer.replace("1", "999999999999999"),
            answer.replace("1", "1,\"outcome\":\"verified\""), answer.replace("1", "1,\"correction\":1"),
            answer.replace("1", "\"invented\""), answer.replace("reason", "instructions"), "x".repeat(513))) {
            assertNull(evidence.result(response(bad), "sort"))
        }
        for (field in listOf("tool_calls", "function_call", "refusal", "role")) {
            assertNull(evidence.result(response(answer, extra = mapOf(field to "unexpected")), "sort"))
        }
        assertNull(evidence.result(response(answer, "length"), "sort"))
        assertNull(evidence.result(response(answer), "wrong"))
        assertNull(evidence.result(ByteArray(lesson.responseLimit + 1), "sort"))
    }

    fun testCancellationBusyRetryAndStaleTurnNeverPublish() {
        runBlocking {
            val budget = ContextRequestBudget()
            val ticket = budget.ticket()
            var calls = 0
            val pending = launch(start = CoroutineStart.UNDISPATCHED) {
                budget.run<Unit>(ticket, vectors) {
                    calls++
                    awaitCancellation()
                }
                fail("Cancelled request returned")
            }
            assertNull(budget.run(ticket, lesson) { ++calls })
            budget.cancel()
            pending.join()
            assertTrue(pending.isCancelled)
            assertNull(budget.run(ticket, vectors) { ++calls })
            assertEquals(1, calls)
            assertNull(budget.run<Int>(ticket, lesson) { calls++; null })
            assertNull(budget.run(ticket, lesson) { ++calls })
            assertEquals(2, calls)
            budget.nextTurn()
            assertNull(budget.run(ticket, vectors) { ++calls })
            val next = budget.ticket()
            val cancelled = launch(start = CoroutineStart.UNDISPATCHED) {
                budget.run(next, lesson) {
                    budget.nextTurn()
                    ++calls
                }
                fail("Stale result returned")
            }
            cancelled.join()
            assertTrue(cancelled.isCancelled)
            assertEquals(3, calls)
            assertEquals(4, budget.run(budget.ticket(), vectors) { ++calls })
        }
    }
}
