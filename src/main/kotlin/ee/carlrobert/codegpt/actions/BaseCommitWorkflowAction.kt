// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.actions

import com.intellij.notification.Notification
import com.intellij.notification.NotificationType
import com.intellij.notification.Notifications
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.service
import com.intellij.openapi.diff.impl.patch.IdeaTextPatchBuilder
import com.intellij.openapi.diff.impl.patch.UnifiedDiffWriter
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.vcs.VcsDataKeys
import com.intellij.openapi.vcs.changes.Change
import com.intellij.vcs.commit.CommitWorkflowUi
import ee.carlrobert.codegpt.CodeGPTBundle
import ee.carlrobert.codegpt.EncodingManager
import ee.carlrobert.codegpt.codecompletions.CompletionProgressNotifier
import ee.carlrobert.codegpt.completions.CompletionError
import ee.carlrobert.codegpt.completions.CommitMessageCompletionParameters
import ee.carlrobert.codegpt.completions.CompletionStreamEventListener
import ee.carlrobert.codegpt.completions.CompletionService
import ee.carlrobert.codegpt.settings.models.ModelSettingsConfigurable
import ee.carlrobert.codegpt.settings.service.FeatureType
import ee.carlrobert.codegpt.ui.OverlayUtil
import ee.carlrobert.codegpt.util.GitUtil
import ee.carlrobert.codegpt.util.GitUtil.getProjectRepository
import ee.carlrobert.codegpt.util.ThinkingOutputParser
import git4idea.repo.GitRepository
import java.io.StringWriter
import java.nio.file.Path

abstract class BaseCommitWorkflowAction(
    private val feature: FeatureType = FeatureType.COMMIT_MESSAGE,
) : DumbAwareAction() {

    companion object {
        const val MAX_TOKEN_COUNT_WARNING: Int = 16392
    }

    abstract fun getTitle(commitWorkflowUi: CommitWorkflowUi): String

    abstract fun performAction(
        project: Project,
        commitWorkflowUi: CommitWorkflowUi,
        gitDiff: String,
        includedChanges: List<Change>,
    )

    override fun update(event: AnActionEvent) {
        val workflow = event.getData(VcsDataKeys.COMMIT_WORKFLOW_UI)
        val requestAllowed = missingModelFeatures().isEmpty()
        event.presentation.isEnabled = workflow != null && workflow.getIncludedChanges().isNotEmpty()
        if (workflow != null) {
            event.presentation.text = getTitle(workflow)
        }
        event.presentation.description = if (requestAllowed) null else "Open IntraPilot Models to configure the required model"
    }

    protected open fun missingModelFeatures(): List<FeatureType> =
        listOf(feature).filterNot { CompletionService.isRequestAllowed(it) }

    override fun actionPerformed(event: AnActionEvent) {
        val project: Project = event.project ?: return
        val commitWorkflowUi = event.getData(VcsDataKeys.COMMIT_WORKFLOW_UI) ?: return
        val includedChanges = commitWorkflowUi.getIncludedChanges().toList()
        if (includedChanges.isEmpty()) return
        val missingFeatures = missingModelFeatures()
        if (missingFeatures.isNotEmpty()) {
            val roles = missingFeatures.joinToString(", ") {
                when (it) {
                    FeatureType.COMMIT_MESSAGE -> "Commit messages"
                    FeatureType.CHAT -> "Chat"
                    else -> it.name
                }
            }
            if (Messages.showOkCancelDialog(
                    project,
                    "Choose an approved model for $roles in IntraPilot Models, then run this action again.",
                    "IntraPilot Model Setup",
                    "Open Models",
                    "Cancel",
                    Messages.getInformationIcon()
                ) == Messages.OK
            ) {
                ShowSettingsUtil.getInstance().showSettingsDialog(project, ModelSettingsConfigurable::class.java)
            }
            return
        }

        object : Task.Backgroundable(project, "Preparing Commit Diff", true) {
            private var gitDiff: String? = null
            private var tokenCount: Int = 0

            override fun run(indicator: ProgressIndicator) {
                indicator.text = "Generating diff for selected changes"
                gitDiff = getDiff(project, includedChanges)
                tokenCount = service<EncodingManager>().countTokens(gitDiff.orEmpty())
            }

            override fun onSuccess() {
                val diff = gitDiff ?: return
                if (tokenCount > MAX_TOKEN_COUNT_WARNING
                    && OverlayUtil.showTokenSoftLimitWarningDialog(tokenCount) != Messages.OK
                ) {
                    return
                }

                if (project.isDisposed || missingModelFeatures().isNotEmpty()) return
                try {
                    performAction(project, commitWorkflowUi, diff, includedChanges)
                } catch (_: IllegalStateException) {
                    onThrowable(IllegalStateException("The selected IntraPilot model is unavailable for this action."))
                }
            }

            override fun onThrowable(error: Throwable) {
                Notifications.Bus.notify(
                    Notification(
                        "proxyai.notification.group",
                        "IntraPilot",
                        error.message ?: "Unable to create git diff",
                        NotificationType.ERROR
                    ),
                    project
                )
            }
        }.queue()
    }

    override fun getActionUpdateThread(): ActionUpdateThread {
        return ActionUpdateThread.EDT
    }

    private fun getDiff(project: Project, includedChanges: List<Change>): String {
        return generateDiff(
            project,
            includedChanges,
            getRepository(project).root.toNioPath()
        )
    }

    private fun getRepository(project: Project): GitRepository {
        return getProjectRepository(project)
            ?: throw IllegalStateException("No repository found for the project.")
    }

    private fun generateDiff(
        project: Project,
        includedChanges: List<Change>,
        repositoryPath: Path
    ): String = runCatching {
        GitUtil.requireProjectChanges(project, includedChanges)
        val filePatches = IdeaTextPatchBuilder.buildPatch(
            project,
            includedChanges,
            repositoryPath,
            false,
            true
        )

        StringWriter().apply {
            UnifiedDiffWriter.write(
                null,
                repositoryPath,
                filePatches,
                this,
                "\n",
                null,
                null
            )
        }.toString()
    }.getOrElse { e ->
        throw RuntimeException("Unable to create git diff", e)
    }
}

