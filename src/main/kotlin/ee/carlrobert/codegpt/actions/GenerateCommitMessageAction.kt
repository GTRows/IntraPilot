// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.actions

import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.vcs.changes.Change
import com.intellij.vcs.commit.CommitWorkflowUi
import ee.carlrobert.codegpt.completions.CommitMessageCompletionParameters
import ee.carlrobert.codegpt.settings.prompts.CommitMessageTemplate

class GenerateCommitMessageAction : BaseCommitWorkflowAction() {

    override fun getTitle(commitWorkflowUi: CommitWorkflowUi): String {
        return "Suggest Commit Message"
    }

    override fun performAction(
        project: Project,
        commitWorkflowUi: CommitWorkflowUi,
        gitDiff: String,
        includedChanges: List<Change>,
    ) {
        CommitMessageEventListener(project, commitWorkflowUi).submit(
            CommitMessageCompletionParameters(
                gitDiff,
                project.service<CommitMessageTemplate>().getSystemPrompt()
            )
        )
    }
}
