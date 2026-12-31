// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.toolwindow.history

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.*
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.SimpleToolWindowPanel
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.util.Key
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.SearchTextField
import com.intellij.ui.components.JBLabel
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.panel
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import com.intellij.util.ui.components.BorderLayoutPanel
import ee.carlrobert.codegpt.CodeGPTBundle
import ee.carlrobert.codegpt.conversations.Conversation
import ee.carlrobert.codegpt.conversations.ConversationService
import ee.carlrobert.codegpt.conversations.ConversationsState
import ee.carlrobert.codegpt.toolwindow.chat.ChatToolWindowContentManager
import ee.carlrobert.codegpt.toolwindow.chat.ChatToolWindowTabbedPane
import ee.carlrobert.codegpt.util.ProjectPathUtils
import javax.swing.JOptionPane
import javax.swing.JPanel
import javax.swing.SwingUtilities
import javax.swing.Timer
import javax.swing.event.DocumentEvent
import com.intellij.util.concurrency.AppExecutorUtil

class ChatHistoryToolWindow(
    private val project: Project,
    private val tabs: ChatToolWindowTabbedPane
) : BorderLayoutPanel() {

    companion object {
        private val KEY: Key<Boolean> = Key.create("SELECTED_STATE")
        private const val SEARCH_DEBOUNCE_MS = 300
        private const val MAX_MESSAGES_TO_SEARCH = 5
    }

    private val conversationService = ConversationService.getInstance()
    private val folders = HistoryFolders.forProject(project)
    private val chatHistoryListPanel = ChatHistoryListPanel(folders)
    private val categories = folders.Picker(::sortAndFilterConversations) { category ->
        val tab = project.getService(ChatToolWindowContentManager::class.java).createNewTabPanel()
        if (category.isNotEmpty()) folders.assign(tab.conversation.id.toString(), category)
    }
    private val searchField = SearchTextField()
    private var allConversations = listOf<Conversation>()
    private var displayed = listOf<Conversation>()
    private var sortOption = SortOption.UPDATED_DATE_DESC
    private val statusLabel = JBLabel().apply {
        font = JBFont.small()
        foreground = UIUtil.getContextHelpForeground()
        border = JBUI.Borders.empty(2, 8)
    }
    @Volatile
    private var revision = 0L
    private var needsLoad = true
    private var filtering = false
    enum class SortOption(val propertyKey: String) {
        UPDATED_DATE_DESC("conversation.sortOption.recentlyUpdated"),
        UPDATED_DATE_ASC("conversation.sortOption.oldestFirst"),
        TITLE_ASC("conversation.sortOption.titleAscending"),
        TITLE_DESC("conversation.sortOption.titleDescending"),
        MESSAGE_COUNT_DESC("conversation.sortOption.mostMessages"),
        MESSAGE_COUNT_ASC("conversation.sortOption.leastMessages");

        val displayName: String
            get() = CodeGPTBundle.get(propertyKey)
    }

    init {
        setupUI()
        setupListeners()
    }

    private fun setupUI() {
        chatHistoryListPanel.apply {
            onCategoryChanged = {
                categories.refresh()
                sortAndFilterConversations()
            }
            setOnConversationSelected { conversation ->
                if (conversation != null) ConversationsState.getInstance().setCurrentConversation(conversation)
            }

            setOnConversationDoubleClicked { conversation ->
                project.getService(ChatToolWindowContentManager::class.java)
                    .displayConversation(conversation)
            }

            setOnConversationDeleted { conversation ->
                deleteConversation(conversation)
            }
            setOnConversationPinned { conversation ->
                conversationService.setPinned(conversation, !conversation.isPinned)
                sortAndFilterConversations()
            }
            setOnConversationArchived { conversation ->
                conversationService.setArchived(conversation, true)
                ChatToolWindowContentManager.closeConversationInOpenProjects(conversation.id)
                removeConversation(conversation)
            }
        }

        val searchPanel = createSearchPanel()

        val topPanel = panel {
            row {
                cell(searchPanel)
                    .align(AlignX.FILL)
            }.resizableRow()
            row {
                cell(statusLabel)
                    .align(AlignX.FILL)
                    .applyToComponent {
                        border = JBUI.Borders.empty(2, 8)
                    }
            }
            separator()
        }.apply {
            background = UIUtil.getPanelBackground()
        }

        addToTop(BorderLayoutPanel().addToTop(categories).addToCenter(topPanel))
        addToCenter(chatHistoryListPanel)
    }

    private fun createSearchPanel(): JPanel {
        searchField.textEditor.emptyText.text = CodeGPTBundle.get("conversation.searchField.placeholder")

        return panel {
            row {
                cell(searchField)
                    .align(AlignX.FILL)
                    .resizableColumn()
            }
        }.apply {
            border = JBUI.Borders.empty(4, 8, 4, 8)
            background = UIUtil.getPanelBackground()
        }
    }

    private fun getSortIcon(sortOption: SortOption) = when (sortOption) {
        SortOption.UPDATED_DATE_DESC -> AllIcons.ObjectBrowser.SortByType
        SortOption.UPDATED_DATE_ASC -> AllIcons.ObjectBrowser.SortByType
        SortOption.TITLE_ASC -> AllIcons.ObjectBrowser.Sorted
        SortOption.TITLE_DESC -> AllIcons.ObjectBrowser.Sorted
        SortOption.MESSAGE_COUNT_DESC -> AllIcons.Actions.ListFiles
        SortOption.MESSAGE_COUNT_ASC -> AllIcons.Actions.ListFiles
    }

    private fun createSortAction(): AnAction {
        val sortAction = object : AnAction(
            CodeGPTBundle.get("conversation.sortAction.title", sortOption.displayName),
            CodeGPTBundle.get("conversation.sortAction.description", sortOption.displayName),
            AllIcons.ObjectBrowser.Sorted
        ) {
            override fun actionPerformed(e: AnActionEvent) {
                val actionGroup = DefaultActionGroup().apply {
                    SortOption.entries.forEach { option ->
                        add(object : AnAction(option.displayName, null, getSortIcon(option)) {
                            override fun actionPerformed(e: AnActionEvent) {
                                sortOption = option
                                sortAndFilterConversations()
                            }

                            override fun update(e: AnActionEvent) {
                                e.presentation.putClientProperty(KEY, sortOption == option)
                            }

                            override fun getActionUpdateThread(): ActionUpdateThread {
                                return ActionUpdateThread.BGT
                            }
                        })
                    }
                }

                val popup = JBPopupFactory.getInstance()
                    .createActionGroupPopup(
                        CodeGPTBundle.get("conversation.sortPopup.title"),
                        actionGroup,
                        e.dataContext,
                        JBPopupFactory.ActionSelectionAid.SPEEDSEARCH,
                        true
                    )

                val component = e.inputEvent?.component
                if (component != null) {
                    popup.showUnderneathOf(component)
                } else {
                    popup.showInBestPositionFor(e.dataContext)
                }
            }

            override fun update(e: AnActionEvent) {
                e.presentation.text =
                    CodeGPTBundle.get("conversation.sortAction.title", sortOption.displayName)
            }

            override fun getActionUpdateThread(): ActionUpdateThread {
                return ActionUpdateThread.BGT
            }
        }
        return sortAction
    }

    private fun setupListeners() {
        var searchTimer: Timer? = null
        searchField.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) {
                revision++
                searchTimer?.stop()
                searchTimer = Timer(SEARCH_DEBOUNCE_MS) {
                    SwingUtilities.invokeLater {
                        sortAndFilterConversations()
                    }
                }
                searchTimer.isRepeats = false
                searchTimer.start()
            }
        })
    }

    fun getContent(): JPanel {
        val panel = SimpleToolWindowPanel(true)
        panel.setContent(this)
        val actionGroup = DefaultActionGroup("TOOLBAR_ACTION_GROUP", false).apply {
            add(object : AnAction(
                CodeGPTBundle.get("conversation.refreshAction.title"),
                CodeGPTBundle.get("conversation.refreshAction.description"),
                AllIcons.Actions.Refresh
            ) {
                override fun actionPerformed(e: AnActionEvent) {
                    refresh()
                }

                override fun getActionUpdateThread(): ActionUpdateThread {
                    return ActionUpdateThread.BGT
                }
            })
            add(createSortAction())
        }

        val toolbar = ActionManager.getInstance()
            .createActionToolbar("NAVIGATION_BAR_TOOLBAR", actionGroup, true)
        toolbar.targetComponent = panel
        panel.toolbar = toolbar.component

        return panel
    }

    private var lastDraft: java.util.UUID? = null

    fun refresh() {
        val draft = tabs.tryFindActiveTabPanel().orElse(null)?.conversation?.takeIf {
            !it.isTemporary && !it.isArchived && it.messages.isEmpty() && project.basePath != null &&
                it.projectPath == project.basePath
        }
        if (draft != null && draft.id != lastDraft) {
            categories.refresh(folders.label(draft.id.toString()))
            searchField.text = ""
        }
        lastDraft = draft?.id
        needsLoad = true
        sortAndFilterConversations()
    }

    private fun sortAndFilterConversations() {
        filtering = true
        val request = ++revision
        val search = searchField.text.trim()
        val category = categories.selected
        val order = sortOption
        val load = needsLoad
        val snapshot = allConversations
        val openIds = if (load) tabs.activeTabMapping.values.map { it.conversation.id }.toSet() else emptySet()
        val reveal = lastDraft
        AppExecutorUtil.getAppExecutorService().execute {
            if (project.isDisposed || request != revision) return@execute
            val rows = if (load) conversationService.listForProject(project, false).filter {
                it.messages.isNotEmpty() || it.id in openIds
            } else snapshot
            if (load) folders.rememberOwned(rows.map { it.id.toString() })
            val matching = rows.filter {
                if (project.isDisposed || request != revision) return@execute
                (category == null || folders.label(it.id.toString()) == category) &&
                    (search.isEmpty() || matchesSearchText(it, search))
            }
            val result = applySorting(matching, order).sortedByDescending {
                when {
                    it.id == reveal && it.messages.isEmpty() -> 2
                    it.isPinned -> 1
                    else -> 0
                }
            }
            SwingUtilities.invokeLater {
                if (project.isDisposed || request != revision) return@invokeLater
                if (load) categories.refresh()
                allConversations = rows
                needsLoad = false
                filtering = false
                displayed = result
                chatHistoryListPanel.setConversations(result)
                statusLabel.text = createStatusMessage(result)
                updateSelectedConversation(result)
                if (load && reveal != null) chatHistoryListPanel.scrollToSelected()
            }
        }
    }

    private fun applySorting(conversations: List<Conversation>, sortOption: SortOption): List<Conversation> {
        return when (sortOption) {
            SortOption.UPDATED_DATE_DESC -> conversations.sortedByDescending { it.updatedOn }
            SortOption.UPDATED_DATE_ASC -> conversations.sortedBy { it.updatedOn }
            SortOption.TITLE_ASC -> conversations.sortedBy { getConversationDisplayTitle(it).lowercase() }
            SortOption.TITLE_DESC -> conversations.sortedByDescending {
                getConversationDisplayTitle(
                    it
                ).lowercase()
            }

            SortOption.MESSAGE_COUNT_DESC -> conversations.sortedByDescending { it.messages.size }
            SortOption.MESSAGE_COUNT_ASC -> conversations.sortedBy { it.messages.size }
        }
    }

    private fun getConversationDisplayTitle(conversation: Conversation): String {
        return conversation.title?.takeIf { it.isNotBlank() }
            ?: conversation.messages.firstOrNull()?.prompt?.take(50)
            ?: CodeGPTBundle.get("conversation.defaultTitle")
    }

    private fun matchesSearchText(conversation: Conversation, searchText: String): Boolean {
        if (folders.label(conversation.id.toString()).contains(searchText, ignoreCase = true)) return true
        if (conversation.title?.contains(searchText, ignoreCase = true) == true) return true
        val name = conversation.projectPath?.let { ProjectPathUtils.extractProjectName(it) }
        if (name?.contains(searchText, ignoreCase = true) == true) return true
        return conversation.messages.take(MAX_MESSAGES_TO_SEARCH).any { message ->
            message.prompt?.contains(searchText, ignoreCase = true) == true ||
                message.response?.contains(searchText, ignoreCase = true) == true
        }
    }

    private fun removeConversation(conversation: Conversation) {
        revision++
        allConversations = allConversations.filterNot { it.id == conversation.id }
        displayed = displayed.filterNot { it.id == conversation.id }
        chatHistoryListPanel.removeConversation(conversation.id)
        statusLabel.text = createStatusMessage(displayed)
        if (filtering) sortAndFilterConversations()
    }

    private fun createStatusMessage(conversations: List<Conversation>): String {
        val searchText = searchField.text
        return buildString {
            append(getConversationCountMessage(conversations, searchText))
            append(" • ")
            append(CodeGPTBundle.get("conversation.status.sortedBy", sortOption.displayName))
        }
    }

    private fun getConversationCountMessage(
        conversations: List<Conversation>,
        searchText: String
    ): String {
        return if (searchText.isNotBlank()) {
            CodeGPTBundle.get(
                "conversation.status.searchResult",
                conversations.size,
                allConversations.size
            )
        } else {
            if (conversations.size == 1) {
                CodeGPTBundle.get("conversation.status.count.singular", conversations.size)
            } else {
                CodeGPTBundle.get("conversation.status.count.plural", conversations.size)
            }
        }
    }

    private fun updateSelectedConversation(conversations: List<Conversation>) {
        ConversationsState.getCurrentConversation(project)?.let { current ->
            conversations.find { it.id == current.id }?.let { conversation ->
                chatHistoryListPanel.setSelectedConversation(conversation)
            }
        }
    }

    private fun deleteConversation(conversation: Conversation) {
        val result = JOptionPane.showConfirmDialog(
            this,
            CodeGPTBundle.get("conversation.deleteConfirmation.message"),
            CodeGPTBundle.get("conversation.deleteConfirmation.title"),
            JOptionPane.YES_NO_OPTION,
            JOptionPane.WARNING_MESSAGE
        )

        if (result == JOptionPane.YES_OPTION) {
            conversationService.deleteConversation(conversation)
            folders.clear(conversation.id.toString())
            ChatToolWindowContentManager.closeConversationInOpenProjects(conversation.id)
            removeConversation(conversation)
        }
    }
}
