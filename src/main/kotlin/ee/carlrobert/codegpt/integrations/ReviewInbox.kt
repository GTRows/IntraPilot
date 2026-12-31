package ee.carlrobert.codegpt.integrations

import com.fasterxml.jackson.databind.JsonNode
import java.net.URI

internal enum class ReviewMode(private val label: String) {
    OFF("Off"), PREVIEW("Auto-review, ask before publishing"), FULL_AUTO("Auto-review, publish and decide");
    override fun toString() = label
}

internal data class InboxGrant(val user: String, val automatic: Boolean, val decisions: Boolean, val jira: String = "")

internal data class AssignedPr(val number: String, val head: String, val target: String,
    val status: String, val undecided: Boolean, val description: String) {
    fun stamp(config: String) = fingerprint(listOf(config, head, target, description).joinToString("\n"))
}

internal fun assigned(node: JsonNode, grant: InboxGrant): AssignedPr? {
    val id = node.path("id").asText()
    val author = node.path("author").path("user").path("slug").asText()
    if (!IntegrationPolicy.identifier.matches(id) || node.path("state").asText() != "OPEN" ||
        node.path("draft").asBoolean(false) || author.isBlank() || author.equals(grant.user, true)) return null
    val reviewer = node.path("reviewers").singleOrNull {
        it.path("user").path("slug").asText() == grant.user
    } ?: return null
    val head = node.path("fromRef").path("latestCommit").asText()
    val target = node.path("toRef").path("latestCommit").asText()
    if (!listOf(head, target).all { it.matches(Regex("[0-9a-f]{40}|[0-9a-f]{64}")) }) return null
    return AssignedPr(id, head, target, reviewer.path("status").asText(),
        reviewer.path("status").asText() == "UNAPPROVED" && !reviewer.path("approved").asBoolean(true),
        node.path("title").asText("") + "\n" + node.path("description").asText(""))
}

internal data class Publication(val comments: List<CommentDraft> = emptyList(), val decision: String? = null) {
    val empty get() = comments.isEmpty() && decision == null
}

internal fun autoPlan(snapshot: PrSnapshot, report: ReviewReport, options: ReviewOptions,
                      grant: InboxGrant, sent: List<String>, undecided: Boolean): Publication {
    if (!undecided || !grant.automatic || options.mode != ReviewMode.FULL_AUTO || !options.verify ||
        report.completed == 0 || report.completed != snapshot.patch.parts.size || snapshot.patch.omitted > 0 ||
        report.notes.isNotEmpty() || report.unresolved.isNotEmpty() || report.criteria.any { it.status != Acceptance.MET } ||
        report.findings.any { it.strength != EvidenceStrength.CORROBORATED || it.level.name !in options.levels })
        return Publication()
    val comments = buildList {
        if (options.inline) for (issue in report.findings.distinctBy { it.postKey() }) {
            if (issue.postKey() !in sent) add(CommentDraft(issue.postKey(), issue.anchor, issue.render(options.commentFormat)))
        }
        val key = fingerprint("summary\n" + snapshot.head + "\n" + snapshot.target)
        if (options.summary && key !in sent) add(CommentDraft(key, null, report.summary(snapshot, options, report.findings)))
    }
    val decision = when {
        !grant.decisions -> null
        report.findings.isEmpty() -> "APPROVED"
        report.findings.any { it.level <= Severity.HIGH } && (options.inline || options.summary) -> "NEEDS_WORK"
        else -> null
    }
    return Publication(comments, decision)
}

internal class InboxApi(val connection: IntegrationConnection, val approval: ApprovedIntegration,
    private val exchange: suspend (IntegrationGet, String, String?) -> ByteArray) {
    val grant = requireNotNull(approval.inbox)
    private val scope = approval.scope
    private val route = "/projects/" + scope.replace("/", "/repos/") + "/pull-requests"
    private val api = approval.base.toASCIIString() + "/rest/api/1.0" + route
    val url = approval.base.toASCIIString() + route

    private suspend fun get(request: IntegrationGet) = exchange(request, "GET", null)
    private suspend fun json(path: String) = IntegrationPolicy.mapper.readTree(get(IntegrationGet(URI(api + path))))

    suspend fun list(): List<AssignedPr> = buildList {
        var start = 0
        repeat(100) {
            val page = json("?state=OPEN&limit=50&start=$start")
            require(page.path("values").isArray && page.path("isLastPage").isBoolean)
            page.path("values").mapNotNullTo(this) { assigned(it, grant) }
            if (page.path("isLastPage").booleanValue()) return@buildList
            start = page.path("nextPageStart").also { require(it.isInt && it.intValue() > start) }.intValue()
        }
        error("Too many pages")
    }.distinctBy { it.number }

    suspend fun snapshot(pr: AssignedPr): PrSnapshot {
        val result = PrSnapshot.load(url + "/" + pr.number, connection, approval) { request ->
            get(request).also {
                if (request.accept == "application/json") require(assigned(IntegrationPolicy.mapper.readTree(it), grant) == pr)
            }
        }
        require(result.head == pr.head && result.target == pr.target)
        return result
    }

    suspend fun discussed(pr: AssignedPr): Set<Pair<String, Int>> = buildSet {
        var start = 0
        repeat(10) {
            val page = json("/" + pr.number + "/activities?limit=100&start=$start")
            require(page.path("values").isArray && page.path("isLastPage").isBoolean)
            for (item in page.path("values")) {
                val anchor = item.path("commentAnchor")
                if (item.hasNonNull("comment") && !anchor.path("orphaned").asBoolean() && anchor.path("line").isInt)
                    add(anchor.path("path").asText() to anchor.path("line").asInt())
            }
            if (page.path("isLastPage").asBoolean()) return@buildSet
            start = page.path("nextPageStart").also { require(it.isInt && it.intValue() > start) }.intValue()
        }
        error("Incomplete discussion history")
    }

    suspend fun publish(pr: AssignedPr, snapshot: PrSnapshot, plan: Publication, automatic: Boolean,
                        reserve: (String) -> Boolean, delivered: (String) -> Unit): Boolean {
        require(connection.askComment && (!automatic || grant.automatic && pr.undecided))
        require(plan.comments.isEmpty() || ReviewAction.COMMENT in approval.reviewActions)
        require(plan.decision == null || pr.undecided && grant.decisions && plan.decision in setOf("APPROVED", "NEEDS_WORK"))
        val mapper = IntegrationPolicy.mapper
        for (draft in plan.comments) {
            val comment = snapshot.plan(draft.text, draft.line)
            require(comment.uri.toASCIIString() == api + "/" + pr.number + "/comments")
            if (draft.line != null && (draft.line.path to draft.line.line) in discussed(pr)) continue
            snapshot.checkCurrent(snapshot(pr))
            if (!reserve(draft.key)) continue
            comment.result(exchange(IntegrationGet(comment.uri), "POST", comment.json))
            delivered(draft.key)
        }
        val status = plan.decision ?: return false
        val data = mapper.writeValueAsString(mapOf("lastReviewedCommit" to pr.head, "status" to status))
        val request = IntegrationGet(URI(api + "/" + pr.number + "/participants/" + grant.user))
        snapshot.checkCurrent(snapshot(pr))
        val key = fingerprint("vote\n" + pr.head + "\n" + pr.target + "\n" + status)
        if (!reserve(key)) return false
        val result = mapper.readTree(exchange(request, "PUT", data))
        require(result.path("user").path("slug").asText() == grant.user &&
            result.path("lastReviewedCommit").asText() == pr.head && result.path("status").asText() == status)
        delivered(key)
        return true
    }
}
