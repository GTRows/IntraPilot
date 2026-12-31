// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.toolwindow

import ee.carlrobert.codegpt.ui.PilotIcon
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowType
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.ui.content.ContentManagerEvent
import com.intellij.ui.content.ContentManagerListener
import ee.carlrobert.codegpt.CodeGPTBundle
import ee.carlrobert.codegpt.actions.OpenSettingsAction
import ee.carlrobert.codegpt.toolwindow.agent.AgentToolWindowPanel
import ee.carlrobert.codegpt.toolwindow.chat.ChatToolWindowPanel
import ee.carlrobert.codegpt.toolwindow.history.ChatHistoryToolWindow
import javax.swing.JComponent

internal object ProxyAIToolWindowFactoryImpl {

    @JvmStatic
    fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        toolWindow.stripeTitle = "IntraPilot"
        toolWindow.title = "IntraPilot"
        val detach = object : AnAction(CodeGPTBundle.get("ui.layout.detach"), null, PilotIcon.WINDOW) {
            override fun actionPerformed(e: AnActionEvent) {
                val type = if (toolWindow.type == ToolWindowType.WINDOWED) ToolWindowType.DOCKED else ToolWindowType.WINDOWED
                toolWindow.setType(type) { toolWindow.show() }
            }

            override fun update(e: AnActionEvent) {
                val windowed = toolWindow.type == ToolWindowType.WINDOWED
                e.presentation.text = CodeGPTBundle.get(if (windowed) "ui.layout.dock" else "ui.layout.detach")
                e.presentation.icon = if (windowed) PilotIcon.SIDEBAR else PilotIcon.WINDOW
            }

            override fun getActionUpdateThread() = ActionUpdateThread.EDT
        }
        toolWindow.setTitleActions(listOf(detach, OpenSettingsAction()))
        val agentToolWindowPanel = AgentToolWindowPanel(project).also {
            Disposer.register(toolWindow.disposable, it)
        }
        val chatToolWindowPanel = ChatToolWindowPanel(project, toolWindow.disposable)
        val chatHistoryToolWindow = ChatHistoryToolWindow(project, chatToolWindowPanel.chatTabbedPane)
        val chatHistoryPanel = chatHistoryToolWindow.getContent()

        addContent(toolWindow, agentToolWindowPanel, CodeGPTBundle.get("settings.navigation.agent"), PilotIcon.AGENT)
        addContent(toolWindow, chatToolWindowPanel, CodeGPTBundle.get("ui.chat.tab"), PilotIcon.CHAT)
        addContent(toolWindow, chatHistoryPanel, CodeGPTBundle.get("ui.history.tab"), PilotIcon.HISTORY)
        addContent(toolWindow, ee.carlrobert.codegpt.integrations.ReviewInboxPanel(project), "PR Reviews",
            com.intellij.icons.AllIcons.Vcs.Branch)

        toolWindow.addContentManagerListener(object : ContentManagerListener {
            override fun selectionChanged(event: ContentManagerEvent) {
                if (event.content.component === chatHistoryPanel && event.content.isSelected) {
                    chatHistoryToolWindow.refresh()
                }

                if (event.content.component === agentToolWindowPanel && !event.content.isSelected) {
                    agentToolWindowPanel.getTabbedPane().onTabHidden()
                }
            }
        })
    }

    private fun addContent(toolWindow: ToolWindow, panel: JComponent, displayName: String, symbol: javax.swing.Icon) {
        val contentManager = toolWindow.contentManager
        contentManager.addContent(contentManager.factory.createContent(panel, displayName, false).apply {
            icon = symbol
            putUserData(ToolWindow.SHOW_CONTENT_ICON, true)
        })
    }
}
