package ee.carlrobert.codegpt.integrations

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class AutoReviewTest {
    private val mapper = IntegrationPolicy.mapper
    private val policy = InboxGrant("demo", automatic = true, decisions = true)
    private val connection = IntegrationConnection(true, "https://review.invalid", "DEMO/api")
    private val diff = """
        diff --git a/A.java b/A.java
        --- a/A.java
        +++ b/A.java
        @@ -1 +1 @@
        -old
        +new
    """.trimIndent() + "\n"
    private val snap = PrSnapshot(connection, "DEMO/api", "19", "a".repeat(40), "b".repeat(40), "", diff, "binding", "policy")
    private val auto = ReviewOptions(mode = ReviewMode.FULL_AUTO)
    private val report = ReviewReport(emptyList(), emptyMap(), emptyList(), emptyList(), 1, emptyList(), emptySet())
    private val issue = Issue(ChangeLine("A.java", 1, true), Severity.HIGH, "Failure", "Impact", "Line", "Check",
        "logic", strength = EvidenceStrength.CORROBORATED)
    private val pr = """{"id":19,"state":"OPEN","draft":false,"author":{"user":{"slug":"other"}},
        "reviewers":[{"user":{"slug":"demo","name":"demo"},"status":"UNAPPROVED","approved":false}],
        "fromRef":{"latestCommit":"HEAD"},"toRef":{"latestCommit":"BASE"}}"""
        .replace("HEAD",snap.head).replace("BASE",snap.target)
    private fun match(json: String) = assigned(mapper.readTree(json), policy)
    @Test fun onlyOpenAssignedPullRequestsWithBothRevisions() {
        val original = requireNotNull(match(pr))
        assertEquals("19", original.number)
        assertNull(match(pr.replace("demo", "outsider")))
        assertNull(match(pr.replace("other", "demo")))
        assertNull(match(pr.replace("OPEN", "MERGED")))
        assertNull(match(pr.replace("draft\":false","draft\":true")))
        assertNull(match(pr.replace(snap.head, "abc")))
        assertNotEquals(original, match(pr.replace(snap.target, "c".repeat(40))))
        assertFalse(requireNotNull(match(pr.replace("UNAPPROVED","NEEDS_WORK"))).undecided)
        assertNotEquals(match(pr.replace("UNAPPROVED","NEEDS_WORK")), match(pr.replace("UNAPPROVED","APPROVED")))
    }
    @Test fun explicitFullAutoOnlyAndFailClosed() {
        fun plan(r: ReviewReport = report, o: ReviewOptions = auto, grant: InboxGrant = policy,
                 sent: List<String> = emptyList(), free: Boolean = true) = autoPlan(snap, r, o, grant, sent, free)
        assertEquals("APPROVED", plan().decision)
        assertTrue(plan(o = ReviewOptions()).empty)
        assertTrue(plan(o = auto.copy(mode = ReviewMode.PREVIEW)).empty)
        assertTrue(plan(grant = policy.copy(automatic = false)).empty)
        assertTrue(plan(report.copy(notes = listOf("Partial"))).empty)
        assertTrue(plan(report.copy(completed = 0)).empty)
        assertTrue(plan(o = auto.copy(verify = false)).empty)
        assertTrue(plan(free = false).empty)
        assertNull(plan(grant = policy.copy(decisions = false)).decision)
        val high = report.copy(findings = listOf(issue))
        val result = plan(high)
        assertEquals("NEEDS_WORK", result.decision)
        assertEquals(2, result.comments.size)
        assertTrue(plan(high, sent = result.comments.map { it.key }).comments.isEmpty())
        assertTrue(plan(high.copy(findings = listOf(issue.copy(strength = EvidenceStrength.DIRECT)))).empty)
        assertTrue(plan(high, o = auto.copy(levels = listOf("LOW"))).empty)
        assertNull(plan(high.copy(findings = listOf(issue.copy(level = Severity.MEDIUM)))).decision)
        assertTrue(plan(report.copy(criteria = listOf(RequirementEvidence("a", Acceptance.UNVERIFIED, null, "")))).empty)
    }
    @Test fun fullAutoRequiresIndependentCleanReviewAndRejectsDisagreement() = runBlocking {
        var calls = 0
        val clean = """{"findings":[],"tests":[],"criteria":[],"fixed":[]}"""
        val result = ReviewEngine(auto).inspect(snap, ReviewBaseline(), "", linkedSetOf(), emptySet(), { "" }) { _, _ ->
            calls++
            clean
        }
        assertEquals(2, calls)
        assertTrue(result.notes.isEmpty())
        calls = 0
        val disputed = ReviewEngine(auto).inspect(snap, ReviewBaseline(), "", linkedSetOf(), emptySet(), { "" }) { _, _ ->
            if (++calls == 1) """{"findings":[{"id":1,"severity":"HIGH","title":"Bug","impact":"bad","fix":"fix","category":"logic","evidence":"line"}],"tests":[],"fixed":[]}""" else clean
        }
        assertTrue(disputed.notes.isNotEmpty())
    }
    @Test fun settingsMigrationAndExclusions() {
        assertEquals(ReviewMode.OFF, mapper.readValue("{}", ReviewOptions::class.java).mode)
        val restored = mapper.readValue(mapper.writeValueAsString(auto.copy(exclusions = "vendor/, *.lock")), ReviewOptions::class.java)
        assertTrue(restored.ignored("vendor/src/test.java"))
        assertTrue(restored.ignored("src/yarn.lock"))
        assertFalse(restored.ignored("src/vendor.java"))
        assertEquals(ReviewMode.FULL_AUTO, restored.mode)
    }

    private val bytes get() = """{"version":1,"integrations":[{"provider":"BITBUCKET","scope":"DEMO/api",
        "baseUrl":"https://review.invalid","credentialVersion":"synthetic-review-grant",
        "addresses":["10.20.30.40"],"reviewActions":["COMMENT"],
        "reviewInbox":{"user":"demo","automatic":true,"decisions":true}}]}""".toByteArray()

    @Test fun grantRequiredSeparatelyAndBoundToRepositoryAndAccount() {
        assertEquals(policy, IntegrationPolicy.inboxes(connection, bytes).single().inbox)
        assertThrows(Exception::class.java) { IntegrationPolicy.inboxes(connection.copy(scope = "DEMO/other"), bytes) }
        assertThrows(Exception::class.java) { IntegrationPolicy.inboxes(connection.copy(readDiff = false), bytes) }
        for (bad in listOf(bytes.decodeToString().replace("demo", "demo/other"),
            bytes.decodeToString().replace("true", "1"), bytes.decodeToString().replace("decisions", "all"))) {
            assertThrows(Exception::class.java) { IntegrationPolicy.inboxes(connection, bad.toByteArray()) }
        }
        val entry = mapper.readTree(bytes).path("integrations").first()
        (entry as com.fasterxml.jackson.databind.node.ObjectNode).remove("reviewInbox")
        val legacy = mapper.writeValueAsBytes(mapOf("version" to 1, "integrations" to listOf(entry)))
        assertNull(IntegrationPolicy.parse(legacy, IntegrationProvider.BITBUCKET, connection).inbox)
        assertThrows(Exception::class.java) { IntegrationPolicy.inboxes(connection, legacy) }
    }

    private inner class Fixture {
        val writes = mutableListOf<String>()
        val pending = mutableSetOf<String>()
        val finished = mutableSetOf<String>()
        var current = pr
        var timeout = false
        var discussion = ""
        val api = InboxApi(connection, IntegrationPolicy.inboxes(connection, bytes).single()) { req, method, body ->
            val path = req.uri.path
            require(path.startsWith("/rest/api/1.0/projects/DEMO/repos/api/pull-requests"))
            if (method != "GET") writes.add(method)
            when {
                method == "PUT" -> {
                    require(path.endsWith("/19/participants/demo"))
                    val result = mapper.readTree(body)
                    require(result.path("status").asText() == "NEEDS_WORK" && result.path("lastReviewedCommit").asText() == snap.head)
                    """{"user":{"slug":"demo"},"status":"NEEDS_WORK","lastReviewedCommit":"""" + snap.head + "\"}"
                }
                method == "POST" -> {
                    if (timeout) error("Ambiguous result")
                    require(path.endsWith("/19/comments"))
                    """{"id":11}"""
                }
                path.endsWith("/activities") -> """{"values":[$discussion],"isLastPage":true}"""
                path.endsWith(".diff") -> diff
                path.endsWith("/19") -> current
                req.uri.query.endsWith("start=0") -> """{"values":[],"isLastPage":false,"nextPageStart":50}"""
                else -> """{"values":[$current,$current],"isLastPage":true}"""
            }.toByteArray()
        }
        suspend fun post(): Boolean {
            val item = requireNotNull(match(pr))
            val snapshot = api.snapshot(item)
            val plan = autoPlan(snapshot, report.copy(findings = listOf(issue)), auto, policy, emptyList(), true)
            return api.publish(item, snapshot, plan, true, {
                check(it !in pending)
                it !in finished && pending.add(it)
            }, { pending.remove(it); finished.add(it) })
        }
    }

    @Test fun paginatedInboxPublishesOnceAndSkipsExistingDiscussion() = runBlocking {
        val fixture = Fixture()
        assertEquals(listOf(match(pr)), fixture.api.list())
        assertTrue(fixture.post())
        assertFalse(fixture.post())
        assertEquals(listOf("POST","POST","PUT"), fixture.writes)
        assertEquals(3, fixture.finished.size)
        val existing = Fixture()
        existing.discussion = """{"comment":{"id":1},"commentAnchor":{"path":"A.java","line":1}}"""
        existing.post()
        assertEquals(listOf("POST","PUT"), existing.writes)
    }

    @Test fun staleReviewOrLostAssignmentNeverPublishesAndTimeoutIsNotReplayed() = runBlocking {
        val item = requireNotNull(match(pr))
        val fixture = Fixture()
        val loaded = fixture.api.snapshot(item)
        for (change in listOf(pr.replace("demo","outside"),pr.replace(snap.head,"d".repeat(40)),
            pr.replace("OPEN","DECLINED"),pr.replace(snap.target,"c".repeat(40)),pr.replace("UNAPPROVED","APPROVED"))) {
            fixture.current = change
            assertTrue(runCatching {
                fixture.api.publish(item, loaded, Publication(decision = "APPROVED"), true, { true }, {})
            }.isFailure)
            assertTrue(fixture.writes.isEmpty())
        }
        fixture.current = pr
        fixture.timeout = true
        repeat(2) { assertTrue(runCatching { fixture.post() }.isFailure) }
        assertEquals(listOf("POST"), fixture.writes)
        assertEquals(1, fixture.pending.size)
    }

    @Test fun checkpointsAndPendingDeliveriesSurviveReopenWithoutSource() {
        val store = ReviewStore()
        val original = requireNotNull(match(pr))
        val digest = original.stamp("approved")
        store.complete("one", digest)
        assertTrue(store.reserve("pending"))
        assertTrue(store.reserve("delivered"))
        store.delivered("delivered")
        store.dismiss("revision", true)
        val restored = ReviewStore()
        restored.loadState(store.state)
        assertEquals(digest, restored.completed("one"))
        assertFalse(restored.reviewed("one"))
        assertNull(restored.completed("two"))
        assertNotEquals(digest, original.stamp("other"))
        assertNotEquals(digest, original.copy(target = "d".repeat(40)).stamp("approved"))
        assertNotEquals(digest, original.copy(head = "c".repeat(40)).stamp("approved"))
        assertFalse(restored.reserve("pending"))
        assertTrue(restored.pending("pend"))
        assertFalse(restored.pending("deliv"))
        assertEquals("pending", restored.delivery("pending"))
        restored.retry("one", digest)
        assertTrue(restored.retried("one", digest))
        assertFalse(restored.retried("one", "different"))
        assertEquals("sent", restored.delivery("delivered"))
        assertTrue(restored.dismissed("revision"))
        assertFalse(restored.dismissed("another"))
        restored.complete("one", digest, true)
        assertTrue(restored.reviewed("one"))
    }

    @Test fun exclusionCannotYieldCleanApproval() = runBlocking {
        val large = snap.copy(raw = diff + diff.replace("A.java", "B.java"))
        val rules = auto.copy(exclusions = "A.java")
        val report = ReviewEngine(rules).inspect(large, ReviewBaseline(), "", linkedSetOf(), emptySet(), {
            assertEquals("B.java", it.path)
            ""
        }) { _, data ->
            assertFalse("A.java" in data)
            """{"findings":[],"tests":[],"fixed":[]}"""
        }
        assertTrue(report.notes.isNotEmpty())
        assertTrue(autoPlan(large, report, rules, policy, emptyList(), true).empty)
    }
}
