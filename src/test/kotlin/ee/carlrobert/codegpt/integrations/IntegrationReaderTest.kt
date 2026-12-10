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
}
