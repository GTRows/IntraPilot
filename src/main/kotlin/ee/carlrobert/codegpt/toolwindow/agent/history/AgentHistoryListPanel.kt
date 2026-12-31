// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.toolwindow.agent.history

import ee.carlrobert.codegpt.toolwindow.history.HistoryFolders
import ee.carlrobert.codegpt.CodeGPTBundle
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.SearchTextField
import ee.carlrobert.codegpt.ui.PilotIcon
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import com.intellij.util.ui.components.BorderLayoutPanel
import ee.carlrobert.codegpt.agent.history.AgentHistoryThreadSummary
import ee.carlrobert.codegpt.agent.history.CheckpointRef
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Cursor
import java.awt.Dimension
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import javax.swing.*
import javax.swing.event.DocumentEvent

class AgentHistoryListPanel(
    private val folders: HistoryFolders,
    private val defaultLimit: Int? = null
) : BorderLayoutPanel() {

    companion object {
        val TIMESTAMP_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("MMM d, h:mm a")
        private const val MIN_VISIBLE_ROWS = 2
    }

    var onOpen: ((AgentHistoryThreadSummary) -> Unit)? = null
    var onPin: ((AgentHistoryThreadSummary) -> Unit)? = null
    var onArchive: ((AgentHistoryThreadSummary) -> Unit)? = null
    var onDelete: ((AgentHistoryThreadSummary) -> Unit)? = null
    var onLoadPage: ((query: String, offset: Int, limit: Int, onResult: (List<AgentHistoryThreadSummary>, Boolean, Int) -> Unit) -> Unit)? =
        null

    internal var onNew: ((String) -> Unit)? = null
    internal val categories = folders.Picker(::reload) { onNew?.invoke(it) }
    private val searchField = SearchTextField()
    private val statusLabel = JBLabel().apply {
        font = JBFont.small()
        foreground = UIUtil.getContextHelpForeground()
        border = JBUI.Borders.empty(0, 8, 4, 8)
    }
    private val listModel = DefaultListModel<AgentHistoryThreadSummary>()
    private val historyList = JBList(listModel).apply {
        selectionMode = ListSelectionModel.SINGLE_SELECTION
        emptyText.text = ""
        cellRenderer = AgentHistoryCellRenderer()
        fixedCellHeight = 54
        visibleRowCount = defaultLimit ?: 5
        border = null
    }
    private val listScrollPane = JBScrollPane(historyList).apply {
        horizontalScrollBarPolicy = ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER
        verticalScrollBarPolicy = ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED
        border = null
        viewport.background = UIUtil.getListBackground()
    }
    private val emptyPanel = BorderLayoutPanel().apply {
        border = JBUI.Borders.empty(12, 8)
        addToCenter(
            JBLabel(CodeGPTBundle.get("ui.history.noConversationsFound"), SwingConstants.LEFT).apply {
                foreground = UIUtil.getContextHelpForeground()
            }
        )
    }

    private val pageSize = 50
    private var hasMore = false
    private var isLoading = false
    private var resetRequested = false
    private var currentQuery = ""
    private var currentTotal = 0
    private var requestId = 0

    init {
        setupUI()
        setupListeners()
        updateStatus()
    }

    internal fun reveal(row: AgentHistoryThreadSummary) {
        val category = folders.label(row.agentId)
        requestId++
        isLoading = true
        resetRequested = false
        if (currentQuery.isNotEmpty() || categories.selected != category) {
            listModel.clear()
            currentTotal = 0
        }
        currentQuery = ""
        searchField.text = ""
        categories.refresh(category)
        if ((0 until listModel.size()).none { listModel[it].agentId == row.agentId }) {
            listModel.add(0, row)
            currentTotal++
        }
        updateCenterView(false)
        updateListViewportSize(listModel.size())
        historyList.selectedIndex = 0
        historyList.ensureIndexIsVisible(0)
        isLoading = false
        reload()
    }

    internal fun showInitialRows(rows: List<AgentHistoryThreadSummary>) {
        if (isLoading && currentQuery.isEmpty() && listModel.isEmpty) {
            listModel.addAll(rows)
            updateCenterView(false)
            updateListViewportSize(rows.size)
        }
    }

    private fun loadFailed() {
        isLoading = false
        if (resetRequested) {
            resetRequested = false
            reload()
        } else {
            statusLabel.text = CodeGPTBundle.get("ui.agent.theConversationHistoryCouldNotBeUpdated")
        }
    }

    internal fun removeThread(agentId: String) {
        val refresh = isLoading || resetRequested
        requestId++
        resetRequested = false
        isLoading = true
        val index = (0 until listModel.size()).firstOrNull { listModel[it].agentId == agentId }
        if (index != null) {
            val selected = historyList.selectedIndex == index
            listModel.remove(index)
            if (selected && !listModel.isEmpty) historyList.selectedIndex = minOf(index, listModel.size() - 1)
            currentTotal = (currentTotal - 1).coerceAtLeast(listModel.size())
            hasMore = listModel.size() < currentTotal
        }
        updateListViewportSize(listModel.size())
        updateCenterView(listModel.isEmpty && !hasMore)
        isLoading = false
        updateStatus()
        if (refresh || index == null) reload()
        else if (shouldLoadNextPage()) requestPage(reset = false)
    }

    fun reload() {
        requestPage(reset = true)
    }

    private fun setupUI() {
        searchField.textEditor.emptyText.text = "Search conversations"
        searchField.border = JBUI.Borders.empty(4, 0, 2, 0)
        historyList.border = JBUI.Borders.emptyTop(4)

        val historyActions = JButton(PilotIcon.MORE).apply {
            preferredSize = JBUI.size(26, 26)
            isContentAreaFilled = false
            border = JBUI.Borders.empty(3)
            toolTipText = CodeGPTBundle.get("ui.history.conversationActions")
            accessibleContext.accessibleName = toolTipText
            isEnabled = false
            historyList.addListSelectionListener { isEnabled = historyList.selectedValue != null }
            addActionListener {
                val selected = historyList.selectedValue ?: return@addActionListener
                showActions(this, 0, height, selected)
            }
        }
        val topPanel = BorderLayoutPanel()
            .addToTop(BorderLayoutPanel().addToCenter(searchField).addToRight(historyActions))
            .addToBottom(statusLabel)
        topPanel.border = JBUI.Borders.emptyTop(6)
        addToTop(BorderLayoutPanel().addToTop(categories).addToCenter(topPanel))
        addToCenter(listScrollPane)
    }

    private fun setupListeners() {
        searchField.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) {
                val nextQuery = searchField.text.trim()
                if (nextQuery == currentQuery && !resetRequested) {
                    return
                }
                currentQuery = nextQuery
                requestPage(reset = true)
            }
        })

        listScrollPane.verticalScrollBar.addAdjustmentListener {
            if (!it.valueIsAdjusting && shouldLoadNextPage()) {
                requestPage(reset = false)
            }
        }

        historyList.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (e.button == MouseEvent.BUTTON1 && e.clickCount == 1) {
                    openAt(e)
                }
            }

            override fun mousePressed(e: MouseEvent) = showPopupIfTriggered(e)

            override fun mouseReleased(e: MouseEvent) = showPopupIfTriggered(e)

            override fun mouseExited(e: MouseEvent) {
                historyList.cursor = Cursor.getDefaultCursor()
            }
        })

        historyList.addMouseMotionListener(object : MouseAdapter() {
            override fun mouseMoved(e: MouseEvent) {
                val hasItem = indexAt(e) >= 0
                historyList.cursor = if (hasItem) {
                    Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
                } else {
                    Cursor.getDefaultCursor()
                }
            }
        })

        historyList.inputMap.put(KeyStroke.getKeyStroke("ENTER"), "openThread")
        historyList.actionMap.put("openThread", object : AbstractAction() {
            override fun actionPerformed(e: java.awt.event.ActionEvent?) {
                openSelected()
            }
        })
    }

    private fun showPopupIfTriggered(event: MouseEvent) {
        if (!event.isPopupTrigger) return
        val index = indexAt(event)
        if (index < 0) return
        historyList.selectedIndex = index
        showActions(historyList, event.x, event.y, listModel.getElementAt(index))
    }

    private fun showActions(anchor: JComponent, x: Int, y: Int, thread: AgentHistoryThreadSummary) {
        val menu = JPopupMenu()
        menu.add(JMenuItem(if (thread.pinned) "Unpin" else "Pin").apply {
            isEnabled = thread.latest.checkpointId.isNotEmpty()
            addActionListener { onPin?.invoke(thread) }
        })
        menu.add(JMenuItem(CodeGPTBundle.get("ui.category.move"), PilotIcon.FOLDER).apply {
            addActionListener {
                if (folders.choose(anchor, thread.agentId)) {
                    categories.refresh()
                    reload()
                }
            }
        })
        menu.add(JMenuItem("Archive").apply {
            isEnabled = thread.latest.checkpointId.isNotEmpty()
            addActionListener { onArchive?.invoke(thread) }
        })
        menu.add(JMenuItem("Delete Permanently").apply {
            isEnabled = thread.latest.checkpointId.isNotEmpty()
            addActionListener { onDelete?.invoke(thread) }
        })
        menu.show(anchor, x, y)
    }

    private fun requestPage(reset: Boolean) {
        val loader = onLoadPage ?: return
        if (isLoading) {
            if (reset) {
                resetRequested = true
            }
            return
        }
        if (!reset && !hasMore) {
            return
        }

        val previousSelection = historyList.selectedValue?.latest
        val querySnapshot = currentQuery
        val categorySnapshot = categories.selected
        val offset = if (reset) 0 else listModel.size
        val requestSnapshot = ++requestId

        isLoading = true
        updateStatus()

        loader(querySnapshot, offset, pageSize) { pageItems, pageHasMore, pageTotal ->
            if (requestSnapshot != requestId) {
                return@loader
            }

            if (pageTotal < 0) {
                loadFailed()
                return@loader
            }
            if (querySnapshot != currentQuery || categorySnapshot != categories.selected) {
                isLoading = false
                if (resetRequested) {
                    resetRequested = false
                }
                requestPage(reset = true)
                return@loader
            }

            val activeSelection = historyList.selectedValue?.latest ?: previousSelection
            if (reset) {
                val common = minOf(pageItems.size, listModel.size())
                for (index in 0 until common) {
                    if (listModel[index] != pageItems[index]) listModel.set(index, pageItems[index])
                }
                if (listModel.size() > common) listModel.removeRange(common, listModel.size() - 1)
                if (pageItems.size > common) listModel.addAll(pageItems.drop(common))
            } else {
                listModel.addAll(pageItems)
            }
            hasMore = pageHasMore
            currentTotal = pageTotal
            isLoading = false

            if (reset) restoreSelection(activeSelection)
            updateListViewportSize(listModel.size)
            updateCenterView(isEmpty = listModel.isEmpty)
            updateStatus()

            if (resetRequested) {
                resetRequested = false
                requestPage(reset = true)
                return@loader
            }

            if (shouldLoadNextPage()) {
                requestPage(reset = false)
            }
        }
    }

    private fun restoreSelection(selected: CheckpointRef?) {
        if (listModel.isEmpty) {
            return
        }

        if (selected != null) {
            val idx = (0 until listModel.size()).firstOrNull {
                val item = listModel.getElementAt(it)
                item.latest.agentId == selected.agentId
            }
            if (idx != null) {
                historyList.selectedIndex = idx
                return
            }
        }

        historyList.selectedIndex = 0
    }

    private fun shouldLoadNextPage(): Boolean {
        if (!hasMore || isLoading) {
            return false
        }
        val scrollbar = listScrollPane.verticalScrollBar
        val threshold = historyList.fixedCellHeight.takeIf { it > 0 } ?: 54
        return scrollbar.value + scrollbar.visibleAmount >= scrollbar.maximum - threshold
    }

    private fun updateListViewportSize(itemCount: Int) {
        val maxRows = defaultLimit ?: 5
        val visibleRows = itemCount.coerceIn(MIN_VISIBLE_ROWS, maxRows)
        val rowHeight = historyList.fixedCellHeight.takeIf { it > 0 } ?: 54
        val height = rowHeight * visibleRows
        listScrollPane.minimumSize = Dimension(0, rowHeight * MIN_VISIBLE_ROWS)
        listScrollPane.preferredSize = Dimension(0, height)
    }

    private fun updateStatus() {
        val loaded = listModel.size
        val queryActive = currentQuery.isNotBlank()
        statusLabel.text = when {
            isLoading && loaded == 0 -> "Loading..."
            currentTotal == 0 && queryActive -> "No results"
            currentTotal == 0 -> ""
            isLoading -> "Showing $loaded of $currentTotal..."
            else -> "Showing $loaded of $currentTotal"
        }
    }

    private fun updateCenterView(isEmpty: Boolean) {
        val current = if (componentCount > 1) getComponent(1) else null
        val expected = if (isEmpty) emptyPanel else listScrollPane
        if (current === expected) return
        if (current != null) remove(current)
        addToCenter(expected)
        revalidate()
        repaint()
    }

    private fun openSelected() {
        historyList.selectedValue?.let { onOpen?.invoke(it) }
    }

    private fun openAt(e: MouseEvent) {
        val index = indexAt(e)
        if (index < 0) {
            return
        }
        historyList.selectedIndex = index
        openSelected()
    }

    private fun indexAt(e: MouseEvent): Int {
        val index = historyList.locationToIndex(e.point)
        if (index < 0) {
            return -1
        }
        val bounds = historyList.getCellBounds(index, index) ?: return -1
        return if (bounds.contains(e.point)) index else -1
    }

    private inner class AgentHistoryCellRenderer : JPanel(BorderLayout()),
        ListCellRenderer<AgentHistoryThreadSummary> {

        private val titleLabel = JBLabel().apply {
            font = JBFont.label().asBold()
        }
        private val previewLabel = JBLabel().apply {
            font = JBFont.small()
        }
        private val metaLabel = JBLabel().apply {
            font = JBFont.small()
        }

        init {
            isOpaque = true
            border = JBUI.Borders.empty(4, 8)

            val header = JPanel(BorderLayout()).apply {
                isOpaque = false
                add(titleLabel, BorderLayout.CENTER)
                add(metaLabel, BorderLayout.EAST)
            }

            val body = JPanel(BorderLayout()).apply {
                isOpaque = false
                add(previewLabel, BorderLayout.CENTER)
            }

            val content = JPanel().apply {
                isOpaque = false
                layout = BoxLayout(this, BoxLayout.Y_AXIS)
                add(header)
                add(body)
            }

            add(content, BorderLayout.CENTER)
        }

        override fun getListCellRendererComponent(
            list: JList<out AgentHistoryThreadSummary>,
            value: AgentHistoryThreadSummary,
            index: Int,
            isSelected: Boolean,
            cellHasFocus: Boolean
        ): Component {
            titleLabel.text =
                ellipsize(folders.title(value.agentId, value.title.ifBlank { "Recovered ${value.agentId.take(8)}" }), 44)
            previewLabel.text = ellipsize(
                if (value.latest.checkpointId.isEmpty()) "" else value.preview.ifBlank { "No assistant response in checkpoint" },
                56
            )
            metaLabel.text = formatTimestamp(value.latestCreatedAt.toString())

            background =
                if (isSelected) UIUtil.getListSelectionBackground(true) else UIUtil.getListBackground()
            titleLabel.foreground =
                if (isSelected) UIUtil.getListSelectionForeground(true) else UIUtil.getLabelForeground()
            previewLabel.foreground =
                if (isSelected) UIUtil.getListSelectionForeground(true) else UIUtil.getContextHelpForeground()
            metaLabel.foreground =
                if (isSelected) UIUtil.getListSelectionForeground(true) else UIUtil.getContextHelpForeground()

            return this
        }
    }
}

private fun formatTimestamp(raw: String): String {
    return runCatching {
        val instant = Instant.parse(raw)
        ee.carlrobert.codegpt.toolwindow.history.historyDateLabel(instant.atZone(ZoneId.systemDefault()).toLocalDateTime(), AgentHistoryListPanel.TIMESTAMP_FORMAT)
    }.getOrElse { raw }
}

private fun ellipsize(value: String, maxChars: Int): String {
    val cleaned = value.replace("\\s+".toRegex(), " ").trim()
    if (cleaned.length <= maxChars) return cleaned
    return cleaned.take(maxChars - 1) + "…"
}
