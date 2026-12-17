package ee.carlrobert.codegpt.integrations

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ReviewEvidenceTest {
    private fun change(name: String, added: String = "checkPermission()") = """
        diff --git a/src/$name b/src/$name
        --- a/src/$name
        +++ b/src/$name
        @@ -1,2 +1,2 @@
         unchanged
        -before
        +$added
    """.trimIndent() + "\n"

    private fun snapshot(diff: String = change("InvoiceService.kt")) = PrSnapshot(
        IntegrationConnection(true, "https://fixture.internal.example", "TEAM/repo"),
        "TEAM/repo", "1", "a".repeat(40), "b".repeat(40),
        "Check permission\n- [x] Reject unauthorized users\n- [ ] Exercise denied access in tests",
        diff, "test", ""
    )

    private val result = """
        {"findings":[{"id":2,"title":"No test","impact":"Regression risk","evidence":"No test file",
         "fix":"Add test","category":"Testing","severity":"LOW","rule":"access@2 (kt)","strength":"DIRECT"}],
         "fixed":[],"tests":[],"criteria":[
            {"number":1,"id":2,"status":"MET","reason":"Permission check introduced"},
            {"number":2,"id":2,"status":"MISSING","reason":"No test for the new guard"}]}
    """.trimIndent()

    @Test
    fun twoCriteriaHaveIndependentChangedLineEvidenceAndRefreshEveryReview() = runBlocking {
        val snapshot = snapshot()
        val options = ReviewOptions(rules = "Test every permission guard", ruleId = "access",
            ruleVersion = "2", ruleLanguage = "kt")
        options.validate()
        assertNull(options.ruleFor("src/Sample.java"))
        assertEquals(options, IntegrationPolicy.mapper.readValue(
            IntegrationPolicy.mapper.writeValueAsBytes(options), ReviewOptions::class.java))
        val engine = ReviewEngine(options)
        val report = engine.inspect(snapshot, ReviewBaseline(), "", linkedSetOf(), emptySet(), { "" }) { prompt, data ->
            assertTrue(prompt.contains("access@2 (kt)"))
            assertTrue(data.contains("2. Exercise denied access in tests"))
            result
        }
        assertEquals(listOf(Acceptance.MET, Acceptance.MISSING), report.criteria.map { it.status })
        val issue = report.findings.single()
        assertTrue(report.criteria.all { it.anchor == issue.anchor })
        assertEquals(EvidenceStrength.CORROBORATED, issue.strength)
        assertEquals("access@2 (kt)", issue.rule)
        assertTrue(report.summary(snapshot, options, report.findings).contains("MISSING 1"))
        val updated = engine.inspect(snapshot, report.saved(snapshot.head, emptyList()), "",
            linkedSetOf(), emptySet(), { "" }) { _, _ -> """{"findings":[],"fixed":[],"tests":[]}""" }
        assertEquals(listOf(Acceptance.UNVERIFIED, Acceptance.UNVERIFIED), updated.criteria.map { it.status })
    }

    @Test
    fun noUnchangedOrInventedAnchorAndNoModelAssignedVerification() {
        val part = snapshot().patch.parts.single()
        val requirements = reviewRequirements(snapshot().description, "")
        fun decode(text: String) = decodeReview(text, part, emptyList(), requirements)
        assertThrows(IllegalArgumentException::class.java) {
            decode(result.replace("\"number\":1,\"id\":2", "\"number\":1,\"id\":99"))
        }
        assertThrows(IllegalArgumentException::class.java) { decode(result.replace("\"number\":2", "\"number\":1")) }
        val decoded = decode(result.replace("DIRECT", "CORROBORATED"))
        assertNull(decoded.findings.single().rule)
        assertEquals(EvidenceStrength.ASSUMPTION, decoded.findings.single().strength)
        val contradictory = decode(result.replace("MISSING", "MET"))
        assertEquals(Acceptance.UNVERIFIED, combineEvidence(requirements,
            listOf(decoded, contradictory), false).last().status)
        assertTrue(combineEvidence(requirements, listOf(decoded), true).all { it.status == Acceptance.UNVERIFIED })
    }

    @Test
    fun readingOrderGroupsRelatedStagesWithIndependentHumanAttention() {
        val patch = change("InvoiceServiceTest.kt", "test()") + change("InvoiceService.kt") +
            change("InvoiceController.kt", "route()") + change("CustomerDto.kt", "field")
        val files = snapshot(patch).patch.readingOrder()
        val invoice = files.filter { it.group == "Invoice" }
        assertEquals(listOf("1 Entry", "2 Behavior", "3 Tests"), invoice.map { it.stage })
        assertTrue(invoice[1].attention.single().contains("authorization"))
        assertTrue(files.first { "Dto" in it.path }.attention.single().contains("contract"))
        assertTrue(invoice[2].attention.isEmpty())
    }

    @Test
    fun reviewMarksSurviveUnrelatedChangesAndNotesStayLocalWhenStale() = runBlocking {
        val initial = snapshot()
        val file = initial.patch.readingOrder().single()
        val saved = ReviewBaseline()
        saved.annotate(file, true, "Personal decision", true)
        val mapper = IntegrationPolicy.mapper
        val json = mapper.writeValueAsString(saved)
        assertFalse(json.contains("checkPermission()"))
        val restored = mapper.readValue(json, ReviewBaseline::class.java)
        val annotation = restored.annotations.single()
        val reordered = snapshot(change("Other.kt") + initial.raw).patch.readingOrder().first { it.key == file.key }
        assertEquals(file.version, reordered.version)
        assertTrue(reordered.label(annotation).contains("[Read]"))
        val changed = snapshot(change("InvoiceService.kt", "newGuard()")).patch.readingOrder().single()
        assertTrue(changed.label(annotation).contains("[Unread]"))
        assertTrue(changed.label(annotation).contains("[Stale note]"))
        restored.annotate(changed, true, annotation.note, false)
        assertEquals(file.version, restored.annotations.single().noteVersion)
        val report = ReviewEngine(ReviewOptions(verify = false)).inspect(initial, restored, "",
            linkedSetOf(), emptySet(), { "" }) { prompt, data ->
            assertFalse((prompt + data).contains(annotation.note))
            result
        }
        val issue = report.findings.single()
        val draft = issue.copy(fix = "See https://fixture.internal.example/link").fixDraft(initial)
        assertTrue(draft.contains(issue.anchor.label) && draft.contains(issue.evidence) && draft.contains("checkPermission()"))
        assertFalse(draft.contains(annotation.note) || draft.contains("https://"))
        assertFalse(report.summary(initial, ReviewOptions(), report.findings).contains(annotation.note))
        restored.annotate(changed, false, "", true)
        assertTrue(restored.annotations.isEmpty())
    }
}
