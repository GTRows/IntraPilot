package ee.carlrobert.codegpt.agent.tools

import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import ee.carlrobert.codegpt.integrations.*
import ee.carlrobert.codegpt.settings.hooks.HookManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable

internal class PullRequestTool(
    private val project: Project,
    sessionId: String,
    hookManager: HookManager,
    private val confirm: suspend (String, String) -> Boolean
) : BaseTool<PullRequestTool.Args, String>(
    name = "PullRequest",
    description = "Only on an explicit user request. action=create opens a pull/merge request between " +
        "existing branches. Provide title, target branch and text (description). source defaults to the " +
        "current branch when unambiguous. action=comment posts text to a PR number. " +
        "provider is Bitbucket, GitHub or GitLab. Omit only when unique. repository is project/repo, " +
        "never a URL. Ask the user if ambiguous. Each send requires an IDE preview and approval. " +
        "No push, approval, merge or delete. Never retry a rejected or uncertain result.",
    workingDirectory = project.basePath.orEmpty(), hookManager = hookManager, sessionId = sessionId,
    argsClass = Args::class, resultClass = String::class
) {
    @Serializable
    data class Args(
        val action: String, val text: String, val provider: String = "", val repository: String = "",
        val title: String = "", val source: String = "", val target: String = "", val number: Long? = null
    )

    override suspend fun doExecute(args: Args): String = withContext(Dispatchers.IO) {
        var accepted = false
        try {
            val action = ReviewAction.valueOf(args.action.uppercase())
            val provider = ReviewRequests.enabledProviders(action).singleOrNull {
                args.provider.isBlank() || args.provider.equals(it.name, true)
            } ?: return@withContext "Choose one enabled review provider with permission for this action."
            val settings = service<IntegrationSettings>()
            val connection = settings.connection(provider)
            val base = IntegrationPolicy.parseBase(connection.baseUrl)
            val draft = ReviewDraft(action, args.repository, args.text, args.title, args.source, args.target,
                args.number?.toString().orEmpty())
            val targets = if (connection.scope.isEmpty() || action == ReviewAction.CREATE && args.source.isEmpty())
                ReviewRequests.projectTargets(project, provider, base) else emptyList()
            val plan = draft.plan(provider, connection, targets)
            val grant = IntegrationPolicy.reviewGrant(plan, connection)
            plan.confirmAndSend(confirm) {
                check(!project.isDisposed)
                accepted = true
                IntegrationReader.submitReview(plan, connection, grant)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (issue: IntegrationIssue) {
            if ((issue.status ?: 0) in 400..499) "Review request refused (HTTP ${issue.status}). Check permissions and branches."
            else if (accepted) "Delivery unconfirmed. Check the repository before trying again. Do not retry."
            else "No request sent. Check the integration token and review permissions."
        } catch (_: Exception) {
            if (accepted) "Delivery unconfirmed. Check the repository before trying again. Do not retry."
            else "Nothing sent. Check the configured repository, action permissions, branch names or PR number. " +
                "Use existing branches, plain text and no quick commands. Ask the user for missing details."
        }
    }

    override fun createDeniedResult(originalArgs: Args, deniedReason: String) = "Review action denied. Do not retry."
}
