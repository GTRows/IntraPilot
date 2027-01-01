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
import ee.carlrobert.codegpt.agent.MessageWithContext
import ee.carlrobert.codegpt.agent.AgentProjectRuleSource
import ee.carlrobert.codegpt.agent.history.AgentHistoryThreadSummary
import ee.carlrobert.codegpt.agent.history.CheckpointRef
import ee.carlrobert.codegpt.agent.history.ThreadStatus
import ee.carlrobert.codegpt.toolwindow.history.HistoryFolders
import com.intellij.util.messages.Topic
import kotlin.time.Instant
import ee.carlrobert.codegpt.conversations.Conversation
import java.util.*
import java.util.concurrent.ConcurrentHashMap
import ai.koog.prompt.message.Message as PromptMessage

internal fun interface AgentHistoryListener {
    fun changed(created: AgentHistoryThreadSummary?)

    companion object {
        val TOPIC = Topic.create("Agent history", AgentHistoryListener::class.java)
    }
}

@Service(Service.Level.PROJECT)
class AgentToolWindowContentManager(private val project: Project) : Disposable {

    private val folders = HistoryFolders.forProject(project)
    private val activeSessions = ConcurrentHashMap<String, AgentSession>()
    private val tabPanels = mutableMapOf<String, AgentToolWindowTabPanel>()
    private val autoApprovedSessions = mutableSetOf<String>()
    private val tabbedPane = AgentToolWindowTabbedPane(project)

    init {
        project.messageBus.connect(this)
            .subscribe(AgentTabTitleNotifier.AGENT_TAB_TITLE_TOPIC, object : AgentTabTitleNotifier {
                override fun updateTabTitle(sessionId: String, title: String) {
                    runInEdt {
                        if (!project.isDisposed && activeSessions[sessionId]?.awaitingTitle == true) {
                            renameTab(sessionId, title)
                        }
                    }
                }
            })

    }

    fun initializeTabbedPane(): AgentToolWindowTabbedPane = tabbedPane

    @JvmOverloads
    fun createNewAgentTab(select: Boolean = true, temporary: Boolean = false): AgentToolWindowTabPanel {
        val conversation = Conversation().apply { isTemporary = temporary }
        return createNewAgentTab(AgentSession(UUID.randomUUID().toString(), conversation), select)
    }

    internal fun createNewAgentTab(category: String, select: Boolean = true): AgentToolWindowTabPanel {
        val session = AgentSession(UUID.randomUUID().toString(), Conversation()).apply { initialCategory = category }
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
        historyChanged()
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
        if (!session.conversation.isTemporary && session.agentId == null) {
            folders.assign("draft:" + session.sessionId, session.initialCategory)
            historyChanged(session.takeIf { select })
        }
        return tabPanel
    }

    private fun pendingRow(session: AgentSession): AgentHistoryThreadSummary? {
        if (session.conversation.isTemporary || session.resumeCheckpointRef != null) return null
        val id = session.agentId ?: "draft:" + session.sessionId
        return AgentHistoryThreadSummary(
            id, CheckpointRef(id, ""), Instant.fromEpochMilliseconds(session.createdAt),
            ThreadStatus.UNKNOWN, 0, session.displayName.ifBlank { CodeGPTBundle.get("conversation.defaultTitle") }, ""
        )
    }

    internal fun pendingHistory() = tabPanels.values.toList().asReversed()
        .mapNotNull { pendingRow(it.getAgentSession()) }

    internal fun focusPending(id: String) {
        val panel = if (id.startsWith("draft:")) tabPanels[id.removePrefix("draft:")] else findOpenTabByAgentId(id)
        panel?.let(::focusTask)
    }

    private fun historyChanged(created: AgentSession? = null) {
        runInEdt {
            if (!project.isDisposed && (created == null || activeSessions[created.sessionId] === created)) {
                project.messageBus.syncPublisher(AgentHistoryListener.TOPIC).changed(created?.let(::pendingRow))
            }
        }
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

    internal fun nameFromFirstPrompt(session: AgentSession, message: MessageWithContext) {
        if (activeSessions[session.sessionId] !== session || !session.awaitingTitle ||
            session.manuallyNamed || session.scheduled || session.resumeCheckpointRef != null ||
            !message.uiVisible || message.uiText.isBlank()) return
        renameTab(session.sessionId, AgentPromptTitle.from(message.uiText))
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
        val session = activeSessions.remove(sessionId)
        folders.clear("draft:" + sessionId)
        tabPanels.remove(sessionId)
        autoApprovedSessions.remove(sessionId)
        project.service<AgentService>().removeSession(sessionId)
        if (session != null && pendingRow(session) != null) historyChanged()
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
            val draft = "draft:" + sessionId
            folders.assign(agentId, folders.label(draft))
            folders.clear(draft)
            project.service<AgentCheckpointHistoryService>()
                .rememberTitle(agentId, session.displayName, session.manuallyNamed)
            historyChanged()
        }
    }

    @Synchronized
    internal fun updateTitle(session: AgentSession, title: String, manual: Boolean) {
        session.displayName = title
        session.manuallyNamed = manual
        session.awaitingTitle = false
        if (session.conversation.isTemporary) return
        session.agentId?.let { project.service<AgentCheckpointHistoryService>().rememberTitle(it, title, manual) }
        historyChanged()
    }

    @Synchronized
    fun setResumeCheckpointRef(sessionId: String, ref: CheckpointRef?) {
        val session = activeSessions[sessionId] ?: return
        val wasPending = session.resumeCheckpointRef == null
        session.resumeCheckpointRef = ref
        if (!session.conversation.isTemporary && wasPending != (ref == null)) historyChanged()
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
