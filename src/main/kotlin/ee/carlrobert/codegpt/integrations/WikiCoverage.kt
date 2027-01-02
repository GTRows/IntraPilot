package ee.carlrobert.codegpt.integrations

import kotlinx.coroutines.CancellationException
import java.io.IOException

internal enum class WikiGap {
    DENIED, AUTH, INVALID_HANDLE, REVISION_CHANGED, SCOPE, LIMIT, TRANSIENT, UNKNOWN;

    fun report() = "PARTIAL reason=$name. " + when (this) {
        DENIED -> "Explicit denial for this operation only. Do not retry."
        AUTH -> "Check the connection. Do not retry."
        INVALID_HANDLE -> "Use handles from this task or list handles again."
        REVISION_CHANGED -> "Refresh the listing before reading."
        SCOPE -> "Check the approved scope. Do not retry."
        LIMIT -> "Report remaining work."
        TRANSIENT -> "Request interrupted. Coverage unknown."
        UNKNOWN -> "No proof of denial or absence."
    }

    companion object {
        fun classify(error: Exception): WikiGap = when (error) {
            is CancellationException, is com.intellij.openapi.progress.ProcessCanceledException -> throw error
            is IntegrationIssue -> when {
                error.status == 403 -> DENIED
                error.status == 401 -> AUTH
                error.status in listOf(408, 429) || (error.status ?: 0) >= 500 || error.key == "timeout" -> TRANSIENT
                else -> UNKNOWN
            }
            is WikiSpaceMismatch -> SCOPE
            is WikiScopeProblem -> error.gap
            is com.fasterxml.jackson.core.JsonProcessingException -> UNKNOWN
            is IOException -> TRANSIENT
            else -> UNKNOWN
        }
    }
}

// One approved connection per scan. Page IDs identify pages, edges identify relationships.
internal class WikiCoverage {
    private class Body {
        var gap: WikiGap? = WikiGap.UNKNOWN
        var revision = 0
        var length = 0
        val parts = mutableListOf<IntRange>()
        fun state() = when {
            gap == WikiGap.DENIED -> "denied"
            gap != null -> "unknown"
            length > 0 && parts.size == 1 && parts.first() == 0 until length -> "full"
            else -> "partial"
        }
    }

    private val digests = mutableMapOf<String, String>()
    fun observe(id: String, digest: String, node: com.fasterxml.jackson.databind.JsonNode) {
        val previous = digests.put(id, digest)
        bodies[id]?.apply {
            if (previous != digest) parts.clear()
            else if (gap == WikiGap.TRANSIENT && parts.isNotEmpty()) gap = null
        }
        rememberParents(id, node)
    }

    fun current(id: String, digest: String): Boolean =
        digests[id] == digest && id !in blocked && bodies[id]?.gap == null &&
            ancestry[id].orEmpty().none(::blockedBranch)

    private val bodies = mutableMapOf<String, Body>()
    private val edges = mutableSetOf<Pair<String,String>>()
    private val children = mutableSetOf<String>()
    private val results = mutableSetOf<String>()
    private val blocked = mutableSetOf<String>()
    fun denials() = blocked.filter { it.substringBefore('/').all(Char::isDigit) }
    fun restoreDenials(operations: Set<String>) { blocked.addAll(operations) }
    private val ancestry = mutableMapOf<String, Set<String>>()
    private val listingRows = mutableSetOf<Triple<String, Int, String>>()
    private var requests = 0

    private fun blockedBranch(id: String) = id in blocked || "$id/child/page" in blocked

    fun blockedAncestor(row: com.fasterxml.jackson.databind.JsonNode) =
        row.path("ancestors").any { blockedBranch(it.path("id").asText()) }

    private fun rememberParents(id: String, row: com.fasterxml.jackson.databind.JsonNode) {
        ancestry[id] = ancestry[id].orEmpty() + row.path("ancestors").map { it.path("id").asText() }
    }

    fun result(id: String, row: com.fasterxml.jackson.databind.JsonNode) {
        results.add(id)
        rememberParents(id, row)
    }

    fun child(parent: String, id: String, position: Int, row: com.fasterxml.jackson.databind.JsonNode) {
        rememberParents(id, row)
        listingRows.add(Triple(parent, position, id))
        edges.add(parent to id)
        children.add(id)
    }

    private fun operation(path: String, scope: String) =
        if (path.startsWith("search?")) "search/$scope" else path.substringBefore('?')

    fun before(path: String, scope: String, route: WikiRoute?) {
        val operation = operation(path, scope)
        if (route != null && route.path.any { id -> ancestry[id].orEmpty().any(::blockedBranch) })
            throw WikiScopeProblem("Blocked by a denied ancestor. Do not retry.")
        if (route != null && route.path.any {
                it != operation && (it in blocked || it != route.id && "$it/child/page" in blocked)
            }) throw WikiScopeProblem("Blocked by a denied ancestor. Do not retry.")
        if (operation in blocked) throw WikiScopeProblem(WikiGap.DENIED.report(), WikiGap.DENIED)
        if ('/' !in operation) {
            requests++
            bodies.getOrPut(operation) { Body() }
        }
    }

    fun failed(path: String, gap: WikiGap, scope: String = "") {
        val operation = operation(path, scope)
        if (gap == WikiGap.DENIED) blocked.add(operation)
        bodies[operation]?.apply {
            this.gap = gap
            if (gap != WikiGap.TRANSIENT) parts.clear()
        }
    }

    fun invalidate(id: String) {
        if (bodies[id]?.gap == null) failed(id, WikiGap.UNKNOWN)
    }

    fun section(id: String, revision: Int, start: Int, end: Int, length: Int, incomplete: Boolean) {
        val body = bodies.getValue(id)
        if (body.revision != revision || body.length != length) body.parts.clear()
        body.gap = null
        body.revision = revision
        body.length = length
        var left = start
        var right = end
        body.parts.removeAll {
            if (it.first > right || it.last + 1 < left) false else {
                left = minOf(left, it.first)
                right = maxOf(right, it.last + 1)
                true
            }
        }
        if (right > left) body.parts.add(left until right)
        if (incomplete) body.length = -1
    }

    fun report(): String {
        fun counts(ids: Collection<String>): String {
            val totals = ids.groupingBy { bodies[it]?.state() ?: "unread" }.eachCount()
            return listOf("full","partial","unread","denied","unknown").joinToString(" ") { "$it=${totals[it] ?: 0}" }
        }
        return "Source coverage (this scan only, not model delivery): searchHits=${results.size} listingRows=${listingRows.size} edges=${edges.size} children=${children.size} " +
            "childBodies[${counts(children)}] allBodies[attempted=${bodies.size} requests=$requests ${counts(bodies.keys + results + children)}]. " +
            "Count only explicit body denials. Never extrapolate from samples, searches or listing failures."
    }
}
