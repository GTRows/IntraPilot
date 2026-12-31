package ee.carlrobert.codegpt.integrations

import ee.carlrobert.codegpt.integrations.IntegrationProvider.BITBUCKET
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.security.MessageDigest

internal fun fingerprint(value: String) = MessageDigest.getInstance("SHA-256")
    .digest(value.toByteArray()).joinToString("") { "%02x".format(it) }

internal class ReviewProblem(val explanation: String) : Exception()

internal data class ChangeLine(val path: String, val line: Int, val added: Boolean, val original: String = path) {
    val label get() = path + ":" + line + if (added) " (+)" else " (-)"

    fun anchor() = IntegrationPolicy.mapper.createObjectNode().apply {
        put("diffType", "EFFECTIVE")
        put("path", path)
        if (path != original) put("srcPath", original)
        put("line", line)
        put("lineType", if (added) "ADDED" else "REMOVED")
        put("fileType", if (added) "TO" else "FROM")
    }
}

internal data class ReviewPart(val path: String, val patch: String, val lines: Map<Int, ChangeLine>,
    val version: String = fingerprint(patch))

internal data class ReviewPatch(val parts: List<ReviewPart>, val omitted: Int) {
    companion object {
        private val header = Regex("""@@ -(\d+)(?:,(\d+))? \+(\d+)(?:,(\d+))? @@.*""")
        private fun path(value: String, prefix: String): String? {
            val name = value.trimEnd('\t')
            if (name == "/dev/null") return null
            require(name.startsWith(prefix))
            return name.removePrefix(prefix).also {
                require(it.length in 1..1024 && it.none { ch -> ch.isISOControl() || ch in "\\:\"" } &&
                    it.split('/').none { part -> part.isBlank() || part == "." || part == ".." })
            }
        }

        fun parse(raw: String): ReviewPatch {
            val files = raw.replace("\r\n", "\n").split(Regex("(?m)^diff --git ")).drop(1)
            if (files.isEmpty()) throw ReviewProblem("No supported Bitbucket text diff was returned.")
            val parts = mutableListOf<ReviewPart>()
            var omitted = 0
            var id = 0
            for (file in files) {
                if (parts.size >= 16) { omitted++; continue }
                val rows = file.lines()
                val start = rows.indexOfFirst { it.startsWith("--- ") }
                if (start < 0 || rows.getOrNull(start + 1)?.startsWith("+++ ") != true) { omitted++; continue }
                val old: String?
                val new: String?
                try {
                    old = path(rows[start].drop(4), "a/")
                    new = path(rows[start + 1].drop(4), "b/")
                } catch (_: IllegalArgumentException) { omitted++; continue }
                val name = new ?: old ?: throw ReviewProblem("Invalid patch paths.")
                val version = fingerprint(file.trimEnd('\n'))
                val buffer = StringBuilder()
                val ids = linkedMapOf<Int, ChangeLine>()
                fun flush() {
                    if (ids.isNotEmpty()) {
                        if (parts.size < 16) parts.add(ReviewPart(name, buffer.toString(), ids.toMap(), version))
                        else omitted++
                    }
                    buffer.clear()
                    ids.clear()
                }
                var pos = start + 2
                if (rows.getOrNull(pos)?.startsWith("@@ ") != true) omitted++
                while (pos < rows.size && rows[pos].isNotEmpty()) {
                    val match = header.matchEntire(rows[pos++]) ?: throw ReviewProblem("Unexpected or incomplete patch.")
                    val (from, nOld, to, nNew) = match.destructured
                    var left = from.toInt()
                    var right = to.toInt()
                    var removed = nOld.ifEmpty { "1" }.toInt()
                    var added = nNew.ifEmpty { "1" }.toInt()
                    if (buffer.length > 6000) flush()
                    buffer.appendLine(match.value.take(300))
                    while (removed > 0 || added > 0) {
                        val row = rows.getOrNull(pos++) ?: throw ReviewProblem("Incomplete diff. No comments can be sent.")
                        if (row.startsWith("\\ ")) continue
                        if (buffer.length + row.length > 8500) flush()
                        if (row.length > 8000) omitted++
                        val sign = row.firstOrNull()
                        if (sign != ' ' && sign != '+' && sign != '-')
                            throw ReviewProblem("Invalid or incomplete diff. No comments can be sent.")
                        if (sign != ' ') {
                            val line = if (sign == '+') right else left
                            if (line !in 1..100000000)
                                throw ReviewProblem("Invalid line number in the patch.")
                            ids[++id] = ChangeLine(name, line, sign == '+', old ?: name)
                            buffer.append("[$id] ")
                        }
                        buffer.appendLine(row.take(8000))
                        if (sign != '+') { left++; removed-- }
                        if (sign != '-') { right++; added-- }
                        if (removed < 0 || added < 0)
                            throw ReviewProblem("Inconsistent change counts. No comments can be sent.")
                    }
                    if (rows.getOrNull(pos)?.startsWith("\\ ") == true) pos++
                }
                if (rows.drop(pos).any { it.isNotBlank() })
                    throw ReviewProblem("Unexpected data after the patch. No comments can be sent.")
                flush()
            }
            if (parts.isEmpty()) throw ReviewProblem("No supported changed text lines. Binary or unsupported files were skipped.")
            return ReviewPatch(parts, omitted)
        }
    }
}

