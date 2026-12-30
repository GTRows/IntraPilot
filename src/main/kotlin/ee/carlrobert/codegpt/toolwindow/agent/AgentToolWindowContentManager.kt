// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.toolwindow.agent

import ee.carlrobert.codegpt.CodeGPTBundle
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.runInEdt
import ee.carlrobert.codegpt.agent.history.AgentCheckpointHistoryService
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.wm.ToolWindowManager
import ee.carlrobert.codegpt.agent.AgentService
import ee.carlrobert.codegpt.agent.AgentProjectRuleSource
import ee.carlrobert.codegpt.agent.history.AgentHistoryThreadSummary
import ee.carlrobert.codegpt.agent.history.CheckpointRef
import ee.carlrobert.codegpt.conversations.Conversation
import java.util.*
import java.util.concurrent.ConcurrentHashMap
import ai.koog.prompt.message.Message as PromptMessage

@Service(Service.Level.PROJECT)
class AgentToolWindowContentManager(private val project: Project) : Disposable {

    private val activeSessions = ConcurrentHashMap<String, AgentSession>()
    private val tabPanels = mutableMapOf<String, AgentToolWindowTabPanel>()
    private val autoApprovedSessions = mutableSetOf<String>()
    private val tabbedPane = AgentToolWindowTabbedPane(project)

    init {
        project.messageBus.connect(this)
            .subscribe(AgentTabTitleNotifier.AGENT_TAB_TITLE_TOPIC, object : AgentTabTitleNotifier {
                override fun updateTabTitle(sessionId: String, title: String) {
                    runInEdt {
                        if (!project.isDisposed && sessionId in activeSessions.keys) renameTab(sessionId, title)
                    }
                }
            })

    }

    fun initializeTabbedPane(): AgentToolWindowTabbedPane = tabbedPane

    @JvmOverloads
    fun createNewAgentTab(select: Boolean = true, temporary: Boolean = false): AgentToolWindowTabPanel {
        val conversation = Conversation().apply { isTemporary = temporary }
        val session = AgentSession(UUID.randomUUID().toString(), conversation)
        return createNewAgentTab(session, select)
    }

    internal fun getTemporaryStorage(agentId: String) =
        activeSessions[agentId.removePrefix(AgentSession.TEMPORARY_AGENT_PREFIX)]?.temporaryCheckpointStorage

    internal fun replaceEditedTab(old: AgentToolWindowTabPanel, session: AgentSession): AgentToolWindowTabPanel? {
        if (tabPanels[old.getSessionId()] !== old || tabbedPane.indexOfComponent(old) < 0) return null
        val next = AgentToolWindowTabPanel(project, session)
        activeSessions[session.sessionId] = session
        tabPanels[session.sessionId] = next
        tabbedPane.replaceEditedTab(old, next)
        return next
    }

    fun createNewAgentTab(session: AgentSession, select: Boolean = true): AgentToolWindowTabPanel {
        if (session.conversation.isTemporary && session.displayName.isBlank()) {
            session.displayName = CodeGPTBundle.get("ui.agent.temporaryAgent")
        }
        return openPanel(AgentToolWindowTabPanel(project, session), select)
    }

    internal fun openPanel(tabPanel: AgentToolWindowTabPanel, select: Boolean): AgentToolWindowTabPanel {
        val session = tabPanel.getAgentSession()
        check(session.sessionId !in tabPanels)
        activeSessions[session.sessionId] = session
        tabPanels[session.sessionId] = tabPanel
        tabbedPane.addNewTab(tabPanel, select)
        return tabPanel
    }

    fun openCheckpointConversation(
        thread: AgentHistoryThreadSummary,
        conversation: Conversation,
        checkpointRef: CheckpointRef,
        ruleSource: AgentProjectRuleSource
    ): AgentToolWindowTabPanel {
        selectAgentTab()
        findOpenTabByAgentId(thread.agentId)?.let { existing ->
            tabbedPane.selectSession(existing.getSessionId())
            return existing
        }
        val history = project.service<AgentCheckpointHistoryService>()
        val recoveredName = history.tabTitle(thread.agentId) ?: thread.title.ifBlank { "Recovered ${thread.agentId.take(8)}" }
        val session = AgentSession(
            sessionId = UUID.randomUUID().toString(),
            conversation = conversation,
            displayName = recoveredName,
            agentId = checkpointRef.agentId,
            resumeCheckpointRef = checkpointRef,
            ruleSource = ruleSource
        )
        session.manuallyNamed = history.manuallyNamed(thread.agentId)
        return createNewAgentTab(session, select = true)
    }

