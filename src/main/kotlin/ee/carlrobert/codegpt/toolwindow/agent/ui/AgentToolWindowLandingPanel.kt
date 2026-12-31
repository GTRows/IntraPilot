// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.toolwindow.agent.ui

import ee.carlrobert.codegpt.CodeGPTBundle
import com.intellij.openapi.application.runInEdt
import ee.carlrobert.codegpt.toolwindow.history.HistoryFolders
import ee.carlrobert.codegpt.ui.PilotIcon
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import ee.carlrobert.codegpt.agent.AgentService
import ee.carlrobert.codegpt.agent.AgentProjectRuleSource
import ee.carlrobert.codegpt.agent.tools.ModelFileAccess
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.JBColor
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.components.BorderLayoutPanel
import ee.carlrobert.codegpt.agent.ProxyAIAgent.loadProjectInstructions
import ee.carlrobert.codegpt.agent.history.AgentCheckpointConversationMapper
import ee.carlrobert.codegpt.agent.history.AgentCheckpointHistoryService
import ee.carlrobert.codegpt.agent.history.AgentHistoryThreadSummary
import ee.carlrobert.codegpt.settings.ProxyAISettingsService
import ee.carlrobert.codegpt.settings.ProxyAISubagent
import ee.carlrobert.codegpt.settings.agents.SubagentsConfigurable
import ee.carlrobert.codegpt.settings.hooks.HookConfig
import ee.carlrobert.codegpt.settings.hooks.HookConfiguration
import ee.carlrobert.codegpt.settings.models.ModelSettings
import ee.carlrobert.codegpt.settings.service.FeatureType
import ee.carlrobert.codegpt.settings.service.ServiceType
import ee.carlrobert.codegpt.settings.skills.SkillDescriptor
import ee.carlrobert.codegpt.settings.skills.SkillDiscoveryService
import ee.carlrobert.codegpt.tokens.TokenComputationService
import ee.carlrobert.codegpt.toolwindow.agent.AgentHistoryListener
import ee.carlrobert.codegpt.toolwindow.agent.AgentToolWindowContentManager
import ee.carlrobert.codegpt.toolwindow.agent.AgentTabTitleNotifier
import ee.carlrobert.codegpt.toolwindow.agent.history.AgentHistoryListPanel
import ee.carlrobert.codegpt.ui.UIUtil
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import ee.carlrobert.codegpt.util.coroutines.DisposableCoroutineScope
import com.intellij.openapi.Disposable
import java.awt.Color
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.JPanel

class AgentToolWindowLandingPanel(private val project: Project) : BorderLayoutPanel(), Disposable {

    companion object {
        private val logger = thisLogger()
    }

    internal var onNavigate: () -> Unit = {}
    private val historyService = project.service<AgentCheckpointHistoryService>()
    private val folders = HistoryFolders.forProject(project)
    private val historyListPanel = AgentHistoryListPanel(folders, defaultLimit = 5)
    private val backgroundScope = DisposableCoroutineScope(Dispatchers.IO)
    private var historySnapshot: List<AgentHistoryThreadSummary>? = null
    private val pendingHistoryUpdates = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private var historyRevision = 0L
    private var loadedTitles = historyService.titleRevision
    @Volatile
    private var disposed = false

    private fun createLabel(text: String) = JBLabel(text)
    private fun createLink(text: String, onClick: () -> Unit) = ActionLink(text) { onClick() }

    private fun formatFileSize(bytes: Long): String = when {
        bytes < 1024 -> "${bytes}B"
        bytes < 1024 * 1024 -> "${bytes / 1024}KB"
        else -> String.format("%.1fMB", bytes / (1024.0 * 1024.0))
    }