internal data class PrSnapshot(
    val connection: IntegrationConnection, val scope: String, val number: String,
    val head: String, val target: String, val description: String, val raw: String,
    val binding: String, val policy: String
) {
    val identity = fingerprint(listOf(connection.baseUrl, scope, number, binding).joinToString("\n"))
    val patch by lazy { ReviewPatch.parse(raw) }

    fun plan(text: String, anchor: ChangeLine?): ReviewPlan {
        require(anchor == null || patch.parts.any { anchor in it.lines.values })
        return ReviewDraft(ReviewAction.COMMENT, scope, text, number = number, anchor = anchor)
            .plan(BITBUCKET, connection, listOf(ReviewTarget(scope, null)))
    }

    fun discussionKey(issue: Issue) = fingerprint(identity + issue.postKey() + patch.parts.first {
        issue.anchor in it.lines.values
    }.version)

    fun checkCurrent(fresh: PrSnapshot) {
        if (this != fresh) throw ReviewProblem("The PR or connection changed. Run Re-review before posting.")
    }

    companion object {
        suspend fun load(
            url: String, connection: IntegrationConnection, approval: ApprovedIntegration,
            get: suspend (IntegrationGet) -> ByteArray
        ): PrSnapshot {
            require(approval.provider == BITBUCKET && connection.enabled && connection.readResource && connection.readDiff)
            require(url.startsWith("https://", true))
            val target = IntegrationReader.resolveTarget(approval, url, null)
            val plan = IntegrationReader.plan(target, url, false, connection)
            val number = requireNotNull(plan.id)
            suspend fun metadata(): List<String> {
                currentCoroutineContext().ensureActive()
                val node = IntegrationPolicy.mapper.readTree(get(plan.requests.first()))
                require(node.path("id").asText() == number && node.path("state").asText() == "OPEN")
                fun revision(ref: String) = node.path(ref).path("latestCommit").asText().also {
                    require(it.matches(Regex("[0-9a-f]{40}|[0-9a-f]{64}")))
                }
                return listOf(revision("fromRef"), revision("toRef"),
                    node.path("title").asText("").take(300) + "\n" + node.path("description").asText("").take(2200))
            }
            val before = metadata()
            val raw = get(plan.requests.last()).decodeToString(throwOnInvalidSequence = true)
            if (before != metadata()) throw ReviewProblem("PR changed during download. Review again.")
            return PrSnapshot(connection, target.scope, number, before[0], before[1], before[2], raw,
                approval.credentialVersion, approval.digest)
        }
    }
}

