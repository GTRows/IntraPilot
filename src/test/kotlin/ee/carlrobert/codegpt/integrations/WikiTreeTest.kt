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

    @Test fun managedSpacesAndRootsAreExplicit() {
        assertEquals(listOf("DOC","OPS"), grants().map { it.scope })
        assertEquals("DOC",grants(key = "DOC").single().scope)
        for (invalid in listOf(policy.replaceFirst("TREE","LINKS"), policy.replaceFirst("""["1"]""","""["4"]"""),
            policy.replaceFirst("""["9"]""","""["1"]"""), policy.replaceFirst("10.20.30.40","10.20.30.41"),
            policy.replaceFirst("synthetic-review-grant","other-synthetic-binding"), policy.replace("OPS","DOC"))) {
            assertThrows(Exception::class.java) { grants(invalid) }
        }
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
