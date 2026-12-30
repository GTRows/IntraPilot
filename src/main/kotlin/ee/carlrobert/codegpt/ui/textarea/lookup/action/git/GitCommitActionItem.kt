// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.ui.textarea.lookup.action.git

import com.intellij.icons.AllIcons
import com.intellij.openapi.project.Project
import ee.carlrobert.codegpt.ui.textarea.UserInputPanel
import ee.carlrobert.codegpt.ui.textarea.header.tag.GitCommitTagDetails
import ee.carlrobert.codegpt.ui.textarea.lookup.action.AbstractLookupActionItem
import ee.carlrobert.codegpt.util.GitUtil

class GitCommitActionItem(
    private val gitCommit: GitUtil.CommitSummary,
    private val repository: String,
) : AbstractLookupActionItem() {

    val description: String = gitCommit.hash.take(6)

    override val displayName: String = "$repository / " + gitCommit.subject
    override val icon = AllIcons.Vcs.CommitNode

    override fun execute(project: Project, userInputPanel: UserInputPanel) {
        userInputPanel.addTag(GitCommitTagDetails(gitCommit.hash, gitCommit.fullMessage, repository))
    }
}
