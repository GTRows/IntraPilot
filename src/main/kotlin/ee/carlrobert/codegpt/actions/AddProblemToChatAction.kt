package ee.carlrobert.codegpt.actions

import com.intellij.analysis.problemsView.FileProblem
import com.intellij.analysis.problemsView.toolWindow.ProblemNode
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.PlatformCoreDataKeys
import com.intellij.openapi.components.service
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.text.StringUtil
import ee.carlrobert.codegpt.diagnostics.ProjectDiagnosticsService
import ee.carlrobert.codegpt.toolwindow.chat.ChatToolWindowPanel
import ee.carlrobert.codegpt.ui.textarea.header.tag.SelectedProblemTagDetails

class AddProblemToChatAction : DumbAwareAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(event: AnActionEvent) {
        event.presentation.isEnabledAndVisible = event.project?.let { project ->
            selectedProblem(event)?.provider?.project === project
        } == true
    }

    override fun actionPerformed(event: AnActionEvent) {
        val project = event.project ?: return
        val problem = selectedProblem(event) ?: return
        val tag = createTag(project, problem) ?: return
        activateIntraPilotPanel<ChatToolWindowPanel>(project) { panel ->
            panel.addContextTag(tag)
            panel.requestFocusForInput()
        }
    }

    private fun selectedProblem(event: AnActionEvent): FileProblem? {
        val node = event.getData(PlatformCoreDataKeys.SELECTED_ITEMS)?.singleOrNull() as? ProblemNode
        return node?.problem as? FileProblem
    }

    internal fun createTag(project: Project, problem: FileProblem): SelectedProblemTagDetails? {
        if (problem.provider.project !== project) return null
        val file = problem.file
        val path = project.service<ProjectDiagnosticsService>().selectedProblemPath(file) ?: return null
        val description = StringUtil.removeHtmlTags(problem.text, false)
            .lineSequence()
            .filter(String::isNotBlank)
            .joinToString(" ") { it.trim() }
            .take(2_048)
        if (description.isBlank()) return null
        return SelectedProblemTagDetails(
            file, path, problem.line, problem.column,
            null, description
        )
    }
}