internal enum class Severity { BLOCKER, HIGH, MEDIUM, LOW, SUGGESTION }

internal data class Issue(
    val anchor: ChangeLine, val level: Severity, val title: String, val impact: String,
    val evidence: String, val fix: String, val category: String, val prior: String = "",
    val strength: EvidenceStrength = EvidenceStrength.ASSUMPTION, val rule: String? = null
) {
    val key = fingerprint(anchor.path + "\n" + title.lowercase().replace(Regex("\\s+"), " ").trim() + "\n" + anchor.line)
    fun render(template: String) = renderReview(template, mapOf("severity" to level.name, "title" to title,
        "impact" to impact, "evidence" to evidence, "fix" to fix, "category" to category, "location" to anchor.label, "rule" to rule.orEmpty()))
}

internal fun renderReview(template: String, values: Map<String, String>): String =
    Regex("\\{([a-z]+)}").replace(template) { values[it.groupValues[1]] ?: it.value }

internal data class PriorIssue(val key: String, val path: String, val line: Int, val title: String)
internal data class PartResult(val findings: List<Issue>, val fixed: Map<String, String>, val tests: List<String>,
    val criteria: List<RequirementEvidence> = emptyList())

internal fun decodeReview(raw: String, part: ReviewPart, previous: List<PriorIssue>,
    requirements: List<String> = emptyList(), rule: String? = null): PartResult {
    val json = raw.trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
    val root = requireNotNull(IntegrationPolicy.mapper.readTree(json))
    val findings = root.path("findings")
    require(findings.isArray && findings.size() <= 16)
    fun text(value: com.fasterxml.jackson.databind.JsonNode, limit: Int = 700): String {
        require(value.isTextual)
        return value.asText().trim().also { s ->
            require(s.length in 1..limit && s.none { it.isISOControl() && it != '\n' || it.category == CharCategory.FORMAT })
        }
    }
    val valid = previous.filter { it.path == part.path }.map { it.key }.toSet()
    val issues = findings.map { item ->
        val id = item.path("id")
        require(id.isInt)
        val title = text(item.path("title"), 180)
        val linked = item.path("prior").asText("")
        require(linked.isEmpty() || linked in valid)
        val prior = linked.ifEmpty {
            previous.singleOrNull { it.path == part.path && it.title.equals(title, true) }?.key.orEmpty()
        }
        Issue(requireNotNull(part.lines[id.intValue()]), Severity.valueOf(text(item.path("severity")).uppercase()),
            title, text(item.path("impact")), text(item.path("evidence")),
            text(item.path("fix"), 1400), text(item.path("category"), 80), prior,
            if (item.path("strength").asText() == "DIRECT") EvidenceStrength.DIRECT else EvidenceStrength.ASSUMPTION,
            rule?.takeIf { item.path("rule").asText() == it })
    }.distinctBy { it.key }
    val fixed = root.path("fixed")
    val tests = root.path("tests")
    require(fixed.isArray && tests.isArray && tests.size() <= 8 && fixed.size() <= valid.size)
    val assessments = root.path("criteria")
    val criteria = if (assessments.isMissingNode) emptyList() else {
        require(assessments.isArray && assessments.size() <= requirements.size)
        assessments.map { item ->
            val number = item.path("number")
            val anchor = item.path("id")
            require(number.isInt && number.intValue() in 1..requirements.size && anchor.isInt)
            val status = Acceptance.valueOf(text(item.path("status")))
            require(status != Acceptance.UNVERIFIED)
            RequirementEvidence(requirements[number.intValue() - 1], status,
                requireNotNull(part.lines[anchor.intValue()]), text(item.path("reason"), 350))
        }.also { values -> require(values.distinctBy { it.requirement }.size == values.size) }
    }
    return PartResult(issues, fixed.associate {
        val key = text(it.path("prior"))
        require(key in valid && issues.none { issue -> issue.prior == key || issue.key == key })
        key to text(it.path("evidence"), 350)
    }, tests.map { text(it, 220) }, criteria)
}
