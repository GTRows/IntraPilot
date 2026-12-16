package ee.carlrobert.codegpt.integrations

import ee.carlrobert.codegpt.integrations.IntegrationProvider.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

class IntegrationReaderTest {
    @Test
    fun bitbucketReadsOnlyTheSelectedPullRequestAndDiff() = runBlocking {
        val approval = approve(BITBUCKET, "TEAM/repo", "/bitbucket")
        val path = "/bitbucket/rest/api/1.0/projects/TEAM/repos/repo/pull-requests/7"
        val result = readChange(approval, "https://fixture.internal.example/bitbucket/projects/TEAM/repos/repo/pull-requests/7/overview",
            path, "$path.diff", "id", diffAccept = "text/plain")
        assertTrue(result.contains("Bitbucket, TEAM/repo"))
    }

    @Test
    fun githubEnterpriseReadsPullRequestAndDiffUsingSeparateMediaTypes() = runBlocking {
        val approval = approve(GITHUB, "team/repo")
        val path = "/api/v3/repos/team/repo/pulls/7"
        val result = readChange(approval, "https://fixture.internal.example/team/repo/pull/7/files",
            path, path, "number", "application/vnd.github+json", "application/vnd.github.diff")
        assertTrue(result.contains("GitHub, team/repo"))
    }

    @Test
    fun gitlabReadsNestedProjectMergeRequestAndRawDiff() = runBlocking {
        val approval = approve(GITLAB, "team/group/repo", "/gitlab")
        val path = "/gitlab/api/v4/projects/team%2Fgroup%2Frepo/merge_requests/7"
        val result = readChange(approval, "https://fixture.internal.example/gitlab/team/group/repo/-/merge_requests/7",
            path, "$path/raw_diffs", "iid", diffAccept = "text/plain")
        assertTrue(result.contains("GitLab, team/group/repo"))
    }

    @Test
    fun confluenceReadsAnApprovedPageAndConvertsItsBodyToPlainText() = runBlocking {
        val approval = approve(CONFLUENCE, "TEAM", "/wiki", pageIds = ""","pageIds":["42"]""")
        val plan = IntegrationReader.plan(approval, "https://fixture.internal.example/wiki/pages/viewpage.action?pageId=42")
        assertEquals("/wiki/rest/api/content/42", plan.requests.single().uri.rawPath)
        assertEquals("expand=space,body.storage", plan.requests.single().uri.rawQuery)
        val output = IntegrationReader.execute(approval, plan) {
            """{"id":"42","type":"page","space":{"key":"TEAM"},"title":"Runbook",
              "body":{"storage":{"value":"<p>Approved instructions</p><img src='https://example.invalid/a'>"}}}""".toByteArray()
        }
        assertTrue(output.contains("Runbook"))
        assertTrue(output.contains("Approved instructions"))
        assertFalse(output.contains("example.invalid"))
        assertThrows(Exception::class.java) { IntegrationReader.plan(approval, "43") }
        assertThrows(Exception::class.java) {
            runBlocking { IntegrationReader.execute(approval, plan) {
                """{"id":"42","type":"page","space":{"key":"OTHER"},"title":"Forbidden"}""".toByteArray()
            } }
        }
        Unit
    }

