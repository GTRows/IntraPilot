package ee.carlrobert.codegpt.integrations

import com.fasterxml.jackson.databind.JsonNode
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.jsoup.Jsoup
import java.net.URI
import java.util.UUID

internal data class ResearchResult(val status: String, val evidence: String = "")

internal class WikiResearch(
    private val options: WikiOptions,
    private val binding: WikiBinding,
    private val fetch: suspend (ApprovedIntegration, IntegrationGet, WikiRoute?) -> ByteArray
) {
    private data class Page(val grant: ApprovedIntegration, val id: String, val route: WikiRoute,
                            val depth: Int, var version: Int, val path: Set<String>)
    private data class Cursor(val query: String, val space: Int, val offset: Int, val parent: String = "")
    private val pages = mutableMapOf<String, Page>()
    private val ids = mutableSetOf<String>()
    private val issued = mutableMapOf<String, String>()
    private val cursors = mutableMapOf<String, Cursor>()
    private val listings = mutableMapOf<String, Int>()
    private val handles = mutableListOf<String>()
    private val attempts = mutableMapOf<List<Any>, Int>()
    val coverage = WikiCoverage()
    private fun invalid(): Nothing = throw WikiScopeProblem(WikiGap.INVALID_HANDLE.report(), WikiGap.INVALID_HANDLE)
    private var calls = 0
    private var bytes = 0

    private fun handle() = UUID.randomUUID().toString()
    private fun cursor(next: Cursor): String {
        if (next.offset !in 0..100000) return "PARTIAL pagination limit."
        val key = handle()
        cursors[key] = next
        return "next=$key"
    }

    private suspend fun load(grant: ApprovedIntegration, path: String, route: WikiRoute? = null): JsonNode {
        currentCoroutineContext().ensureActive()
        if (calls >= options.maxCalls || bytes > 32 * 1024 * 1024 - 1536 * 1024)
            throw WikiScopeProblem("PARTIAL request or byte budget reached. Report remaining work.", WikiGap.LIMIT)
        val uri = URI(grant.base.toASCIIString() + "/rest/api/content/" + path)
        coverage.before(path, grant.scope, route)
        calls++
        val data = try {
            fetch(grant, IntegrationGet(uri), route)
        } catch (failure: Exception) {
            coverage.failed(path, WikiGap.classify(failure), grant.scope)
            throw failure
        }
        currentCoroutineContext().ensureActive()
        require(data.size <= 1536 * 1024)
        bytes += data.size
        return requireNotNull(IntegrationPolicy.mapper.readTree(data))
    }

    fun accepts(action: String, ref: String, offset: Int): Boolean {
        if (offset < 0 || offset != 0 && action !in setOf("handles", "section")) return false
        val next = cursors[ref]
        return when (action) {
            "handles" -> ref.isEmpty() && offset in handles.indices
            "search" -> ref.isEmpty() || next?.parent == ""
            "page", "section" -> ref in pages
            "children" -> ref in pages || next?.parent in pages
            else -> false
        }
    }

    suspend fun checked(action: String, query: String, ref: String, offset: Int): ResearchResult =
        try {
            request(action, query, ref, offset)
        } catch (failure: Exception) {
            val gap = WikiGap.classify(failure)
            val hint = (failure as? WikiScopeProblem)?.reason?.takeUnless { it == gap.report() }.orEmpty()
            ResearchResult("${gap.report()} $hint ${coverage.report()}")
        }

    suspend fun request(action: String, query: String, ref: String, offset: Int): ResearchResult {
        require(options.interactive() && binding.digest == options.binding && binding.connection.readResource &&
            binding.connection.enabled && binding.connection.searchSpace)
        binding.grants.forEach(options::verify)
        require(offset >= 0 && (action in setOf("section", "handles") || offset == 0))
        if (!accepts(action, ref, offset)) invalid()
        val key = listOf(action, query.lowercase(), ref, offset)
        if ((attempts[key] ?: 0) >= 2) throw WikiScopeProblem("Repeated request stopped. Use an issued next handle or report gaps.", WikiGap.LIMIT)
        if (attempts.size >= 512) throw WikiScopeProblem("Action limit reached. Report remaining work.", WikiGap.LIMIT)
        attempts[key] = (attempts[key] ?: 0) + 1
        val result = when (action) {
            "handles" -> {
                if (query.isNotEmpty() || ref.isNotEmpty() || offset !in handles.indices) invalid()
                val end = minOf(offset + 25, handles.size)
                ResearchResult("Known handles [$offset,$end)/${handles.size}.", handles.subList(offset, end).joinToString("\n"))
            }
            "search" -> {
                val next = if (ref.isEmpty()) {
                    require(IntegrationReader.validTerms(query))
                    Cursor(query, 0, 0)
                } else {
                    require(query.isEmpty())
                    cursors[ref]?.takeIf { it.parent.isEmpty() } ?: invalid()
                }
                search(next)
            }
            "page", "section", "children" -> {
                require(query.isEmpty())
                val next = cursors[ref]
                val page = pages[next?.parent ?: ref] ?: invalid()
                if (action == "children") {
                    if (page.depth >= options.depth()) throw WikiScopeProblem("Children disabled or depth limit reached.")
                    children(page, next ?: Cursor("", 0, 0, ref))
                } else {
                    if (next != null) invalid()
                    try {
                        read(page, offset)
                    } catch (failure: Exception) {
                        val gap = WikiGap.classify(failure)
                        if (gap !in setOf(WikiGap.LIMIT, WikiGap.SCOPE)) coverage.failed(page.id, gap)
                        throw failure
                    }
                }
            }
            else -> throw WikiScopeProblem("Use search, page, children or section.")
        }
        return result.copy(status = coverage.report() + "\n" + result.status + " Requests $calls/${options.maxCalls}. Unique pages ${ids.size}/${options.maxPages}.")
    }

    private fun register(page: Page): String? {
        val identity = listOf(page.grant.scope, page.id, page.version, page.path.joinToString("/")).joinToString("|")
        issued[identity]?.let { if (pages[it]?.version == page.version) return it }
        if (pages.size >= 8192) return null
        return handle().also {
            pages[it] = page
            issued[identity] = it
            handles.add("Page ${page.id} version=${page.version.takeIf { n -> n > 0 } ?: "unknown"} handle=$it")
        }
    }

    private fun listing(data: JsonNode, start: Int, size: Int, key: String): JsonNode {
        val rows = data.path("results")
        require(rows.isArray && rows.size() <= size && data.path("start").asInt(-1) == start &&
            data.path("size").asInt(rows.size()) == rows.size())
        val signature = rows.joinToString { it.path("id").asText() }
        val first = listings.putIfAbsent("$key/$signature", start)
        if (first != null && first != start && rows.size() > 0)
            throw WikiScopeProblem("PARTIAL repeated listing. Stop this branch.")
        return rows
    }

    private fun version(row: JsonNode) = row.path("version").path("number")
        .takeIf { it.isIntegralNumber && it.canConvertToInt() && it.asInt() > 0 }?.asInt()

    private fun more(data: JsonNode, rows: JsonNode, next: Cursor, nextSpace: Int? = null): String {
        val total = data.path("totalSize").asInt(next.offset)
        if (data.path("_links").hasNonNull("next") || total > next.offset)
            return if (rows.isEmpty) "PARTIAL empty listing." else cursor(next)
        return if (nextSpace != null && nextSpace < binding.grants.size) cursor(next.copy(space = nextSpace, offset = 0))
        else "End of visible listing."
    }

    private suspend fun search(next: Cursor): ResearchResult {
        val grant = binding.grants[next.space]
        val plan = IntegrationReader.plan(grant, next.query, true, binding.connection)
        val cql = plan.requests.single().uri.rawQuery.substringBefore("&expand=")
        val data = try {
            load(grant, "search?$cql&expand=space,ancestors,version&start=${next.offset}&limit=20")
        } catch (problem: IntegrationIssue) {
            if (problem.status !in setOf(403,404)) throw problem
            val tail = if (next.space + 1 < binding.grants.size) cursor(next.copy(space = next.space + 1, offset = 0))
                else "No further spaces."
            return ResearchResult("${WikiGap.classify(problem).report()} Search only. $tail")
        }
        val rows = listing(data, next.offset, 20, "search/${next.space}/${next.query}")
        val hits = rows.mapNotNull { row ->
            val id = row.path("id").asText()
            if (coverage.blockedAncestor(row) || !IntegrationReader.isInSpace(grant, row) || !grant.permitsPage(id) ||
                row.path("status").asText("current") != "current") return@mapNotNull null
            val pinned = if (grant.local && grant.scope.isEmpty()) grant.copy(scope = row.path("space").path("key").asText()) else grant
            val route = WikiRoute.seed(pinned, id)
            if (!route.matches(row)) return@mapNotNull null
            val page = Page(pinned, id, route, 0, version(row) ?: 0, setOf(id))
            val key = register(page) ?: return@mapNotNull null
            coverage.result(id, row)
            "page=$id version=${version(row) ?: "unknown"} handle=$key " + row.path("title").asText().take(160)
        }
        return summary("Search metadata only. No bodies or descendants read.", rows.size(), hits,
            more(data, rows, next.copy(offset = next.offset + rows.size()), next.space + 1))
    }

    private fun summary(label: String, count: Int, hits: List<String>, tail: String): ResearchResult {
        val gaps = count - hits.size
        return ResearchResult("$label Returned ${hits.size}. " +
            (if (gaps > 0) "PARTIAL excluded or over budget: $gaps. " else "") + tail, hits.joinToString("\n"))
    }

    private suspend fun children(page: Page, next: Cursor): ResearchResult {
        val parent = page.route
        val data = load(page.grant, "${page.id}/child/page?expand=space,ancestors,version&start=${next.offset}&limit=25", parent)
        val rows = listing(data, next.offset, 25, "children/${page.id}")
        var position = next.offset
        val hits = rows.mapNotNull { row ->
            val rowIndex = position++
            val child = parent.child(row) ?: return@mapNotNull null
            if (child.id in page.path) return@mapNotNull null
            val key = register(Page(page.grant, child.id, child, page.depth + 1, version(row) ?: 0,
                page.path + child.id)) ?: return@mapNotNull null
            coverage.child(page.id, child.id, rowIndex, row)
            "parent=${page.id} child=${child.id} version=${version(row) ?: "unknown"} handle=$key " +
                row.path("title").asText().take(140)
        }
        return summary("Child listing only.", rows.size(), hits, more(data, rows, next.copy(offset = next.offset + rows.size())))
    }

    private suspend fun read(page: Page, start: Int): ResearchResult {
        if (page.id !in ids && ids.size >= options.maxPages)
            throw WikiScopeProblem("PARTIAL page limit reached. Report the remaining handles.", WikiGap.LIMIT)
        val node = load(page.grant, "${page.id}?expand=space,ancestors,version,body.storage", page.route)
        require(node.path("id").asText() == page.id && node.path("status").asText("current") == "current" &&
            IntegrationReader.isInSpace(page.grant, node) && page.route.matches(node))
        val revision = requireNotNull(version(node))
        if (page.version != 0 && page.version != revision)
            throw WikiScopeProblem("PARTIAL page version changed. Repeat the search or listing before reading.", WikiGap.REVISION_CHANGED)
        ids.add(page.id)
        page.version = revision
        val storage = node.path("body").path("storage")
        val raw = storage.path("value").takeIf { it.isTextual }?.asText().orEmpty()
        val text = IntegrationReader.pageText(raw)
        val incomplete = text.isBlank() || listOf(node, node.path("body"), storage).any {
            it.path("truncated").asBoolean() || it.path("isTruncated").asBoolean() || it.path("_links").hasNonNull("next")
        }
        val url = page.grant.base.toASCIIString() + "/pages/viewpage.action?pageId=" + page.id
        val citation = "[Page ${page.id} v$revision]($url)"
        if (start !in text.indices || text[start].isLowSurrogate()) {
            if (text.isBlank()) coverage.section(page.id, revision, 0, 0, text.length, true)
            return ResearchResult("$citation PARTIAL reason=BODY_OR_OFFSET. Missing body or invalid offset. Length ${text.length}.")
        }
        var end = minOf(start + 5000, text.length)
        if (text[end - 1].isHighSurrogate()) end--
        val refs = if (options.links && start == 0 && page.depth < (if (options.mode == WikiMode.RESEARCH) 1 else options.maxDepth)) references(page, raw) else ""
        val coverage = if (incomplete) "PARTIAL server body incomplete." else ""
        val next = if (end < text.length) "Pending section offset=$end." else "End of available body."
        this.coverage.section(page.id, revision, start, end, text.length, incomplete)
        return ResearchResult("$citation chars [$start,$end)/${text.length}. $coverage $next",
            node.path("title").asText().take(150) + "\n" + text.substring(start,end) + refs)
    }

    private fun references(page: Page, raw: String): String {
        val links = Jsoup.parseBodyFragment(raw).getAllElements().filter {
            it.normalName() == "ri:page" || it.normalName() == "a" && it.hasAttr("href")
        }
        val ids = links.take(64).mapNotNull { element ->
            val space = element.attr("ri:space-key")
            val id = if (element.normalName() == "ri:page") element.attr("ri:content-id") else {
                val rawLink = element.attr("href").substringBefore('#')
                if (rawLink.length !in 1..1024) return@mapNotNull null
                runCatching {
                    val url = URI(page.grant.base.toASCIIString() + "/").resolve(rawLink)
                    IntegrationReader.linkId(page.grant.provider, page.grant.base, page.grant.scope, false, url.toASCIIString())
                }.getOrNull() ?: return@mapNotNull null
            }
            id.takeIf { (space.isEmpty() || space == page.grant.scope) && page.grant.permitsPage(it) && it !in page.path }
        }.distinct().take(16)
        val hits = ids.mapNotNull { id ->
            val route = WikiRoute.seed(page.grant, id)
            val key = register(Page(page.grant, id, route, page.depth + 1, 0, page.path + id)) ?: return@mapNotNull null
            "Reference from ${page.id} to $id handle=$key"
        }
        return if (links.isEmpty()) "" else "\n" + hits.joinToString("\n") +
            if (hits.size < links.size) "\nPARTIAL references omitted." else ""
    }
}
