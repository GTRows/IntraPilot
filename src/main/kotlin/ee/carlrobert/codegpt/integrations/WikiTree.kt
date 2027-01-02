package ee.carlrobert.codegpt.integrations

import com.fasterxml.jackson.databind.JsonNode
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.net.URI
import java.net.URLEncoder

internal class WikiSpaceMismatch : IllegalArgumentException()

internal class WikiFrame {
    var id = ""
    var digest = ""
    var position = 0
    var offset = 0
    var delivered = false
    var previous = ""
    var listing = ""
}

internal class WikiWalk {
    var root = 0
    var frames = mutableListOf<WikiFrame>()
    var completed = linkedMapOf<String, Int>()
    var missing = 0
    var skipped = mutableListOf<String>()
    var noteReceipts = linkedSetOf<String>()
    var denied = linkedSetOf<String>()
}

// Construct a route only from an approved seed and fresh, ordered parent listings. Never deserialize it.
internal class WikiRoute private constructor(val grant: ApprovedIntegration, val path: List<String>) {
    val id get() = path.last()

    companion object {
        fun seed(grant: ApprovedIntegration, id: String): WikiRoute {
            require(grant.provider == IntegrationProvider.CONFLUENCE && WikiFeature.RESEARCH in grant.research)
            require(grant.permitsPage(id))
            return WikiRoute(grant, listOf(id))
        }
    }

    fun matches(node: JsonNode): Boolean {
        if (!IntegrationReader.isInSpace(grant, node) || node.path("id").asText() != id ||
            node.path("status").asText("current") != "current") return false
        val ancestors = node.path("ancestors")
        if (!ancestors.isArray || ancestors.size() > 256) return false
        val chain = ancestors.map { it.path("id").asText() }
        return chain.none { !IntegrationPolicy.identifier.matches(it) || it == id || it in grant.deniedPageIds } &&
            chain.distinct().size == chain.size && chain.takeLast(path.size - 1) == path.dropLast(1)
    }

    fun child(row: JsonNode): WikiRoute? {
        if (WikiFeature.TREE !in grant.research) return null
        val next = row.path("id").asText()
        if (!IntegrationPolicy.identifier.matches(next) || next in path || next in grant.deniedPageIds ||
            (!grant.local && path.first() !in grant.treeRootIds && next !in grant.pageIds)) return null
        return WikiRoute(grant, path + next).takeIf { it.matches(row) }
    }

    fun permits(approval: ApprovedIntegration, relative: String, query: String?): Boolean =
        approval === grant && when (relative) {
            id -> query == "expand=space,ancestors,version,body.storage"
            "$id/child/page" -> WikiFeature.TREE in grant.research && query?.matches(Regex("expand=space,ancestors,version&start=[0-9]{1,6}&limit=25")) == true
            else -> false
        }
}

