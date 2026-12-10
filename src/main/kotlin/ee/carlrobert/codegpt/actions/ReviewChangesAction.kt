// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.actions

import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.vcs.changes.Change
import com.intellij.vcs.commit.CommitWorkflowUi
import ee.carlrobert.codegpt.completions.CompletionService
import ee.carlrobert.codegpt.completions.ConversationType
import ee.carlrobert.codegpt.conversations.message.Message
import ee.carlrobert.codegpt.settings.service.FeatureType
import ee.carlrobert.codegpt.toolwindow.chat.ChatToolWindowContentManager

open class ReviewChangesAction : BaseCommitWorkflowAction(FeatureType.CHAT) {

    override fun getTitle(commitWorkflowUi: CommitWorkflowUi): String {
        return "Review Code Changes"
    }

    override fun performAction(
        project: Project,
        commitWorkflowUi: CommitWorkflowUi,
        gitDiff: String,
        includedChanges: List<Change>,
    ) {
        project.service<ChatToolWindowContentManager>().sendMessageInNewTab(
            Message(
                buildString {
                    appendLine("Review the selected changes for bugs, regressions, security risks, and missing tests.")
                    appendLine("Give actionable findings with file and line when available. If you find no issues, say so.")
                    appendLine("Do not generate a commit message.")
                    appendLine("```diff")
                    appendLine(gitDiff)
                    appendLine("```")
                }
            ).apply {
                referencedFilePaths = includedChanges
                    .mapNotNull { it.virtualFile?.path }
            }, ConversationType.REVIEW_CHANGES
        )
    }
}
class ReviewAndGenerateCommitMessageAction : ReviewChangesAction() {
    override fun getTitle(commitWorkflowUi: CommitWorkflowUi): String = "Review and Suggest Commit Message"

    override fun missingModelFeatures(): List<FeatureType> = super.missingModelFeatures() +
        listOfNotNull(FeatureType.COMMIT_MESSAGE.takeUnless { CompletionService.isRequestAllowed(it) })

    override fun performAction(
        project: Project,
        commitWorkflowUi: CommitWorkflowUi,
        gitDiff: String,
        includedChanges: List<Change>,
    ) {
        super.performAction(project, commitWorkflowUi, gitDiff, includedChanges)
        GenerateCommitMessageAction().performAction(project, commitWorkflowUi, gitDiff, includedChanges)
    }
}
