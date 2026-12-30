// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.actions

import com.intellij.notification.NotificationType
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.runInEdt
import com.intellij.openapi.components.service
import com.intellij.openapi.vcs.VcsDataKeys
import com.intellij.openapi.vcs.VcsException
import ee.carlrobert.codegpt.CodeGPTBundle
import ee.carlrobert.codegpt.Icons
import ee.carlrobert.codegpt.toolwindow.chat.ChatToolWindowContentManager
import ee.carlrobert.codegpt.ui.OverlayUtil
import ee.carlrobert.codegpt.ui.textarea.header.tag.GitCommitTagDetails
import ee.carlrobert.codegpt.util.GitUtil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class ExplainGitCommitAction : AnAction(
    CodeGPTBundle.get("action.explainGitCommit.title"),
    CodeGPTBundle.get("action.explainGitCommit.description"),
    Icons.DefaultSmall
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override fun getActionUpdateThread(): ActionUpdateThread {
        return ActionUpdateThread.BGT
    }

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabled = e.project != null &&
            e.getData(VcsDataKeys.VCS_REVISION_NUMBERS)?.isNotEmpty() == true
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val hashes = e.getData(VcsDataKeys.VCS_REVISION_NUMBERS).orEmpty().map { it.asString() }
        val selection = e.getData(com.intellij.vcs.log.VcsLogDataKeys.VCS_LOG_COMMIT_SELECTION)
            ?.commits?.map { it.root to it.hash.asString() }.orEmpty()
        if (hashes.isEmpty() && selection.isEmpty()) return

        scope.launch {
            val commits = try {
                val roots = GitUtil.roots(project)
                val groups = if (selection.isEmpty()) {
                    val root = roots.values.singleOrNull() ?: throw VcsException("Select a Git root.")
                    mapOf(root.root to hashes)
                } else selection.groupBy({ it.first }, { it.second })
                groups.flatMap { (folder, ids) ->
                    val entry = roots.entries.singleOrNull { it.value.root == folder }
                        ?: throw VcsException("Unknown Git root.")
                    GitUtil.getCommitsForHashes(project, entry.value, ids)
                        .map { GitCommitTagDetails(it.hash, it.fullMessage, entry.key) }
                }
            } catch (_: VcsException) {
                emptyList()
            }

            runInEdt {
                if (project.isDisposed) return@runInEdt
                if (commits.isEmpty()) {
                    OverlayUtil.showNotification("The selected Git commits could not be read locally.", NotificationType.WARNING)
                    return@runInEdt
                }
                val manager = project.service<ChatToolWindowContentManager>()
                manager.displayChatTab()
                manager.tryFindActiveChatTabPanel().orElseGet(manager::createNewTabPanel)
                    .addCommitReferences(commits)
            }
        }
    }
}