class CommitMessageEventListener(
    private val project: Project,
    private val commitWorkflowUi: CommitWorkflowUi
) : CompletionStreamEventListener {

    private val messageBuilder = StringBuilder()
    private val thinkingOutputParser = ThinkingOutputParser()
    private var progress: AutoCloseable? = null

    fun submit(params: CommitMessageCompletionParameters) {
        progress = CompletionProgressNotifier.begin(
            project,
            CodeGPTBundle.get("requestProgress.commitMessage")
        )
        withCommitMessageUi { it.startLoading() }
        try {
            service<CompletionService>().getCommitMessage(params, this)
        } catch (ex: Exception) {
            stopLoading()
            throw ex
        }
    }

    override fun onOpen() = Unit

    override fun onMessage(message: String) {
        val processedChunk = thinkingOutputParser.processChunk(message)
        if (processedChunk.isNotEmpty()) {
            messageBuilder.append(processedChunk)
            updateCommitMessage(messageBuilder.toString())
        }
    }

    override fun onComplete(messageBuilder: StringBuilder) {
        if (this.messageBuilder.isEmpty() && messageBuilder.isNotEmpty()) {
            val processedMessage = ThinkingOutputParser().processChunk(messageBuilder.toString())
            if (processedMessage.isNotEmpty()) {
                this.messageBuilder.append(processedMessage)
            }
        }

        if (this.messageBuilder.isNotEmpty()) {
            updateCommitMessage(this.messageBuilder.toString())
        }
        stopLoading()
    }

    override fun onError(error: CompletionError, ex: Throwable) {
        Notifications.Bus.notify(
            Notification(
                "proxyai.notification.group",
                "IntraPilot",
                error.message,
                NotificationType.ERROR
            )
        )
        stopLoading()
    }

    override fun onCancelled(messageBuilder: StringBuilder) {
        stopLoading()
    }

    private fun stopLoading() {
        progress?.close()
        withCommitMessageUi { it.stopLoading() }
    }

    private fun updateCommitMessage(message: String?) {
        withCommitMessageUi {
            WriteCommandAction.runWriteCommandAction(project) {
                it.setText(message)
            }
        }
    }

    private fun withCommitMessageUi(action: (com.intellij.vcs.commit.CommitMessageUi) -> Unit) {
        ApplicationManager.getApplication().invokeLater {
            action(commitWorkflowUi.commitMessageUi)
        }
    }
}
