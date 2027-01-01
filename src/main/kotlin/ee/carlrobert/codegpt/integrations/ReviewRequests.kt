package ee.carlrobert.codegpt.integrations

import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import ee.carlrobert.codegpt.integrations.IntegrationProvider.*
import git4idea.repo.GitRepositoryManager
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.net.URI

internal enum class ReviewAction { CREATE, COMMENT }

internal data class ReviewTarget(val repository: String, val branch: String?)

internal data class ReviewDraft(
    val action: ReviewAction,
    val repository: String,
    val text: String,
    val title: String = "",
    val source: String = "",
    val target: String = "",
    val number: String = "",
    val anchor: ChangeLine? = null
) {
    fun plan(provider: IntegrationProvider, connection: IntegrationConnection, repositories: List<ReviewTarget>): ReviewPlan {
        require(connection.allowsReview(provider, action))
        val base = IntegrationPolicy.parseBase(connection.baseUrl)
        val candidates = repositories.filter { connection.filters.accepts(it.repository) && (repository.isEmpty() || repository == it.repository) }
        val scope = connection.scope.ifEmpty {
            require(provider == BITBUCKET)
            requireNotNull(candidates.map { it.repository }.distinct().singleOrNull()) {
                "Select a matching project repository or configure a repository in Connections."
            }
        }
        IntegrationPolicy.validateScope(provider, scope)
        require(repository.isEmpty() || repository == scope)
        val create = action == ReviewAction.CREATE
        require(anchor == null || (!create && provider == BITBUCKET && anchor.line > 0))
        val from = if (create && source.isEmpty()) {
            requireNotNull(candidates.filter { it.repository == scope }.map { it.branch }.distinct().singleOrNull())
        } else source
        if (create) {
            require(number.isEmpty() && title.isNotBlank() && title.length <= 200 && '\n' !in title)
            require(validBranch(from) && validBranch(target) && from != target)
        } else {
            require(title.isEmpty() && source.isEmpty() && target.isEmpty() && text.isNotBlank())
            require(IntegrationPolicy.identifier.matches(number))
        }
        require(text.length <= 8000)
        for (value in listOf(title, text)) {
            require(value.none { (it.isISOControl() && it != '\n') || it.category == CharCategory.FORMAT ||
                it == '\u2028' || it == '\u2029' })
            if (provider == GITLAB) require(value.lineSequence().none { it.trimStart().startsWith("/") })
        }
        val payload = IntegrationPolicy.mapper.createObjectNode()
        val path = when (provider) {
            BITBUCKET -> {
                val (project, repo) = scope.split('/')
                val root = "/rest/api/1.0/projects/$project/repos/$repo/pull-requests"
                if (create) {
                    payload.put("title", title).put("description", text)
                    for ((key, branch) in listOf("fromRef" to from, "toRef" to target)) {
                        payload.putObject(key).put("id", "refs/heads/$branch")
                            .putObject("repository").put("slug", repo).putObject("project").put("key", project)
                    }
                    root
                } else {
                    payload.put("text", text)
                    if (anchor != null) payload.set<com.fasterxml.jackson.databind.JsonNode>("anchor", anchor.anchor())
                    "$root/$number/comments"
                }
            }
            GITHUB -> {
                val root = "/api/v3/repos/$scope/pulls"
                payload.put("body", text)
                if (create) {
                    payload.put("title", title).put("head", from).put("base", target)
                    root
                } else {
                    payload.put("event", "COMMENT")
                    "$root/$number/reviews"
                }
            }
            GITLAB -> {
                val root = "/api/v4/projects/${scope.replace("/", "%2F")}/merge_requests"
                if (create) {
                    payload.put("title", title).put("description", text)
                        .put("source_branch", from).put("target_branch", target)
                    root
                } else {
                    payload.put("body", text)
                    "$root/$number/notes"
                }
            }
            CONFLUENCE -> error("Unsupported provider")
        }
        val operation = if (!create) "Post review comment" else if (provider == GITLAB)
            "Create merge request" else "Create pull request"
        val details = buildString {
            appendLine("$operation on ${provider.label}")
            appendLine("Server: $base")
            appendLine("Repository: $scope")
            if (!create) appendLine("Request: #$number")
            if (anchor != null) appendLine("Changed line: " + anchor.label)
            if (create) {
                appendLine("Source: $from")
                appendLine("Target: $target")
                appendLine("Title: $title")
                appendLine("Description:")
            } else appendLine("Comment:")
            append(text)
        }
        return ReviewPlan(provider, action, URI(base.toASCIIString() + path), scope, operation,
            details, IntegrationPolicy.mapper.writeValueAsString(payload))
    }

    private fun validBranch(name: String) = name.matches(Regex("[a-zA-Z0-9_][a-zA-Z0-9_./-]{0,199}")) &&
        ".." !in name && name.split('/').all { it.isNotEmpty() && !it.startsWith('.') &&
            !it.endsWith('.') && !it.endsWith(".lock") } && name != "HEAD" && !name.startsWith("refs/")
}

internal class ReviewPlan(
    val provider: IntegrationProvider, val action: ReviewAction, val uri: URI, val repository: String,
    val operation: String, val preview: String, val json: String
) {
    private val used = java.util.concurrent.atomic.AtomicBoolean()

    fun result(bytes: ByteArray): String {
        val response = IntegrationPolicy.mapper.readTree(bytes)
        val field = when {
            action == ReviewAction.COMMENT -> "id"
            provider == GITHUB -> "number"
            provider == GITLAB -> "iid"
            else -> "id"
        }
        val id = response.path(field)
        require(id.isIntegralNumber && IntegrationPolicy.identifier.matches(id.asText()))
        return if (action == ReviewAction.CREATE) "Created #$id in $repository."
        else "Comment posted in $repository. Comment ID $id."
    }

    suspend fun confirmAndSend(
        confirm: suspend (String, String) -> Boolean,
        post: suspend () -> ByteArray
    ): String {
        currentCoroutineContext().ensureActive()
        check(used.compareAndSet(false, true))
        if (!confirm(operation, preview)) return "Rejected. Nothing sent. Do not retry."
        currentCoroutineContext().ensureActive()
        return result(post())
    }
}

internal object ReviewRequests {
    fun enabledProviders(action: ReviewAction): List<IntegrationProvider> {
        val settings = service<IntegrationSettings>()
        return IntegrationProvider.entries.filter { settings.connection(it).allowsReview(it, action) }
    }

    fun enabled() = ReviewAction.entries.any { enabledProviders(it).isNotEmpty() }

    fun projectTargets(project: Project, provider: IntegrationProvider, base: URI): List<ReviewTarget> =
        project.service<GitRepositoryManager>().repositories.flatMap { repo ->
            repo.remotes.flatMap { it.urls }.mapNotNull { remote ->
                val scope = if (provider == BITBUCKET) IntegrationReader.remoteRepository(base, remote)
                else runCatching {
                    val uri = URI(remote)
                    require(uri.scheme == "https" && uri.rawAuthority == base.rawAuthority &&
                        uri.rawPath.startsWith(base.rawPath + "/"))
                    IntegrationPolicy.validateScope(provider, uri.rawPath.removePrefix(base.rawPath + "/").removeSuffix(".git"))
                }.getOrNull()
                scope?.let { ReviewTarget(it, repo.currentBranchName) }
            }
        }.distinct()
}