    init {
        isOpaque = false
        historyListPanel.onNew = { category ->
            onNavigate()
            project.service<AgentToolWindowContentManager>().createNewAgentTab(category = category)
        }
        project.messageBus.connect(this).subscribe(AgentHistoryListener.TOPIC, AgentHistoryListener { created ->
            if (!disposed) {
                historyRevision++
                if (created == null) loadHistory()
                else historyListPanel.reveal(created)
            }
        })
        historyListPanel.onOpen = { thread ->
            if (thread.latest.checkpointId.isEmpty()) project.service<AgentToolWindowContentManager>().focusPending(thread.agentId)
            else openCheckpointThread(thread)
            onNavigate()
        }
        historyListPanel.onPin = { thread ->
            updateHistory(thread.agentId) { historyService.setPinned(thread.agentId, !thread.pinned) }
        }
        historyListPanel.onArchive = { thread ->
            if (closeIdleThread(thread)) updateHistory(thread.agentId, remove = true) { historyService.setArchived(thread.agentId, true) }
        }
        historyListPanel.onDelete = { thread ->
            if (Messages.showYesNoDialog(
                    project, CodeGPTBundle.get("ui.agent.permanentlyDeleteThisAgentConversation"), CodeGPTBundle.get("dialog.deleteConversation.title"), Messages.getWarningIcon()
                ) == Messages.YES && closeIdleThread(thread)
            ) {
                updateHistory(thread.agentId, remove = true) { historyService.permanentlyDelete(thread.agentId) }
            }
        }
        historyListPanel.onLoadPage = { query, offset, limit, onResult ->
            loadHistoryPage(query, offset, limit, onResult)
        }
        addHierarchyListener {
            if (!disposed && isShowing && loadedTitles != historyService.titleRevision) loadHistory()
        }
        project.messageBus.connect(this).subscribe(AgentTabTitleNotifier.AGENT_TAB_TITLE_TOPIC,
            object : AgentTabTitleNotifier {
                override fun updateTabTitle(sessionId: String, title: String) {
                    javax.swing.SwingUtilities.invokeLater {
                        if (!disposed && isShowing && loadedTitles != historyService.titleRevision) loadHistory()
                    }
                }
            })
        addToCenter(buildContent())
        loadHistory()
    }

