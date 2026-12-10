package ee.carlrobert.codegpt.actions

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindowManager
import ee.carlrobert.codegpt.toolwindow.agent.AgentToolWindowPanel
import ee.carlrobert.codegpt.toolwindow.chat.ChatToolWindowPanel
import javax.swing.JComponent

abstract class FocusToolWindowInputAction : DumbAwareAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(event: AnActionEvent) {
        event.presentation.isEnabled = event.project != null
    }

    final override fun actionPerformed(event: AnActionEvent) {
        event.project?.let(::focusInput)
    }

    protected abstract fun focusInput(project: Project)
}

class FocusAgentInputAction : FocusToolWindowInputAction() {
    override fun focusInput(project: Project) {
        activateIntraPilotPanel<AgentToolWindowPanel>(project) { it.requestFocusForInput() }
    }
}

class FocusChatInputAction : FocusToolWindowInputAction() {
    override fun focusInput(project: Project) {
        activateIntraPilotPanel<ChatToolWindowPanel>(project) { it.requestFocusForInput() }
    }
}

internal inline fun <reified T : JComponent> activateIntraPilotPanel(
    project: Project,
    crossinline onSelected: (T) -> Unit
) {
    val toolWindow = ToolWindowManager.getInstance(project).getToolWindow("ProxyAI") ?: return
    toolWindow.activate {
        if (project.isDisposed) return@activate
        val manager = toolWindow.contentManager
        val content = manager.contents.firstOrNull { it.component is T } ?: return@activate
        manager.setSelectedContent(content)
        onSelected(content.component as T)
    }
}