internal class WikiTree(
    private val grants: List<ApprovedIntegration>, private val options: WikiOptions, private val index: WikiIndex,
    private val fetch: suspend (ApprovedIntegration, IntegrationGet, WikiRoute?) -> ByteArray
) {
    var coverage = WikiCoverage()
    private class Pause : RuntimeException()
    private class Missing : RuntimeException()
    private val started = System.nanoTime()
    private var calls = 0
    private var bytes = 0
    private var remaining = 23500
    private val pages = mutableListOf<WikiPage>()
    private val warnings = linkedSetOf<String>()
    private lateinit var walk: WikiWalk
    var checkpoint: Pair<String, WikiWalk>? = null
        private set

    private suspend fun get(grant: ApprovedIntegration, path: String, route: WikiRoute? = null): JsonNode {
        currentCoroutineContext().ensureActive()
        if (calls >= 160 || bytes >= 24 * 1024 * 1024 - 1536 * 1024 ||
            System.nanoTime() - started > 140_000_000_000L) throw Pause()
        val uri = URI(grant.base.toASCIIString() + "/rest/api/content/" + path)
        try {
            coverage.before(path, grant.scope, route)
        } catch (_: WikiScopeProblem) {
            throw Missing()
        }
        calls++
        val data = try {
            fetch(grant, IntegrationGet(uri), route)
        } catch (_: WikiSpaceMismatch) {
            coverage.failed(path, WikiGap.SCOPE, grant.scope)
            warnings.add(WikiGap.SCOPE.report())
            throw Missing()
        } catch (failure: IntegrationIssue) {
            val gap = WikiGap.classify(failure)
            coverage.failed(path, gap, grant.scope)
            warnings.add(gap.report())
            if (failure.status in setOf(403,404)) throw Missing()
            if (failure.key == "timeout" || failure.status == 429 || (failure.status ?: 0) >= 500) throw Pause()
            throw failure
        } catch (_: java.io.IOException) {
            coverage.failed(path, WikiGap.TRANSIENT)
            warnings.add(WikiGap.TRANSIENT.report())
            throw Pause()
        }
        currentCoroutineContext().ensureActive()
        bytes += data.size
        if (data.size > 1536 * 1024) throw Missing()
        return try { IntegrationPolicy.mapper.readTree(data) ?: throw Missing() }
        catch (_: java.io.IOException) { throw Missing() }
    }

    private suspend fun resolve(link: IntegrationLink): WikiRoute? {
        require(link.provider == IntegrationProvider.CONFLUENCE)
        val candidates = grants.mapNotNull { original ->
            val grant = runCatching { IntegrationReader.resolveTarget(original, link.url, null) }.getOrNull() ?: return@mapNotNull null
            val title = IntegrationReader.wikiTitle(grant.base, grant.scope, link.url)
            val id = runCatching { IntegrationReader.linkId(grant.provider, grant.base, grant.scope, grant.local, link.url) }.getOrNull()
            if (title != null || id != null && grant.permitsPage(id)) Triple(grant, title, id) else null
        }
        val (grant, title, id) = candidates.singleOrNull() ?: return null
        if (title == null) return WikiRoute.seed(grant, requireNotNull(id))
        val cql = "space = \"" + grant.scope + "\" AND type = \"page\" AND title = \"" + title + "\""
        val data = get(grant, "search?cql=" + URLEncoder.encode(cql, Charsets.UTF_8).replace("+", "%20") + "&expand=space,version&start=0&limit=2")
        val row = data.path("results").takeIf { it.isArray && it.size() == 1 }?.get(0) ?: return null
        if (data.path("_links").hasNonNull("next") || !IntegrationReader.isInSpace(grant, row) ||
            row.path("title").asText() != title || !grant.permitsPage(row.path("id").asText())) return null
        return WikiRoute.seed(grant, row.path("id").asText())
    }

    var pending = false
        private set
    var rootId = ""
        private set
    var completed = 0
        private set
    var gaps = 0
        private set
    data class Span(val digest: String, val start: Int, val length: Int)
    val spans = mutableListOf<Span>()
    val relations = mutableListOf<String>()

    suspend fun explore(links: List<IntegrationLink>, automatic: Boolean = false): WikiReport {
        require((options.tree || options.mode == WikiMode.DIRECT) && grants.isNotEmpty() && links.size in 1..IntegrationReader.MAX_LINKS)
        grants.forEach(options::verify)
        var rejected = 0
        val roots = links.mapNotNull { link ->
            val route = try { resolve(link) } catch (_: Missing) { null } catch (_: Pause) { null }
            if (route == null) rejected++
            if (route == null) warnings.add("root not approved, inaccessible or ambiguous. Check space filters, page access and Search pages")
            route
        }.distinctBy { it.id }.sortedWith(compareBy({ it.id !in it.grant.treeRootIds }, { it.id }))
        if (roots.isEmpty()) return WikiReport(emptyList(), warnings, "")
        val key = fingerprint(options.binding + "|" + grants.first().digest + "|" + roots.joinToString { it.grant.scope + "/" + it.id })
        rootId = roots.first().id
        walk = if (options.index || automatic) index.walks.remove(key) ?: WikiWalk() else WikiWalk()
        if (automatic) {
            checkpoint = key to IntegrationPolicy.mapper.convertValue(walk, WikiWalk::class.java)
            coverage.restoreDenials(walk.denied)
        }
        require(walk.root in roots.indices && walk.frames.size <= 25 && walk.completed.size <= 4096)
        val before = walk.completed.size
        var paused = false
        try {
            while (walk.root < roots.size) {
                val root = roots[walk.root]
                if (walk.frames.isNotEmpty() || root.id !in walk.completed) visit(root)
                walk.root++
            }
        } catch (_: Pause) {
            paused = true
        }
        currentCoroutineContext().ensureActive()
        if (automatic) {
            val blocked = coverage.denials()
            walk.denied.addAll(blocked)
            checkpoint?.second?.denied?.addAll(blocked)
        }
        pending = paused
        completed = walk.completed.size
        gaps = walk.missing + rejected
        if (paused) {
            if (options.index || automatic) {
                index.walks[key] = walk
                while (index.walks.size > (if (automatic) 64 else 8)) index.walks.remove(index.walks.keys.first())
                if (!automatic) warnings.add("batch limit. Submit the same root links to resume")
            } else warnings.add("batch limit. Use a regular session with Index to resume or narrow the roots")
        }
        if (walk.missing > 0) warnings.add("unavailable or excluded branches")
        if (paused && walk.completed.size == before && pages.isEmpty())
            warnings.add("no new bodies. Check connectivity or narrow the roots")
        val gaps = walk.skipped.filter { IntegrationPolicy.identifier.matches(it) }.take(12)
        val summary = "Roots: " + roots.joinToString { it.grant.scope + "/" + it.id } +
            ". Fully read: " + walk.completed.size + " across batches. Returned: " + pages.size + ". " +
            "Missing or excluded: " + (walk.missing + rejected) + ". Pending: " + paused +
            (if (gaps.isNotEmpty()) ". Check pages: " + gaps.joinToString() else "") +
            if (before > 0) ". Earlier batches are not included in this response." else ""
        return WikiReport(pages, warnings, "").also { it.progress = summary + "\n" + coverage.report() }
    }

    private fun trim(depth: Int) {
        while (walk.frames.size > depth) walk.frames.removeAt(walk.frames.lastIndex)
    }

    private fun missing(reason: String, id: String? = null) {
        if (id != null && walk.skipped.size < 12 && id !in walk.skipped) walk.skipped.add(id)
        walk.missing++
        warnings.add(reason)
    }

    private suspend fun visit(route: WikiRoute) {
        val depth = route.path.lastIndex
        if (depth > options.depth() || walk.completed.size >= options.maxPages) {
            missing("depth or page capacity reached. Select smaller roots")
            return
        }
        if (pages.size >= 48 || remaining < 1024) throw Pause()
        if (walk.frames.getOrNull(depth)?.id != route.id) {
            trim(depth)
            walk.frames.add(WikiFrame().apply { id = route.id })
        }
        val frame = walk.frames[depth]
        var bodyChecked = false
        try {
            val node = get(route.grant, route.id + "?expand=space,ancestors,version,body.storage", route)
            if (!route.matches(node)) throw Missing()
            val version = node.path("version").path("number").takeIf { it.isIntegralNumber && it.canConvertToInt() }
                ?.intValue() ?: throw Missing()
            val title = node.path("title").asText().replace(Regex("""\s+"""), " ").take(150)
            val storage = node.path("body").path("storage")
            if (version <= 0 || title.isBlank()) throw Missing()
            val text = IntegrationReader.pageText(storage.path("value").takeIf { it.isTextual }?.asText().orEmpty())
            val incomplete = text.isBlank() || listOf(node, node.path("body"), storage).any {
                it.path("truncated").asBoolean() || it.path("isTruncated").asBoolean() || it.path("_links").hasNonNull("next")
            }
            val digest = fingerprint("$version\n$incomplete\n$title\n$text")
            coverage.observe(route.id, digest, node)
            if (frame.digest != digest) {
                index.entries.remove(route.id)
                if (frame.digest.isNotEmpty()) {
                    warnings.add("page changed while resuming. Rechecking children")
                    walk.completed.remove(route.id)
                }
                frame.digest = digest
                frame.position = 0
                frame.offset = 0
                frame.previous = ""
                frame.listing = ""
                frame.delivered = false
                trim(depth + 1)
            }
            if (!frame.delivered) {
                if (incomplete) {
                    coverage.section(route.id, version, 0, 0, text.length, true)
                    missing("missing or truncated body", route.id)
                    index.entries.remove(route.id)
                } else {
                    if (frame.position !in 0 until text.length) throw Missing()
                    val end = minOf(text.length, frame.position + remaining - 768)
                    val section = text.substring(frame.position, if (text[end - 1].isHighSurrogate()) end - 1 else end)
                    val url = route.grant.base.toASCIIString() + "/pages/viewpage.action?pageId=" + route.id
                    spans.add(Span(digest, frame.position, text.length))
                    relations.add("Root $rootId | parent " + (route.path.dropLast(1).lastOrNull() ?: "-") +
                        " | page ${route.id} v$version | chars ${frame.position + 1}-${frame.position + section.length}/${text.length}")
                    pages.add(WikiPage(route.id, version, title, url, section))
                    remaining -= section.length + title.length + url.length + 64
                    coverage.section(route.id, version, frame.position, frame.position + section.length, text.length, false)
                    frame.position += section.length
                    if (frame.position < text.length) {
                        warnings.add("page excerpt. More text pending")
                        throw Pause()
                    }
                    if (options.index) index.remember(route.id, version, "$title\n$text")
                    walk.completed[route.id] = version
                }
                frame.delivered = true
            }
            bodyChecked = true
            val pinned = if (route.grant.local && route.grant.scope.isEmpty())
                WikiRoute.seed(route.grant.copy(scope = node.path("space").path("key").asText()), route.id)
            else route
            if (options.mode != WikiMode.DIRECT) {
                if (depth >= options.depth() || walk.completed.size >= options.maxPages)
                    missing("child listing not inspected at depth or page limit", route.id)
                else children(pinned, frame)
            }
        } catch (_: Missing) {
            if (!bodyChecked) coverage.invalidate(route.id)
            index.entries.remove(route.id)
            missing("page or listing inaccessible, moved or invalid", route.id)
        }
        trim(depth)
    }

    private fun stamp(row: JsonNode) = fingerprint(row.path("id").asText() + "/" +
        row.path("version").path("number").asInt())

    private suspend fun children(route: WikiRoute, frame: WikiFrame) {
        if (frame.offset > 0) {
            if (frame.offset > 100000) throw Missing()
            val last = get(route.grant, route.id + "/child/page?expand=space,ancestors,version&start=" +
                (frame.offset - 1) + "&limit=25", route)
            val anchor = last.path("results").path(0)
            if (last.path("start").asInt(-1) != frame.offset - 1 || stamp(anchor) != frame.previous) {
                frame.offset = 0
                frame.previous = ""
                frame.listing = ""
                warnings.add("child ordering changed. Rechecking listing")
            }
        }
        while (true) {
            val start = frame.offset
            if (start !in 0..100000) throw Missing()
            val data = get(route.grant, route.id + "/child/page?expand=space,ancestors,version&start=$start&limit=25", route)
            val rows = data.path("results")
            if (!rows.isArray || rows.size() > 25 || data.path("start").asInt(-1) != start ||
                data.path("size").asInt(rows.size()) != rows.size()) throw Missing()
            val signature = fingerprint(rows.joinToString { it.path("id").asText() })
            if (signature == frame.listing && frame.previous.isNotEmpty()) throw Missing()
            val pending = walk.frames.getOrNull(route.path.size)
            if (pending != null && pending.id != rows.path(0).path("id").asText()) {
                missing("previous child moved or became unavailable")
                trim(route.path.size)
            }
            rows.forEachIndexed { index, row ->
                route.child(row)?.let { coverage.child(route.id, it.id, start + index, row) }
            }
            for (row in rows) {
                if (walk.completed.size >= options.maxPages) {
                    missing("page limit. Remaining children not inspected", route.id)
                    return
                }
                val child = route.child(row)
                when {
                    child == null -> missing("unverified child. Check subtree permissions, space and ancestors")
                    child.id in walk.completed && walk.frames.getOrNull(route.path.size)?.id != child.id &&
                        walk.completed[child.id] == row.path("version").path("number").asInt() -> Unit
                    else -> visit(child)
                }
                trim(route.path.size)
                frame.previous = stamp(row)
                frame.offset++
            }
            frame.listing = signature
            if (!data.path("_links").hasNonNull("next")) {
                if (data.path("totalSize").asInt(frame.offset) > frame.offset) throw Missing()
                break
            }
            if (walk.completed.size >= options.maxPages) {
                missing("page limit. Further listings not inspected", route.id)
                break
            }
            if (rows.isEmpty) throw Missing()
        }
    }
}
