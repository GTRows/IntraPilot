// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.toolwindow.agent

import ee.carlrobert.codegpt.CodeGPTBundle
import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.*
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.SimpleToolWindowPanel
import com.intellij.openapi.util.Disposer
import com.intellij.util.ui.components.BorderLayoutPanel
import ee.carlrobert.codegpt.agent.AgentRunMode
import ee.carlrobert.codegpt.agent.AgentProjectRuleSource
import ee.carlrobert.codegpt.agent.tools.ModelFileAccess
import ee.carlrobert.codegpt.conversations.Conversation
import ee.carlrobert.codegpt.toolwindow.ToolWindowInitialState
import java.awt.CardLayout
import java.util.*
import javax.swing.JComponent
import javax.swing.JPanel

class AgentToolWindowPanel(
    private val project: Project
) : SimpleToolWindowPanel(true), Disposable {

    companion object {
        private const val LANDING_CARD = "LANDING"
        private const val TABS_CARD = "TABS"
    }

    private val contentManager = project.service<AgentToolWindowContentManager>()
    private val tabbedPane = contentManager.initializeTabbedPane()
    private val centerLayout = CardLayout()
    private val centerPanel = JPanel(centerLayout)
    private var landingPanel: AgentToolWindowTabPanel? = null

    init {
        tabbedPane.setTabLifecycleCallbacks(
            onTabsOpened = { showTabsView() },
            onAllTabsClosed = { showLandingView() }
        )
        centerPanel.add(tabbedPane, TABS_CARD)
        toolbar = createToolbar()
        setContent(centerPanel)
        showLandingView()
    }

    private fun createToolbar(): JComponent {
        val actionGroup = DefaultActionGroup().apply {
            add(object : AnAction(
                CodeGPTBundle.get("ui.agent.newAgent"),
                CodeGPTBundle.get("ui.agent.createANewAgentSession"),
                AllIcons.General.Add
            ) {
                override fun actionPerformed(e: AnActionEvent) {
                    contentManager.createNewAgentTab()
                }

                override fun getActionUpdateThread(): ActionUpdateThread {
                    return ActionUpdateThread.EDT
                }
            })

            add(object : AnAction(
                CodeGPTBundle.get("ui.agent.temporaryAgent"),
                CodeGPTBundle.get("ui.agent.startAnAgentSessionWhoseHistoryIsKeptOnlyWhileItsTabIsOpen"),
                AllIcons.General.History
            ) {
                override fun displayTextInToolbar(): Boolean = true

                override fun actionPerformed(e: AnActionEvent) {
                    contentManager.createNewAgentTab(temporary = true)
                }

                override fun getActionUpdateThread() = ActionUpdateThread.EDT
            })
            add(object : AnAction(
                CodeGPTBundle.get("ui.agent.newPlan"),
                CodeGPTBundle.get("ui.agent.newPlan.description"),
                AllIcons.Actions.Edit
            ) {
                override fun displayTextInToolbar(): Boolean = true

                override fun actionPerformed(e: AnActionEvent) {
                    val session = AgentSession(
                        sessionId = UUID.randomUUID().toString(),
                        conversation = Conversation().apply { isTemporary = true },
                        displayName = CodeGPTBundle.get("ui.agent.plan"),
                        mode = AgentRunMode.PLAN
                    )
                    contentManager.createNewAgentTab(session).requestFocusForTextArea()
                }

                override fun getActionUpdateThread() = ActionUpdateThread.EDT
            })
            add(object : AnAction(
                CodeGPTBundle.get("ui.agent.newWithAgentsRules"),
                CodeGPTBundle.get("ui.agent.newWithAgentsRules.description"),
                AllIcons.Actions.Edit
            ) {
                override fun actionPerformed(e: AnActionEvent) {
                    val source = AgentProjectRuleSource.AGENTS
                    val path = ModelFileAccess.projectPath(project, source.fileName)
                    if (path == null || !java.nio.file.Files.isRegularFile(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                        com.intellij.openapi.ui.Messages.showWarningDialog(
                            project,
                            CodeGPTBundle.get("ui.agent.agentsRulesUnavailable"),
                            CodeGPTBundle.get("ui.agent.newWithAgentsRules")
                        )
                        return
                    }
                    val session = AgentSession(UUID.randomUUID().toString(), Conversation(), ruleSource = source)
                    contentManager.createNewAgentTab(session).requestFocusForTextArea()
                }

                override fun getActionUpdateThread() = ActionUpdateThread.EDT
            })
            add(object : AnAction(
                CodeGPTBundle.get("ui.agent.resetCurrentAgent"),
                CodeGPTBundle.get("ui.agent.clearAllMessagesAndResetTheCurrentAgentView"),
                AllIcons.General.Reset
            ) {
                override fun actionPerformed(e: AnActionEvent) {
                    contentManager.resetCurrentlyActiveTab()
                }

                override fun getActionUpdateThread(): ActionUpdateThread {
                    return ActionUpdateThread.EDT
                }
            })
        }

        val toolbar = ActionManager.getInstance()
            .createActionToolbar("AgentToolWindow", actionGroup, true)
        toolbar.targetComponent = this
        return BorderLayoutPanel().addToLeft(toolbar.component)
    }

    fun getTabbedPane(): AgentToolWindowTabbedPane = tabbedPane

    fun requestFocusForInput() {
        (contentManager.getActiveTabPanel() ?: landingPanel)?.requestFocusForTextArea()
    }

    private fun showTabsView() {
        disposeLandingPanel()
        centerLayout.show(centerPanel, TABS_CARD)
    }

    private fun showLandingView() {
        disposeLandingPanel()
        val panel = createLandingPanel()
        landingPanel = panel
        centerPanel.add(panel, LANDING_CARD)
        centerLayout.show(centerPanel, LANDING_CARD)
        panel.requestFocusForTextArea()
        centerPanel.revalidate()
        centerPanel.repaint()
    }

    private fun createLandingPanel(): AgentToolWindowTabPanel {
        val draftSession = AgentSession(
            sessionId = UUID.randomUUID().toString(),
            conversation = Conversation()
        )
        return AgentToolWindowTabPanel(
            project = project,
            agentSession = draftSession,
            initialMessageSubmitHandler = { message ->
                val initialState = ToolWindowInitialState(
                    conversation = draftSession.conversation,
                    tags = message.tags
                )
                disposeLandingPanel()
                val panel = contentManager.createNewAgentTab(draftSession)
                panel.restoreDraftState(initialState)
                panel.submitMessage(message)
            }
        )
    }

    private fun disposeLandingPanel() {
        val current = landingPanel ?: return
        centerPanel.remove(current)
        Disposer.dispose(current)
        landingPanel = null
    }

    private fun currentSession(): AgentSession? {
        return landingPanel?.getAgentSession()
            ?: contentManager.getActiveTabPanel()?.getAgentSession()
    }

    override fun dispose() {
        tabbedPane.setTabLifecycleCallbacks(onTabsOpened = {}, onAllTabsClosed = {})
        disposeLandingPanel()
        tabbedPane.dispose()
    }
}