    private fun buildContent(): JPanel {
        return JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            isOpaque = false
            add(primaryMessagePanel())
        }
    }

    private fun primaryMessagePanel() = BorderLayoutPanel().apply {
        border = JBUI.Borders.empty(12, 10)
        val setup = JPanel().apply {
            isOpaque = false
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            alignmentX = LEFT_ALIGNMENT
            isVisible = false
        }
        val actions = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            border = JBUI.Borders.empty(8, 4)
            isOpaque = false
            add(createLink(CodeGPTBundle.get("ui.agent.projectSetup")) {
                if (setup.componentCount == 1) setup.add(com.intellij.ui.components.JBScrollPane(projectInfoPanel()).apply {
                    preferredSize = JBUI.size(160, 140)
                    border = null
                })
                setup.isVisible = !setup.isVisible
                revalidate()
            }.apply { icon = PilotIcon.SETTINGS; border = JBUI.Borders.emptyBottom(10) })
            add(createLink(CodeGPTBundle.get("ui.agent.workflows")) {
                ShowSettingsUtil.getInstance().showSettingsDialog(project,
                    ee.carlrobert.codegpt.integrations.WorkflowConfigurable::class.java)
            }.apply { icon = PilotIcon.HISTORY })
        }
        val helpers = createLink(CodeGPTBundle.get("ui.agent.manageSubagents")) {
                ShowSettingsUtil.getInstance().showSettingsDialog(project, SubagentsConfigurable::class.java)
            }.apply { icon = PilotIcon.PERSON }
        setup.add(helpers)
        border = JBUI.Borders.compound(
            JBUI.Borders.customLine(JBColor.border(), 0, 0, 0, 1), JBUI.Borders.empty(4, 10, 8, 10))
        addToCenter(previousChatsPanel())
        addToBottom(BorderLayoutPanel().addToTop(setup).addToBottom(actions))
    }

    private fun projectInfoPanel(): JPanel {
        val panel = JPanel()
        panel.layout = BoxLayout(panel, BoxLayout.Y_AXIS)
        panel.border = JBUI.Borders.empty()
        panel.alignmentX = LEFT_ALIGNMENT

        panel.add(createLabel(CodeGPTBundle.get("ui.agent.projectSetup")))
        panel.add(Box.createVerticalStrut(6))

        val container = JPanel()
        container.layout = BoxLayout(container, BoxLayout.Y_AXIS)
        container.border = JBUI.Borders.emptyLeft(16)
        container.alignmentX = LEFT_ALIGNMENT

        val vf = findInstructionsFile()
        if (vf == null) {
            container.add(createLabel(CodeGPTBundle.get("ui.agent.projectInstructionsNotFound")))
            container.add(Box.createVerticalStrut(6))
            container.add(createLink(CodeGPTBundle.get("ui.agent.initializeProject")) { createInstructionsFile() })
        } else {
            val topRow = JPanel()
            topRow.layout = BoxLayout(topRow, BoxLayout.X_AXIS)
            topRow.alignmentX = LEFT_ALIGNMENT
            topRow.add(createLink(CodeGPTBundle.get("ui.agent.projectInstructions")) { openInstructionsFile() })

            topRow.add(JBLabel(" • "))

            val fileSize = vf.length
            val fileSizeLabel = JBLabel(formatFileSize(fileSize))
            fileSizeLabel.foreground = SimpleTextAttributes.GRAYED_ATTRIBUTES.fgColor
            topRow.add(fileSizeLabel)

            topRow.add(JBLabel(" • "))

            val tokens = countFileTokens()
            topRow.add(JBLabel(CodeGPTBundle.get("ui.agent.tokens")))
            val tokensLabel = JBLabel(formatTokens(tokens))
            tokensLabel.foreground = healthColor(tokens)
            topRow.add(tokensLabel)

            container.add(topRow)
        }

        val settingsService = project.service<ProxyAISettingsService>()
        val skills = project.service<SkillDiscoveryService>().listSkills()
        val subagents = settingsService.getSubagents()
        val hookEntries = collectHookEntries(settingsService.getHooks())
        val enabledHooksCount = hookEntries.count { it.hook.enabled }

        val detailsRow = JPanel()
        detailsRow.layout = BoxLayout(detailsRow, BoxLayout.X_AXIS)
        detailsRow.alignmentX = LEFT_ALIGNMENT
        detailsRow.add(
            createHoverDetailsLabel(
                text = "Skills ${skills.size}",
                tooltip = buildSkillsTooltip(skills)
            )
        )
        detailsRow.add(createDetailsSeparator())
        detailsRow.add(
            createHoverDetailsLabel(
                text = "Hooks $enabledHooksCount",
                tooltip = buildHooksTooltip(hookEntries)
            )
        )
        detailsRow.add(createDetailsSeparator())
        detailsRow.add(
            createHoverDetailsLabel(
                text = "Subagents ${subagents.size}",
                tooltip = buildSubagentsTooltip(subagents)
            )
        )

        container.add(Box.createVerticalStrut(2))
        container.add(detailsRow)

        panel.add(container)
        return panel
    }

    private fun previousChatsPanel(): JPanel {
        val panel = BorderLayoutPanel().apply {
            border = JBUI.Borders.empty()
        }
        panel.addToTop(JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            alignmentX = LEFT_ALIGNMENT
            isOpaque = false
            add(createLabel(CodeGPTBundle.get("ui.agent.previousChats")).apply {
                icon = PilotIcon.HISTORY
                font = font.deriveFont(java.awt.Font.BOLD)
                border = JBUI.Borders.emptyTop(12)
            })
            add(Box.createVerticalStrut(6))
        })
        panel.addToCenter(historyListPanel)
        return panel
    }

    private fun findInstructionsFile() =
        ModelFileAccess.projectPath(project, AgentProjectRuleSource.AGENTS.fileName)?.let {
            LocalFileSystem.getInstance().findFileByNioFile(it)
        }

    private fun createInstructionsFile() {
        val path = ModelFileAccess.projectPath(project, AgentProjectRuleSource.AGENTS.fileName, creating = true)
            ?: return
        AgentProjectRuleSource.initialize(path, defaultInstructionsContent())
        LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path)
        refresh()
    }

    private fun openInstructionsFile() {
        val vf = findInstructionsFile() ?: return
        com.intellij.openapi.fileEditor.OpenFileDescriptor(project, vf).navigate(true)
    }

    private fun refresh() {
        removeAll()
        addToCenter(buildContent())
        loadHistory()
        revalidate()
        repaint()
    }

    private fun loadHistory() {
        loadedTitles = historyService.titleRevision
        historySnapshot = null
        historyListPanel.reload()
    }

    private fun loadHistoryPage(
        query: String,
        offset: Int,
        limit: Int,
        onResult: (List<AgentHistoryThreadSummary>, Boolean, Int) -> Unit
    ) {
        if (disposed || project.isDisposed) return
        val snapshot = historySnapshot
        val category = historyListPanel.categories.selected
        val revision = historyRevision
        val pending = project.service<AgentToolWindowContentManager>().pendingHistory()
        fun visible(saved: List<AgentHistoryThreadSummary>): List<AgentHistoryThreadSummary> {
            val combined = if (pending.isEmpty()) saved else {
                val ids = saved.mapTo(hashSetOf()) { it.agentId }
                pending.filterNot { it.agentId in ids } + saved
            }
            return if (category == null) combined else combined.filter { folders.label(it.agentId) == category }
        }
        if (offset == 0 && query.isEmpty() && pending.isNotEmpty()) {
            historyListPanel.showInitialRows(visible(emptyList()).take(limit))
        }
        backgroundScope.launch {
            val rows = try {
                snapshot ?: historyService.listThreads(onFirstRows = if (query.isEmpty() && offset == 0) { initial ->
                    runInEdt {
                        if (!disposed && !project.isDisposed && revision == historyRevision) {
                            historyListPanel.showInitialRows(visible(initial).take(limit))
                        }
                    }
                } else null)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                logger.warn("Could not list history: ${failure.javaClass.simpleName}")
                null
            }
            val page = rows?.let { threads ->
                if (snapshot == null) folders.rememberOwned(threads.map { it.agentId })
                historyService.page(visible(threads), query, offset, limit)
            }
            runInEdt {
                if (disposed || project.isDisposed) return@runInEdt
                if (revision != historyRevision || page == null) {
                    onResult(emptyList(), false, -1)
                    return@runInEdt
                }
                if (snapshot == null) historyListPanel.categories.refresh()
                historySnapshot = rows
                onResult(page.items, page.hasMore, page.total)
            }
        }
    }

    private fun closeIdleThread(thread: AgentHistoryThreadSummary): Boolean {
        val manager = project.service<AgentToolWindowContentManager>()
        val openTab = manager.findOpenTabByAgentId(thread.agentId) ?: return true
        val sessionId = openTab.getSessionId()
        if (project.service<AgentService>().isSessionRunning(sessionId)) {
            Messages.showWarningDialog(project, CodeGPTBundle.get("ui.agent.stopTheAgentBeforeModifyingItsHistory"), CodeGPTBundle.get("ui.agent.conversationInUse"))
            return false
        }
        manager.getTabbedPane().closeSession(sessionId)
        return true
    }

    private fun updateHistory(agentId: String, remove: Boolean = false, operation: suspend () -> Unit) {
        if (!pendingHistoryUpdates.add(agentId)) return
        historyRevision++
        backgroundScope.launch {
            try {
                operation()
                runInEdt {
                    if (disposed || project.isDisposed) return@runInEdt
                    historyRevision++
                    if (remove) {
                        historySnapshot = historySnapshot?.filterNot { it.agentId == agentId }
                        historyListPanel.removeThread(agentId)
                    } else {
                        loadHistory()
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                logger.warn("Could not update Agent history", error)
                runInEdt {
                    if (!disposed && !project.isDisposed) {
                        Messages.showErrorDialog(project, CodeGPTBundle.get("ui.agent.theConversationHistoryCouldNotBeUpdated"), "IntraPilot")
                    }
                }
            } finally {
                pendingHistoryUpdates.remove(agentId)
            }
        }
    }

    private fun openCheckpointThread(thread: AgentHistoryThreadSummary) {
        if (disposed || project.isDisposed || thread.agentId in pendingHistoryUpdates) return
        val revision = historyRevision
        backgroundScope.launch {
            val checkpoint = try {
                if (!historyService.isActive(thread.agentId)) return@launch
                historyService.loadCheckpoint(thread.latest)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (throwable: Throwable) {
                logger.warn("Failed to open checkpoint thread ${thread.agentId}", throwable)
                null
            } ?: return@launch

            val ruleSource = AgentProjectRuleSource.fromFileName(
                checkpoint.messageHistory.asSequence()
                    .filterIsInstance<ai.koog.prompt.message.Message.User>()
                    .mapNotNull {
                        (it.metaInfo.metadata?.get(AgentProjectRuleSource.METADATA_KEY) as?
                            kotlinx.serialization.json.JsonPrimitive)?.content
                    }.firstOrNull()
            )
            val conversation = try {
                AgentCheckpointConversationMapper.toConversation(
                    history = historyService.loadDisplayHistory(thread.agentId, checkpoint),
                    projectInstructions = loadProjectInstructions(project.basePath, ruleSource)
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (throwable: Throwable) {
                logger.warn("Failed to open checkpoint thread ${thread.agentId}", throwable)
                null
            } ?: return@launch

            if (disposed || project.isDisposed || !historyService.isActive(thread.agentId)) return@launch
            runInEdt {
                if (disposed || project.isDisposed || revision != historyRevision ||
                    thread.agentId in pendingHistoryUpdates) return@runInEdt
                project.service<AgentToolWindowContentManager>()
                    .openCheckpointConversation(thread, conversation, thread.latest, ruleSource)
            }
        }
    }

    override fun dispose() {
        disposed = true
        backgroundScope.dispose()
    }

    private fun defaultInstructionsContent() = """
        # IntraPilot Instructions

        Describe goals, conventions, risky areas, and review rules here.
    """.trimIndent()

    private fun countFileTokens(): Int {
        val text = loadProjectInstructions(project.basePath).orEmpty()
        return TokenComputationService.getInstance().countTextTokens(text)
    }

    private fun formatTokens(n: Int): String =
        if (n < 1000) n.toString() else String.format("%.1fk", n / 1000.0)

    private fun healthColor(tokens: Int): Color {
        val green = Color(76, 175, 80)
        val yellow = Color(255, 193, 7)
        val red = Color(244, 67, 54)
        if (tokens <= 4096) return green
        if (tokens <= 8192) return lerpColor(green, yellow, (tokens - 4096f) / (8192f - 4096f))
        if (tokens <= 16384) return lerpColor(yellow, red, (tokens - 8192f) / (16384f - 8192f))
        return red
    }

    private fun lerpColor(a: Color, b: Color, tRaw: Float): Color {
        val t = tRaw.coerceIn(0f, 1f)
        val r = (a.red + (b.red - a.red) * t).toInt()
        val g = (a.green + (b.green - a.green) * t).toInt()
        val bl = (a.blue + (b.blue - a.blue) * t).toInt()
        return Color(r, g, bl)
    }

    private fun createHoverDetailsLabel(text: String, tooltip: String): JBLabel {
        return JBLabel(text).apply {
            foreground = SimpleTextAttributes.GRAYED_ATTRIBUTES.fgColor
            toolTipText = tooltip
        }
    }

    private fun createDetailsSeparator(): JBLabel {
        return JBLabel(" • ").apply {
            foreground = SimpleTextAttributes.GRAYED_ATTRIBUTES.fgColor
        }
    }

    private fun collectHookEntries(configuration: HookConfiguration): List<HookEntry> = buildList {
        addAll(configuration.beforeToolUse.map { HookEntry("Before tool", it) })
        addAll(configuration.afterToolUse.map { HookEntry("After tool", it) })
        addAll(configuration.subagentStart.map { HookEntry("Subagent start", it) })
        addAll(configuration.subagentStop.map { HookEntry("Subagent stop", it) })
        addAll(configuration.beforeShellExecution.map { HookEntry("Before shell", it) })
        addAll(configuration.afterShellExecution.map { HookEntry("After shell", it) })
        addAll(configuration.beforeReadFile.map { HookEntry("Before read", it) })
        addAll(configuration.afterFileEdit.map { HookEntry("After edit", it) })
        addAll(configuration.stop.map { HookEntry("Stop", it) })
    }

    private fun buildSkillsTooltip(skills: List<SkillDescriptor>): String {
        if (skills.isEmpty()) {
            return tooltipHtml("Skills", listOf("No skills discovered in .intrapilot/skills"))
        }

        val lines = skills.take(5).map { "• ${it.name} — ${it.title}" }.toMutableList()
        val remaining = skills.size - lines.size
        if (remaining > 0) {
            lines.add("+$remaining more")
        }

        return tooltipHtml("Skills (${skills.size})", lines)
    }

    private fun buildHooksTooltip(hookEntries: List<HookEntry>): String {
        val enabled = hookEntries.filter { it.hook.enabled }
        if (hookEntries.isEmpty()) {
            return tooltipHtml("Hooks", listOf("No hooks configured"))
        }

        val lines = mutableListOf<String>()
        enabled.take(4).forEach { entry ->
            lines.add("• ${entry.event}: ${entry.hook.command}")
        }
        val remainingEnabled = enabled.size - 4
        if (remainingEnabled > 0) {
            lines.add("+$remainingEnabled more enabled")
        }

        return tooltipHtml("Hooks", lines)
    }

    private fun buildSubagentsTooltip(subagents: List<ProxyAISubagent>): String {
        if (subagents.isEmpty()) {
            return tooltipHtml("Subagents", listOf("No subagents configured"))
        }

        val lines = subagents.take(5).map { "• ${it.title}" }.toMutableList()
        val remaining = subagents.size - lines.size
        if (remaining > 0) {
            lines.add("+$remaining more")
        }

        return tooltipHtml("Subagents (${subagents.size})", lines)
    }

    private fun tooltipHtml(title: String, lines: List<String>): String {
        val escapedTitle = escapeHtml(title)
        val escapedLines = lines.joinToString("<br>") { escapeHtml(it) }
        return "<html><b>$escapedTitle</b><br>$escapedLines</html>"
    }

    private fun escapeHtml(value: String): String {
        return value
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
    }

    private data class HookEntry(
        val event: String,
        val hook: HookConfig
    )
}