    @Test
    fun confluenceSearchIsSpaceScopedAndIgnoresUnrelatedResultsAndNextLinks() = runBlocking {
        val approval = approve(CONFLUENCE, "TEAM", "/wiki")
        val plan = IntegrationReader.plan(approval, "release notes", search = true)
        val calls = mutableListOf<IntegrationGet>()
        val output = IntegrationReader.execute(approval, plan) {
            calls.add(it)
            """{"results":[{"id":"42","type":"page","space":{"key":"TEAM"},"title":"Release"},
              {"id":"43","type":"page","space":{"key":"OTHER"},"title":"Outside"}],
              "_links":{"next":"https://example.invalid/next"}}""".toByteArray()
        }
        assertEquals("/wiki/rest/api/content/search", calls.single().uri.path)
        assertTrue(URLDecoder.decode(calls.single().uri.rawQuery, StandardCharsets.UTF_8)
            .contains("""cql=space = "TEAM" AND type = "page" AND text ~ "release notes""""))
        assertTrue(output.contains("Page 42: Release"))
        assertFalse(output.contains("Outside"))
        assertThrows(Exception::class.java) { IntegrationReader.plan(approval, """x" OR space = "OTHER""", search = true) }
        Unit
    }

    @Test
    fun allFourRequireSeparateEnabledApprovalAndRejectForeignHostsAndScopes() {
        for (provider in IntegrationProvider.entries) {
            val scope = if (provider == CONFLUENCE) "TEAM" else "team/repo"
            val approval = approve(provider, scope, "/service", pageIds =
                if (provider == CONFLUENCE) ""","pageIds":["42"]""" else "")
            assertEquals("10.20.30.40", approval.resolve("fixture.internal.example").single().hostAddress)
            assertThrows(Exception::class.java) { approval.resolve("example.invalid") }
            for (badLink in listOf("https://example.invalid/service/team/repo/pull/7",
                "https://fixture.internal.example:8443/service/team/repo/pull/7",
                "https://fixture.internal.example/service/other/repo/pull/7",
                "https://fixture.internal.example/service/team/repo/pull/7?redirect=other")) {
                assertThrows(Exception::class.java) { IntegrationReader.plan(approval, badLink) }
            }
            val valid = IntegrationConnection(true, "https://fixture.internal.example/service", scope)
            assertThrows(Exception::class.java) { IntegrationPolicy.parse(byteArrayOf(), provider, valid) }
            assertThrows(Exception::class.java) {
                approve(provider, scope, "/service", configured = valid.copy(enabled = false))
            }
            assertThrows(Exception::class.java) {
                approve(provider, scope, "/service", configured = valid.copy(scope = if (provider == CONFLUENCE) "OTHER" else "other/repo"))
            }
            assertThrows(Exception::class.java) {
                approve(provider, scope, "/service", address = "127.0.0.1")
            }
        }
    }

    @Test
    fun publicCloudHostsAndMalformedPathsAreRejected() {
        for (url in listOf("https://github.com", "https://api.github.com", "https://gitlab.com", "https://api.bitbucket.org",
            "https://example.atlassian.net/wiki", "http://fixture.internal.example", "https://fixture.internal.example/%2e%2e",
            "https://fixture.internal.example/path?x=1", "https://user@fixture.internal.example", "https://fixture.internal.example/a//b")) {
            assertThrows(Exception::class.java) { IntegrationPolicy.parseBase(url) }
        }
    }

    @Test
    fun oversizedResponsesAndMismatchedChangeIdsNeverReachTheDraft() = runBlocking {
        val approval = approve(GITHUB, "team/repo")
        val plan = IntegrationReader.plan(approval, "7")
        assertThrows(Exception::class.java) {
            runBlocking { IntegrationReader.execute(approval, plan) { ByteArray(256 * 1024 + 1) } }
        }
        var calls = 0
        assertThrows(Exception::class.java) {
            runBlocking { IntegrationReader.execute(approval, plan) {
                calls++
                """{"number":8,"title":"Wrong request"}""".toByteArray()
            } }
        }
        assertEquals(1, calls)
    }

    private val server = "https://fixture.internal.example/service"

    private fun local(kind: IntegrationProvider) = IntegrationPolicy.localApproval(
        kind, IntegrationConnection(true, server), "synthetic-binding"
    ) { listOf("10.20.30.40") }

    @Test
    fun localSetupRejectsMixedAddressesAndMissingBindings() {
        val connection = IntegrationConnection(true, server)
        for (addresses in listOf(emptyList(), listOf("10.0.0.1", "203.0.113.8"), listOf("127.0.0.1"))) {
            assertThrows(IntegrationIssue::class.java) {
                IntegrationPolicy.localApproval(BITBUCKET, connection, "synthetic-binding") { addresses }
            }
        }
        assertThrows(IntegrationIssue::class.java) {
            IntegrationPolicy.localApproval(CONFLUENCE, connection, null) { error("Unexpected DNS") }
        }
        for (kind in listOf(GITHUB, GITLAB)) assertThrows(Exception::class.java) { local(kind) }
        assertEquals(server, IntegrationPolicy.parseBase("HTTPS://FIXTURE.internal.example:443/service/").toString())
        assertThrows(Exception::class.java) { IntegrationPolicy.parseBase("https://203.0.113.8") }
    }

    @Test
    fun blankRepositoryUsesExactLinkOrSelectedRepository() {
        val approval = local(BITBUCKET)
        val link = "$server/projects/TEAM/repos/repo/pull-requests/7/diff"
        val target = IntegrationReader.resolveTarget(approval, link, "OTHER/project")
        assertEquals("TEAM/repo", target.scope)
        val plan = IntegrationReader.plan(target, link)
        assertEquals(plan, IntegrationReader.plan(IntegrationReader.resolveTarget(approval, "7", "TEAM/repo"), "7"))
        assertThrows(IntegrationIssue::class.java) { IntegrationReader.resolveTarget(approval, "7", null) }
        assertThrows(Exception::class.java) { IntegrationReader.plan(target, link.replace("fixture.", "other.")) }
        assertThrows(Exception::class.java) { IntegrationReader.resolveTarget(approval, "7", "TEAM/../repo") }
        val managed = approve(BITBUCKET, "TEAM/repo", "/service", configured = IntegrationConnection(true, server))
        assertEquals("TEAM/repo", managed.scope)
        assertThrows(Exception::class.java) { IntegrationReader.plan(managed, link.replace("TEAM", "OTHER")) }
        assertThrows(Exception::class.java) { IntegrationReader.repositoryRequest(managed, "") }
    }

    @Test
    fun discoveryUsesOnlyMatchingGitRemotesAndBoundedRepositoryNames() {
        val approval = local(BITBUCKET)
        val base = approval.base
        assertEquals("TEAM/repo", IntegrationReader.remoteRepository(base, "$server/scm/TEAM/repo.git"))
        assertEquals("TEAM/repo", IntegrationReader.remoteRepository(base, "ssh://git@fixture.internal.example:7999/TEAM/repo.git"))
        assertNull(IntegrationReader.remoteRepository(base, "$server/other/scm/TEAM/repo.git"))
        assertNull(IntegrationReader.remoteRepository(base, "https://other.example/service/scm/TEAM/repo.git"))
        assertEquals("$server/rest/api/1.0/repos?limit=25&name=demo+lib",
            IntegrationReader.repositoryRequest(approval, "demo lib").uri.toString())
        assertThrows(Exception::class.java) { IntegrationReader.repositoryRequest(approval, "x&limit=100") }
        val values = """{"values":[{"project":{"key":"TEAM"},"slug":"repo"},{"project":{"key":"TEAM"},"slug":"../repo"}]}"""
        assertEquals(listOf("TEAM/repo"), IntegrationReader.repositoryNames(values.toByteArray()))
        val saved = IntegrationConnection(true, server, readResource = false, readDiff = false, searchRepositories = true)
        assertTrue(saved.canBrowse(BITBUCKET))
        assertFalse(saved.copy(scope = "TEAM/repo").canBrowse(BITBUCKET))
        assertFalse(saved.copy(enabled = false).canBrowse(BITBUCKET))
        assertFalse(saved.allowsRead(BITBUCKET, false))
    }

    @Test
    fun detailsAndDiffUseOnlyTheSelectedRequest() = runBlocking {
        val target = IntegrationReader.resolveTarget(local(BITBUCKET), "7", "TEAM/repo")
        val connection = IntegrationConnection(true, server, readDiff = false)
        val details = IntegrationReader.plan(target, "7", connection = connection)
        assertTrue(details.requests.single().uri.path.endsWith("/pull-requests/7"))
        val result = IntegrationReader.execute(target, details) { """{"id":7,"title":"Summary"}""".toByteArray() }
        assertTrue(result.contains("Summary"))
        val diff = IntegrationReader.plan(target, "7", connection = connection.copy(readResource = false, readDiff = true))
        assertTrue(diff.requests.single().uri.path.endsWith("/pull-requests/7.diff"))
        assertTrue(IntegrationReader.execute(target, diff) { "diff --git a/file b/file".toByteArray() }.contains("diff --git"))
        assertThrows(Exception::class.java) {
            IntegrationReader.plan(target, "7", connection = connection.copy(readResource = false))
        }
        Unit
    }

    @Test
    fun confluenceWorksWithoutSpaceAndEnforcesPageAndSearchIndependently() = runBlocking {
        val approval = local(CONFLUENCE)
        val searchOnly = IntegrationConnection(true, server, readResource = false)
        val search = IntegrationReader.plan(approval, "notes", true, searchOnly)
        assertFalse(URLDecoder.decode(search.requests.single().uri.rawQuery, StandardCharsets.UTF_8).contains("space ="))
        val results = IntegrationReader.execute(approval, search) {
            """{"results":[{"type":"page","id":"7","space":{"key":"ONE"}},{"type":"page","id":"8","space":{"key":"TWO"}}]}""".toByteArray()
        }
        assertTrue(results.contains("Page 7") && results.contains("Page 8"))
        assertThrows(Exception::class.java) { IntegrationReader.plan(approval, "7", false, searchOnly) }
        assertThrows(Exception::class.java) {
            IntegrationReader.plan(approval, "notes", true, searchOnly.copy(readResource = true, searchSpace = false))
        }
        val page = IntegrationReader.plan(approval, "7")
        val body = """{"id":"7","type":"page","space":{"key":"ONE"},"body":{"storage":{"value":"<p>Text</p>"}}}"""
        assertTrue(IntegrationReader.execute(approval, page) { body.toByteArray() }.contains("Text"))
        val link = "$server/spaces/TWO/pages/7"
        val scoped = IntegrationReader.resolveTarget(approval, link, null)
        assertThrows(Exception::class.java) {
            runBlocking { IntegrationReader.execute(scoped, IntegrationReader.plan(scoped, link)) { body.toByteArray() } }
        }
        Unit
    }

    @Test
    fun reviewPostsUseOnlyExistingRepositoryRoutesAndApprovedFields() = runBlocking {
        val cases = listOf(
            Triple(BITBUCKET, "/rest/api/1.0/projects/TEAM/repos/repo/pull-requests", "comments"),
            Triple(GITHUB, "/api/v3/repos/TEAM/repo/pulls", "reviews"),
            Triple(GITLAB, "/api/v4/projects/TEAM%2Frepo/merge_requests", "notes")
        )
        for ((provider, root, suffix) in cases) {
            val connection = IntegrationConnection(true, "https://fixture.internal.example/scm", "TEAM/repo")
            val create = ReviewDraft(ReviewAction.CREATE, "", "Exact \"text\"\nNext", "Title", "feature/x", "develop")
            val plan = create.plan(provider, connection, emptyList())
            assertEquals(connection.baseUrl + root, plan.uri.toASCIIString())
            val payload = IntegrationPolicy.mapper.readTree(plan.json)
            assertEquals("Title", payload["title"].asText())
            assertEquals(create.text, (payload["body"] ?: payload["description"]).asText())
            when (provider) {
                BITBUCKET -> {
                    assertEquals("refs/heads/feature/x", payload.at("/fromRef/id").asText())
                    assertEquals("refs/heads/develop", payload.at("/toRef/id").asText())
                    assertEquals("TEAM", payload.at("/fromRef/repository/project/key").asText())
                    assertEquals("repo", payload.at("/toRef/repository/slug").asText())
                }
                GITHUB -> {
                    assertEquals("feature/x", payload["head"].asText())
                    assertEquals("develop", payload["base"].asText())
                }
                GITLAB -> {
                    assertEquals("feature/x", payload["source_branch"].asText())
                    assertEquals("develop", payload["target_branch"].asText())
                }
                else -> fail()
            }
            var sends = 0
            val result = plan.confirmAndSend({ _, details ->
                assertTrue(listOf(connection.baseUrl, connection.scope, create.title, create.source,
                    create.target, create.text).all { it in details })
                true
            }) {
                sends++
                """{"number":17,"iid":17,"id":39,"message":"untrusted"}""".toByteArray()
            }
            assertEquals(1, sends)
            assertEquals(if (provider == BITBUCKET) "Created #39 in TEAM/repo." else "Created #17 in TEAM/repo.", result)
            val comment = ReviewDraft(ReviewAction.COMMENT, "TEAM/repo", "Check bounds.", number = "17")
                .plan(provider, connection, emptyList())
            assertEquals(connection.baseUrl + root + "/17/$suffix", comment.uri.toASCIIString())
            val json = IntegrationPolicy.mapper.readTree(comment.json)
            assertEquals("Check bounds.", (json["body"] ?: json["text"]).asText())
            if (provider == GITHUB) assertEquals("COMMENT", json["event"].asText())
            val rejected = comment.confirmAndSend({ _, details ->
                assertTrue("#17" in details && details.endsWith("Check bounds."))
                false
            }) { error("Rejected request was sent") }
            assertTrue("Rejected" in rejected)
            assertTrue(runCatching {
                comment.confirmAndSend({ _, _ -> true }) { sends++; byteArrayOf() }
            }.exceptionOrNull() is IllegalStateException)
            assertEquals(1, sends)
            val fresh = ReviewDraft(ReviewAction.COMMENT, "", "Another note", number = "17")
                .plan(provider, connection, emptyList())
            assertEquals("Comment posted in TEAM/repo. Comment ID 9.", fresh.confirmAndSend({ _, _ -> true }) {
                """{"id":9}""".toByteArray()
            })
        }
    }

    @Test
    fun reviewRejectsAmbiguousRemotesUnsafeBranchesCommandsAndDisabledActions() {
        val empty = IntegrationConnection(true, "https://fixture.internal.example")
        val targets = listOf(ReviewTarget("TEAM/repo", "feature/x"), ReviewTarget("TEAM/other", "other"))
        val draft = ReviewDraft(ReviewAction.CREATE, "", "Details", "Title", "", "develop")
        assertThrows(Exception::class.java) { draft.plan(BITBUCKET, empty, targets) }
        val plan = draft.plan(BITBUCKET, empty, targets.take(1))
        assertTrue("Source: feature/x" in plan.preview)
        val scoped = empty.copy(scope = "TEAM/repo")
        for (other in listOf(draft.copy(source = "dev..bad"), draft.copy(source = "develop"),
            draft.copy(target = "feature/../../a"), draft.copy(repository = "OTHER/repo"),
            draft.copy(target = "refs/heads/main"), draft.copy(title = "Title\nTarget: hidden"),
            draft.copy(text = "a\u202eb"), draft.copy(number = "1"))) {
            assertThrows(Exception::class.java) { other.plan(BITBUCKET, scoped, targets) }
        }
        val note = ReviewDraft(ReviewAction.COMMENT, "", "Hello", number = "2")
        assertThrows(Exception::class.java) { note.copy(text = "Hello\n /merge").plan(GITLAB, scoped, targets) }
        assertThrows(Exception::class.java) { note.copy(number = "../7").plan(BITBUCKET, scoped, targets) }
        assertThrows(Exception::class.java) { note.plan(CONFLUENCE, scoped, targets) }
        assertThrows(Exception::class.java) { draft.plan(BITBUCKET, scoped.copy(askCreate = false), targets) }
        assertThrows(Exception::class.java) { note.plan(BITBUCKET, scoped.copy(askComment = false), targets) }
        assertThrows(Exception::class.java) { note.plan(BITBUCKET, scoped.copy(enabled = false), targets) }
    }

    @Test
    fun managedReviewRequiresExplicitGrantAndRejectsBindingAndPolicyChanges() {
        val connection = IntegrationConnection(true, "https://fixture.internal.example", "TEAM/repo")
        val plan = ReviewDraft(ReviewAction.COMMENT, "", "Note", number = "1").plan(GITHUB, connection, emptyList())
        fun grant(approval: ApprovedIntegration) =
            IntegrationPolicy.ReviewGrant(approval.credentialVersion, approval.digest)
        val old = approve(GITHUB, connection.scope)
        assertThrows(Exception::class.java) { grant(old).verify(plan, old) }
        val approved = approve(GITHUB, connection.scope, pageIds = ""","reviewActions":["COMMENT"]""")
        val granted = grant(approved)
        granted.verify(plan, approved)
        for (change in listOf(approved.copy(scope = "OTHER/repo"), approved.copy(digest = "new"),
            approved.copy(credentialVersion = "replacement"), approved.copy(reviewActions = setOf(ReviewAction.CREATE)))) {
            assertThrows(Exception::class.java) { granted.verify(plan, change) }
        }
        assertThrows(Exception::class.java) { approve(GITHUB, connection.scope, pageIds = ""","reviewActions":["MERGE"]""") }
    }

    @Test
    fun cancelledReviewNeverSendsAndUnknownDeliveryDoesNotRetry() = runBlocking {
        val connection = IntegrationConnection(true, "https://fixture.internal.example", "TEAM/repo")
        val plan = ReviewDraft(ReviewAction.COMMENT, "", "Note", number = "1").plan(BITBUCKET, connection, emptyList())
        var posts = 0
        val cancelled = runCatching {
            kotlinx.coroutines.coroutineScope {
                plan.confirmAndSend({ _, _ ->
                    coroutineContext[kotlinx.coroutines.Job]!!.cancel()
                    true
                }) { posts++; byteArrayOf() }
            }
        }
        assertTrue(cancelled.exceptionOrNull() is kotlinx.coroutines.CancellationException)
        assertEquals(0, posts)
        val failed = runCatching {
            val fresh = ReviewDraft(ReviewAction.COMMENT, "", "Note", number = "1")
                .plan(BITBUCKET, connection, emptyList())
            fresh.confirmAndSend({ _, _ -> true }) { posts++; """{"id":"bad"}""".toByteArray() }
        }
        assertTrue(failed.isFailure)
        assertEquals(1, posts)
    }

    private suspend fun readChange(
        approval: ApprovedIntegration, link: String, metadataPath: String, diffPath: String, idField: String,
        metadataAccept: String = "application/json", diffAccept: String
    ): String {
        val calls = mutableListOf<IntegrationGet>()
        val plan = IntegrationReader.plan(approval, link)
        val output = IntegrationReader.execute(approval, plan) {
            calls.add(it)
            if (calls.size == 1) {
                """{"$idField":7,"title":"Synthetic change","body":"Description","description":"Description",
                   "state":"open","diff_url":"https://example.invalid/diff"}""".toByteArray()
            } else "diff --git a/file b/file\n+fixture line\n".toByteArray()
        }
        assertEquals(listOf(metadataPath, diffPath), calls.map { it.uri.rawPath })
        assertEquals(listOf(metadataAccept, diffAccept), calls.map { it.accept })
        assertTrue(calls.all { it.uri.host == "fixture.internal.example" })
        assertTrue(output.contains("Synthetic change") && output.contains("+fixture line"))
        assertFalse(output.contains("example.invalid"))
        return output
    }

    @Test
    fun agentSearchRespectsSpacePageAndReadPermissions() = runBlocking {
        val approval = approve(CONFLUENCE, "TEAM", "/wiki", pageIds = ""","pageIds":["42"]""")
        val connection = IntegrationConnection(true, scope = "TEAM")
        val calls = mutableListOf<String>()
        suspend fun fetch(get: IntegrationGet): ByteArray {
            calls.add(get.uri.path)
            return when (get.uri.path) {
                "/wiki/rest/api/content/search" -> """{"results":[{"type":"page","id":"42","space":{"key":"TEAM"},"title":"Guide"},{"type":"page","id":"44","space":{"key":"TEAM"},"title":"Other"},{"type":"page","id":"54","space":{"key":"OTHER"},"title":"Excluded"}]}"""
                "/wiki/rest/api/content/42" -> """{"type":"page","id":"42","space":{"key":"TEAM"},"title":"Guide","body":{"storage":{"value":"<p>Reference content</p>"}}}"""
                else -> error("Unexpected route")
            }.toByteArray()
        }
        val result = IntegrationReader.searchResults(approval, connection, "guide", "", ::fetch)
        assertTrue(result.contains("Reference content") && !result.contains("Excluded"))
        assertEquals(2, calls.size)
        val limited = IntegrationReader.searchResults(approval, connection.copy(readResource = false), "guide", "", ::fetch)
        assertFalse(limited.contains("Reference content"))
        assertEquals(3, calls.size)
        assertFalse(connection.copy(searchSpace = false).allowsAgentSearch(CONFLUENCE))
        assertFalse(connection.copy(enabled = false).allowsAgentSearch(CONFLUENCE))
        assertFalse(IntegrationReader.validTerms("x OR \"y\""))
    }

    @Test
    fun agentBitbucketSearchStaysWithinRepositoryAndNeverRequestsDiff() = runBlocking {
        val approval = approve(BITBUCKET, "TEAM/repo")
        val connection = IntegrationConnection(true, scope = approval.scope, searchRepositories = true)
        val result = IntegrationReader.searchResults(approval, connection, "guide", "") { request ->
            assertEquals("/rest/api/1.0/projects/TEAM/repos/repo/pull-requests", request.uri.path)
            """{"values":[{"id":8,"title":"Guide update","toRef":{"repository":{"slug":"repo","project":{"key":"TEAM"}}}},{"id":9,"title":"guide leaked","toRef":{"repository":{"slug":"other","project":{"key":"TEAM"}}}}]}""".toByteArray()
        }
        assertTrue(result.contains("PR 8") && !result.contains("leaked"))
        assertFalse(connection.copy(searchRepositories = false).allowsAgentSearch(BITBUCKET))
        assertFalse(connection.copy(readResource = false).allowsAgentSearch(BITBUCKET))
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { IntegrationReader.searchResults(approval, connection, "guide", "OTHER/repo") { error("unexpected call") } }
        }
        val repos = IntegrationReader.searchResults(approval.copy(scope = "", local = true),
            connection.copy(scope = "", readResource = false), "repo", "") { request ->
            assertEquals("/rest/api/1.0/repos", request.uri.path)
            assertEquals("limit=25&name=repo", request.uri.query)
            """{"values":[{"slug":"repo","project":{"key":"TEAM"}}]}""".toByteArray()
        }
        assertTrue(repos.contains("TEAM/repo"))
    }

    private fun approve(
        provider: IntegrationProvider, scope: String, context: String = "", pageIds: String = "",
        address: String = "10.20.30.40", configured: IntegrationConnection? = null
    ): ApprovedIntegration {
        val base = "https://fixture.internal.example$context"
        val bytes = """
            {"version":1,"integrations":[{"provider":"${provider.name}","baseUrl":"$base","scope":"$scope",
             "addresses":["$address"],"credentialVersion":"synthetic-credential-binding"$pageIds}]}
        """.trimIndent().toByteArray()
        return IntegrationPolicy.parse(bytes, provider, configured ?: IntegrationConnection(true, base, scope))
    }

    private val reviewUrl = "https://fixture.internal.example/projects/TEAM/repos/repo/pull-requests/7"
    private val syntheticPatch = """
        diff --git a/src/Sample.java b/src/Sample.java
        --- a/src/Sample.java
        +++ b/src/Sample.java
        @@ -41,3 +41,3 @@
         before
        -guard();
        +run();
         after
    """.trimIndent()

    private fun fixtureReview() = PrSnapshot(
        IntegrationConnection(true, "https://fixture.internal.example", "TEAM/repo"),
        "TEAM/repo", "7", "a".repeat(40), "b".repeat(40), "Example", syntheticPatch, "test", ""
    )

    private val syntheticResult = """{"findings":[{"id":2,"severity":"HIGH","title":"Missing guard","impact":"Invalid input fails","evidence":"Caller permits null","fix":"Restore guard","category":"Reliability","prior":""}],"fixed":[],"tests":["Null input"]}"""

    @Test
    fun reviewCommandsCheckScopeAndCheckHeadAroundDiff() = runBlocking {
        val snapshot = fixtureReview()
        val approval = approve(BITBUCKET, "TEAM/repo")
        assertNull(ReviewCommand.parse("/other $reviewUrl"))
        assertTrue(ReviewCommand.parse("/re-review $reviewUrl")!!.repeat)
        assertThrows(ReviewProblem::class.java) { ReviewCommand.parse("/review-pr http://invalid.example") }
        var fetches = 0
        suspend fun load(url: String, connection: IntegrationConnection, changed: Boolean) =
            PrSnapshot.load(url, connection, approval) { req ->
                fetches++
                assertEquals("fixture.internal.example", req.uri.host)
                val head = if (changed && fetches == 3) "c".repeat(40) else snapshot.head
                val target = snapshot.target
                if (req.uri.path.endsWith(".diff")) syntheticPatch.toByteArray()
                else """{"id":7,"state":"OPEN","fromRef":{"latestCommit":"$head"},"toRef":{"latestCommit":"$target"}}""".toByteArray()
            }
        assertTrue(runCatching { load(reviewUrl, snapshot.connection.copy(readDiff = false), false) }.isFailure)
        assertTrue(runCatching { load(reviewUrl.replace("TEAM", "OTHER"), snapshot.connection, false) }.isFailure)
        assertTrue(runCatching { load(reviewUrl.replace("fixture", "other"), snapshot.connection, false) }.isFailure)
        assertEquals(0, fetches)
        assertTrue(runCatching { load(reviewUrl, snapshot.connection, true) }.exceptionOrNull() is ReviewProblem)
        fetches = 0
        assertEquals(syntheticPatch, load(reviewUrl, snapshot.connection, false).raw)
        assertEquals(3, fetches)
    }

    @Test
    fun reviewAnchorsOnlyActualChangedLinesAndSummaryHasNoAnchor() = runBlocking<Unit> {
        val snapshot = fixtureReview()
        val part = snapshot.patch.parts.single()
        assertEquals(listOf(42, 42), part.lines.values.map { it.line })
        val finding = decodeReview(syntheticResult, part, emptyList()).findings.single()
        assertTrue(snapshot.patchFor(finding.anchor).second > 0)
        assertThrows(IllegalArgumentException::class.java) {
            decodeReview(syntheticResult.replace("\"id\":2", "\"id\":42"), part, emptyList())
        }
        assertThrows(IllegalArgumentException::class.java) { snapshot.plan("Comment", finding.anchor.copy(line = 43)) }
        val plan = snapshot.plan("Comment", finding.anchor)
        assertTrue(plan.preview.contains("src/Sample.java:42 (+)"))
        val anchor = IntegrationPolicy.mapper.readTree(plan.json).path("anchor")
        assertEquals("ADDED", anchor.path("lineType").asText())
        assertEquals("TO", anchor.path("fileType").asText())
        assertEquals(42, anchor.path("line").intValue())
        assertTrue(snapshot.plan("Old", part.lines[1]).json.contains("REMOVED"))
        assertFalse(snapshot.plan("Summary", null).json.contains("anchor"))
        var sent = 0
        plan.confirmAndSend({ _, _ -> false }) { sent++; byteArrayOf() }
        assertTrue(runCatching {
            snapshot.plan("Note", finding.anchor).confirmAndSend({ _, _ -> true }) {
                snapshot.checkCurrent(snapshot.copy(head = "d".repeat(40)))
                sent++
                byteArrayOf()
            }
        }.isFailure)
        assertEquals(0, sent)
        assertThrows(IllegalArgumentException::class.java) {
            snapshot.copy(connection = snapshot.connection.copy(askComment = false)).plan("Test", finding.anchor)
        }
    }

    @Test
    fun reviewerHandlesLargePatchesMissingHunksAndUnsafePaths() {
        val raw = (1..20).joinToString("\n") { syntheticPatch.replace("Sample", "Sample$it") }
        val parts = ReviewPatch.parse(raw)
        assertEquals(16, parts.parts.size)
        assertEquals(4, parts.omitted)
        assertTrue(parts.parts.last().path.contains("Sample16"))
        assertThrows(ReviewProblem::class.java) { ReviewPatch.parse(syntheticPatch.replace("src/", "../")) }
        assertThrows(ReviewProblem::class.java) { ReviewPatch.parse(syntheticPatch.substringBefore(" after")) }
        assertThrows(ReviewProblem::class.java) { ReviewPatch.parse("binary") }
        assertThrows(ReviewProblem::class.java) { ReviewPatch.parse(syntheticPatch + "\n\n+unmapped") }
        val large = syntheticPatch.replace("+run();", (1..500).joinToString("\n") {
            "+runWithSyntheticArguments(longArgument, anotherArgument, $it);"
        }).replace("+41,3", "+41,502")
        assertTrue(large.length > 24000)
        val divided = ReviewPatch.parse(large)
        assertEquals(0, divided.omitted)
        assertEquals(501, divided.parts.sumOf { it.lines.size })
        assertEquals(541, divided.parts.last().lines.values.last().line)
    }

    @Test
    fun reviewUsesRelevantLocalKnowledgeOnly() {
        val index = "[Controller](rules/controller.md)\n[Data](persistence.md)\n[Controller](../outside.md)\n" +
            "[Controller](https://unapproved.invalid/a.md)\n[Controller](/root.md)"
        assertEquals(listOf("rules/controller.md"), knowledgeLinks(index, "src/OrderController.java"))
        assertThrows(IllegalArgumentException::class.java) { ReviewOptions(knowledge = "../unsafe").validate() }
        val options = ReviewOptions(knowledge = "docs/knowledge")
        val mapper = IntegrationPolicy.mapper
        assertEquals(options, mapper.readValue(mapper.writeValueAsBytes(options), ReviewOptions::class.java))
        assertEquals("{fix}", renderReview("{title}", mapOf("title" to "{fix}", "fix" to "wrong")))
    }

    @Test
    fun reviewVerifiesFindingsAndRechecksPreviousIssuesWithoutReposting() = runBlocking {
        val snapshot = fixtureReview()
        val options = ReviewOptions()
        var calls = 0
        suspend fun inspect(previous: ReviewBaseline, response: String) =
            ReviewEngine(options).inspect(snapshot, previous, "", linkedSetOf(), emptySet(),
                { "Local caller sample" }) { _, request ->
                calls++
                assertTrue("Local caller sample" in request)
                assertFalse(snapshot.connection.baseUrl in request)
                response
            }
        val first = inspect(ReviewBaseline(), syntheticResult)
        assertEquals(2, calls)
        val issue = first.findings.single()
        val key = issue.postKey()
        val saved = first.saved(snapshot.head, listOf(key))
        val mapper = IntegrationPolicy.mapper
        assertEquals(saved, mapper.readValue(mapper.writeValueAsBytes(saved), ReviewBaseline::class.java))
        val linked = inspect(saved, syntheticResult.replace("\"prior\":\"\"", "\"prior\":\"$key\""))
        assertTrue(linked.findings.single().postKey() in saved.sent)
        assertTrue(linked.unresolved.isEmpty())
        val missing = inspect(saved, """{"findings":[],"fixed":[],"tests":[]}""")
        assertEquals(key, missing.unresolved.single().key)
        assertTrue(missing.summary(snapshot, options, emptyList()).contains("Incomplete review"))
        val resolved = inspect(saved, """{"findings":[],"fixed":[{"prior":"$key","evidence":"Guard restored"}],"tests":[]}""")
        assertEquals("Guard restored", resolved.fixed[key])
        assertTrue(resolved.saved(snapshot.head, saved.sent).issues.isEmpty())
        assertTrue(first.summary(snapshot, options, first.findings).contains("Changes requested"))
    }

    @Test
    fun reviewerRejectsHallucinatedResultsAndPropagatesCancellation() = runBlocking {
        val snapshot = fixtureReview()
        suspend fun attempt(answer: () -> String) = runCatching {
            ReviewEngine(ReviewOptions()).inspect(snapshot, ReviewBaseline(), "", mutableSetOf(),
                emptySet(), { "" }) { _, _ -> answer() }
        }.exceptionOrNull()
        assertTrue(attempt { """{"findings":[{"id":999}]}""" } is ReviewProblem)
        assertTrue(attempt { throw kotlinx.coroutines.CancellationException() } is kotlinx.coroutines.CancellationException)
    }

    @Test
    fun reviewPreservesPriorIdentityAfterLineMovement() = runBlocking {
        val snapshot = fixtureReview()
        val original = decodeReview(syntheticResult, snapshot.patch.parts.single(), emptyList()).findings.single()
        val old = ReviewBaseline(snapshot.head, mutableListOf(SavedIssue(original.key, original.anchor.path, 42, original.title)))
        val moved = snapshot.copy(raw = syntheticPatch.replace("+41,3", "+91,3"))
        val compared = ReviewEngine(ReviewOptions(verify = false)).inspect(
            moved, old, "", linkedSetOf(), emptySet(), { "" }) { _, _ -> syntheticResult }
        assertEquals(92, compared.findings.single().anchor.line)
        assertEquals(original.key, compared.findings.single().postKey())
        assertTrue(compared.unresolved.isEmpty())
    }

    @Test
    fun reviewPartialResponsesKeepUsefulFindings() = runBlocking {
        val snapshot = fixtureReview().copy(raw = syntheticPatch + "\n" + syntheticPatch.replace("Sample", "Another"))
        var calls = 0
        val result = ReviewEngine(ReviewOptions(verify = false)).inspect(
            snapshot, ReviewBaseline(), "", linkedSetOf(), emptySet(), { "" }) { _, _ ->
            if (++calls == 1) syntheticResult else "invalid"
        }
        assertEquals(1, result.completed)
        assertEquals("src/Sample.java", result.findings.single().anchor.path)
        assertTrue(result.notes.isNotEmpty())
    }
}
