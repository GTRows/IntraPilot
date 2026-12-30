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
import ee.carlrobert.codegpt.conversations.Conversation
import ee.carlrobert.codegpt.toolwindow.agent.ui.AgentToolWindowLandingPanel
import ee.carlrobert.codegpt.ui.PilotIcon
import com.intellij.ide.util.PropertiesComponent
import com.intellij.util.ui.JBUI
import java.awt.CardLayout
import java.awt.BorderLayout
import java.util.*
import javax.swing.JComponent
import javax.swing.JPanel

internal data class AgentLayout(val history: Int, val details: Int, val overlay: Boolean) {
    companion object {
        fun resolve(width: Int, drawer: Boolean, medium: Boolean, left: Boolean, right: Boolean): AgentLayout {
            val wide = width >= 900
            val narrow = width < 500
            val showHistory = if (wide) left else if (narrow) drawer else medium
            val history = when {
                !showHistory -> 0
                narrow -> width
                else -> (width / 4).coerceIn(196, 254).coerceAtMost(width - 300)
            }
            return AgentLayout(history, if (wide && right) (width / 5).coerceIn(208, 288) else 0, narrow && drawer)
        }
    }
}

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
    private val prefs = PropertiesComponent.getInstance()
    private var drawer = false
    private var medium = prefs.getBoolean("intrapilot.layout.medium", false)
    private var left = prefs.getBoolean("intrapilot.layout.history", true)
    private var right = prefs.getBoolean("intrapilot.layout.details", true)
    private var rail: AgentToolWindowLandingPanel? = null
    private val detailsToolbar = createDetailsToolbar()

    private val workspace = object : JPanel(BorderLayout()) {
        override fun doLayout() {
            detailsToolbar.isVisible = width >= JBUI.scale(900)
            val scale = JBUI.scale(100) / 100f
            if (width >= JBUI.scale(500)) drawer = false
            val mode = AgentLayout.resolve((width / scale).toInt(), drawer, medium, left, right)
            if (mode.history > 0 && rail == null) {
                val sidebar = AgentToolWindowLandingPanel(project)
                sidebar.name = "agent.history"
                sidebar.onNavigate = { closeDrawer() }
                Disposer.register(this@AgentToolWindowPanel, sidebar)
                rail = sidebar
                add(sidebar, BorderLayout.WEST)
            }
            rail?.let {
                it.isVisible = mode.history > 0
                val size = JBUI.size(mode.history, 0)
                if (it.preferredSize != size) it.preferredSize = size
            }
            centerPanel.isVisible = !mode.overlay
            val active = if (tabbedPane.tabCount == 0) landingPanel else contentManager.getActiveTabPanel()
            active?.setDetailsWidth(mode.details)
            super.doLayout()
        }
    }

    private fun closeDrawer() {
        if (!drawer) return
        drawer = false
        workspace.revalidate()
        workspace.repaint()
    }

    private fun toggleHistory() {
        when {
            workspace.width < JBUI.scale(500) -> drawer = !drawer
            workspace.width < JBUI.scale(900) -> {
                medium = !medium
                prefs.setValue("intrapilot.layout.medium", medium, false)
            }
            else -> {
                left = !left
                prefs.setValue("intrapilot.layout.history", left, true)
            }
        }
        workspace.revalidate()
        workspace.repaint()
    }

    init {
        tabbedPane.setTabLifecycleCallbacks(
            onTabsOpened = { showTabsView() },
            onAllTabsClosed = { showLandingView() }
        )
        centerPanel.add(tabbedPane, TABS_CARD)
        toolbar = createToolbar()
        workspace.add(centerPanel, BorderLayout.CENTER)
        tabbedPane.addChangeListener { workspace.revalidate() }
        setContent(workspace)
        showLandingView()
    }

    private fun createToolbar(): JComponent {
        val actionGroup = DefaultActionGroup().apply {
            add(object : AnAction(CodeGPTBundle.get("ui.layout.history"), null, PilotIcon.SIDEBAR) {
                override fun actionPerformed(e: AnActionEvent) = toggleHistory()
                override fun getActionUpdateThread() = ActionUpdateThread.EDT
            })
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
        return BorderLayoutPanel().addToLeft(toolbar.component).addToRight(detailsToolbar)
    }

    private fun createDetailsToolbar(): JComponent {
        val details = object : AnAction(CodeGPTBundle.get("ui.layout.details"), null, PilotIcon.DETAILS) {
            override fun actionPerformed(e: AnActionEvent) {
                right = !right
                prefs.setValue("intrapilot.layout.details", right, true)
                workspace.revalidate()
                workspace.repaint()
            }
            override fun getActionUpdateThread() = ActionUpdateThread.EDT
        }
        val actions = ActionManager.getInstance().createActionToolbar(
            "IntraPilot.Details", DefaultActionGroup(details), true)
        actions.targetComponent = this
        return actions.component.apply {
            name = "agent.details.toggle"
            isVisible = false
        }
    }

    internal fun hasLandingDraft() = landingPanel?.hasDraft() == true

    fun getTabbedPane(): AgentToolWindowTabbedPane = tabbedPane

    fun requestFocusForInput() {
        (contentManager.getActiveTabPanel() ?: landingPanel)?.requestFocusForTextArea()
    }

    private fun showTabsView() {
        closeDrawer()
        if (!hasLandingDraft()) disposeLandingPanel()
        centerLayout.show(centerPanel, TABS_CARD)
    }

    private fun showLandingView() {
        val panel = landingPanel ?: createLandingPanel().also {
            landingPanel = it
            centerPanel.add(it, LANDING_CARD)
        }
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
                val panel = requireNotNull(landingPanel)
                check(panel.getAgentSession() === draftSession)
                landingPanel = null
                centerPanel.remove(panel)
                contentManager.openPanel(panel, select = true)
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