    internal fun isolatedSession() {
        if (project.isDisposed || !com.intellij.ide.trustedProjects.TrustedProjects.isProjectTrusted(project)) return
        selectAgentTab()
        createNewAgentTab()
    }

    internal fun taskPanels() = tabPanels.values.toList()

    internal fun focusTask(panel: AgentToolWindowTabPanel) {
        selectAgentTab()
        tabbedPane.selectSession(panel.getSessionId())
    }

    private fun selectAgentTab() {
        val toolWindow = ToolWindowManager.getInstance(project).getToolWindow("ProxyAI") ?: return
        toolWindow.show()

        val contentManager = toolWindow.contentManager
        val agentContent = contentManager.contents.firstOrNull { it.component is AgentToolWindowPanel }
            ?: contentManager.getContent(0)
        if (agentContent != null) {
            contentManager.setSelectedContent(agentContent)
        }
    }

    fun getActiveTabPanel(): AgentToolWindowTabPanel? {
        return tabbedPane.tryFindActiveTabPanel().orElse(null)
    }

    fun getTabbedPane(): AgentToolWindowTabbedPane = tabbedPane

    fun resetCurrentlyActiveTab() {
        tabbedPane.resetCurrentlyActiveTabPanel()
    }

    fun renameTab(sessionId: String, newName: String) {
        tabbedPane.tryFindTabTitle(sessionId).ifPresent { title ->
            val tabIndex = tabbedPane.indexOfTab(title)
            if (tabIndex >= 0) {
                tabbedPane.renameTab(tabIndex, newName, manual = false)
            }
        }
    }

    fun setTabStatus(sessionId: String, status: AgentToolWindowTabbedPane.TabStatus) {
        tabbedPane.updateStatusForSession(sessionId, status)
    }

    fun markSessionAsAutoApproved(sessionId: String) {
        autoApprovedSessions.add(sessionId)
    }

    fun isSessionAutoApproved(sessionId: String): Boolean {
        return autoApprovedSessions.contains(sessionId)
    }

    fun removeSession(sessionId: String) {
        activeSessions.remove(sessionId)
        tabPanels.remove(sessionId)
        autoApprovedSessions.remove(sessionId)
        project.service<AgentService>().removeSession(sessionId)
    }

    @Synchronized
    fun getSession(sessionId: String): AgentSession? = activeSessions[sessionId]

    @Synchronized
    fun findOpenTabByAgentId(agentId: String): AgentToolWindowTabPanel? {
        val sessionId = activeSessions.values.firstOrNull { session ->
            session.agentId == agentId || session.resumeCheckpointRef?.agentId == agentId
        }?.sessionId ?: return null
        return tabPanels[sessionId]
    }

    @Synchronized
    fun setAgentId(sessionId: String, agentId: String?) {
        val session = activeSessions[sessionId] ?: return
        val firstRun = session.agentId == null
        session.agentId = agentId
        if (firstRun && agentId != null && !session.conversation.isTemporary) {
            if (session.initialCategory.isNotEmpty()) {
                ee.carlrobert.codegpt.toolwindow.history.HistoryFolders.assign(agentId, session.initialCategory)
            }
            project.service<AgentCheckpointHistoryService>()
                .rememberTitle(agentId, session.displayName, session.manuallyNamed)
        }
    }

    @Synchronized
    internal fun updateTitle(session: AgentSession, title: String, manual: Boolean) {
        session.displayName = title
        session.manuallyNamed = manual
        if (session.conversation.isTemporary) return
        val id = session.agentId ?: return
        project.service<AgentCheckpointHistoryService>().rememberTitle(id, title, manual)
    }

    @Synchronized
    fun setResumeCheckpointRef(sessionId: String, ref: CheckpointRef?) {
        activeSessions[sessionId]?.resumeCheckpointRef = ref
    }

    @Synchronized
    fun setSeededMessageHistory(sessionId: String, history: List<PromptMessage>?) {
        activeSessions[sessionId]?.seededMessageHistory = history
    }

    companion object {
        fun getInstance(project: Project): AgentToolWindowContentManager {
            return project.service()
        }
    }

    override fun dispose() {
        tabPanels.values.forEach { tabPanel ->
            Disposer.dispose(tabPanel)
        }
        tabPanels.clear()
        activeSessions.clear()
    }
}
