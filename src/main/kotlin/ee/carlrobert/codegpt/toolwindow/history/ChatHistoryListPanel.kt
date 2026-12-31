// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.toolwindow.history

import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import com.intellij.util.ui.components.BorderLayoutPanel
import ee.carlrobert.codegpt.CodeGPTBundle
import ee.carlrobert.codegpt.conversations.Conversation
import java.awt.BorderLayout
import java.awt.Rectangle
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.util.*
import javax.swing.BoxLayout
import javax.swing.JPanel
import javax.swing.ScrollPaneConstants

class ChatHistoryListPanel(private val folders: HistoryFolders) : BorderLayoutPanel() {

    internal var onCategoryChanged: () -> Unit = {}
    private val pageSize = 20
    private val itemsPanel = JPanel()
    private var scrollPane = JBScrollPane(itemsPanel)
    private var conversations = listOf<Conversation>()
    private var selectedConversation: Conversation? = null
    private var onConversationSelected: ((Conversation?) -> Unit)? = null
    private var onConversationDoubleClicked: ((Conversation) -> Unit)? = null
    private var onConversationDeleted: ((Conversation) -> Unit)? = null
    private var onConversationPinned: ((Conversation) -> Unit)? = null
    private var onConversationArchived: ((Conversation) -> Unit)? = null
    private val conversationPanels = mutableMapOf<UUID, ChatHistoryItemPanel>()

    init {
        setupItemsPanel()
        setupScrollPane()
        setupKeyboardSupport()
        scrollPane.verticalScrollBar.addAdjustmentListener {
            val bar = scrollPane.verticalScrollBar
            if (bar.visibleAmount > 0 && bar.value + bar.visibleAmount >= bar.maximum - 100 &&
                conversationPanels.size < conversations.size) {
                addConversationItems()
                itemsPanel.revalidate()
                itemsPanel.repaint()
            }
        }
    }

    fun setConversations(newConversations: List<Conversation>) {
        val previousSelection = selectedConversation
        conversations = newConversations
        rebuildItems()

        if (previousSelection != null) {
            val retained = conversations.find { it.id == previousSelection.id }
            if (retained == null) {
                selectedConversation = null
            } else {
                setSelectedConversation(retained)
            }
        }
    }

    internal fun removeConversation(id: UUID) {
        val oldSize = conversationPanels.size
        conversations = conversations.filterNot { it.id == id }
        if (selectedConversation?.id == id) selectedConversation = null
        conversationPanels.remove(id)?.let(itemsPanel::remove)
        if (conversations.isEmpty()) rebuildItems()
        else {
            if (conversationPanels.size < oldSize) addConversationItems(oldSize)
            itemsPanel.revalidate()
            itemsPanel.repaint()
        }
    }

    fun setSelectedConversation(conversation: Conversation?) {
        if (selectedConversation != conversation) {
            selectedConversation?.let { prev ->
                conversationPanels[prev.id]?.setSelected(false)
            }

            selectedConversation = conversation

            conversation?.let { conv ->
                conversationPanels[conv.id]?.setSelected(true)
            }

            onConversationSelected?.invoke(conversation)
        }
    }

    fun setOnConversationSelected(callback: (Conversation?) -> Unit) {
        onConversationSelected = callback
    }

    fun setOnConversationDoubleClicked(callback: (Conversation) -> Unit) {
        onConversationDoubleClicked = callback
    }

    fun setOnConversationDeleted(callback: (Conversation) -> Unit) {
        onConversationDeleted = callback
    }

    fun setOnConversationPinned(callback: (Conversation) -> Unit) {
        onConversationPinned = callback
    }

    fun setOnConversationArchived(callback: (Conversation) -> Unit) {
        onConversationArchived = callback
    }

    private fun setupItemsPanel() {
        itemsPanel.layout = BoxLayout(itemsPanel, BoxLayout.Y_AXIS)
        itemsPanel.background = UIUtil.getListBackground()
    }

    private fun setupScrollPane() {
        scrollPane.apply {
            horizontalScrollBarPolicy = ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER
            verticalScrollBarPolicy = ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED
            border = null
            viewportBorder = null
            background = UIUtil.getListBackground()
        }
        addToCenter(scrollPane)
    }

    private fun setupKeyboardSupport() {
        isFocusable = true
        addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                when (e.keyCode) {
                    KeyEvent.VK_UP -> selectPrevious()
                    KeyEvent.VK_DOWN -> selectNext()
                    KeyEvent.VK_ENTER -> selectedConversation?.let {
                        onConversationDoubleClicked?.invoke(
                            it
                        )
                    }

                    KeyEvent.VK_DELETE, KeyEvent.VK_BACK_SPACE -> {
                        selectedConversation?.let { onConversationDeleted?.invoke(it) }
                    }
                }
            }
        })
    }

    private fun selectPrevious() {
        val currentIndex = selectedConversation?.let { conversations.indexOf(it) } ?: 0
        if (currentIndex > 0) {
            setSelectedConversation(conversations[currentIndex - 1])
            scrollToSelected()
        }
    }

    private fun selectNext() {
        val currentIndex = selectedConversation?.let { conversations.indexOf(it) } ?: -1
        if (currentIndex < conversations.size - 1) {
            setSelectedConversation(conversations[currentIndex + 1])
            scrollToSelected()
        }
    }

    internal fun scrollToSelected() {
        selectedConversation?.let { selected ->
            val index = conversations.indexOf(selected)
            if (index >= conversationPanels.size) addConversationItems(index + 1)
            if (index >= 0 && index < itemsPanel.componentCount) {
                val component = itemsPanel.getComponent(index)
                scrollPane.viewport.scrollRectToVisible(
                    Rectangle(0, component.y, component.width, component.height)
                )
            }
        }
    }

    private fun rebuildItems() {
        itemsPanel.removeAll()
        conversationPanels.clear()

        if (conversations.isEmpty()) {
            addEmptyState()
        } else {
            addConversationItems()
        }

        itemsPanel.revalidate()
        itemsPanel.repaint()
    }

    private fun addEmptyState() {
        val emptyPanel = JBLabel(CodeGPTBundle.get("ui.history.noConversationsFound")).apply {
            horizontalAlignment = javax.swing.SwingConstants.CENTER
            foreground = UIUtil.getContextHelpForeground()
            border = JBUI.Borders.empty(32, 8)
            name = "history.empty"
        }

        itemsPanel.layout = BorderLayout()
        itemsPanel.add(emptyPanel, BorderLayout.CENTER)
    }

    private fun addConversationItems(limit: Int = conversationPanels.size + pageSize) {
        if (conversationPanels.isEmpty()) itemsPanel.layout = BoxLayout(itemsPanel, BoxLayout.Y_AXIS)
        for (index in conversationPanels.size until minOf(conversations.size, limit)) {
            val conversation = conversations[index]
            val isCurrentlySelected = selectedConversation?.id == conversation.id
            val itemPanel = ChatHistoryItemPanel(
                folders = folders,
                conversation = conversation,
                onClicked = {
                    setSelectedConversation(conversation)
                    onConversationDoubleClicked?.invoke(conversation)
                },
                onDoubleClicked = { onConversationDoubleClicked?.invoke(conversation) },
                onDeleteClicked = { onConversationDeleted?.invoke(conversation) },
                onPinClicked = { onConversationPinned?.invoke(conversation) },
                onArchiveClicked = { onConversationArchived?.invoke(conversation) },
                onCategoryChanged = onCategoryChanged,
                isSelected = isCurrentlySelected
            )

            itemPanel.alignmentX = LEFT_ALIGNMENT
            itemPanel.maximumSize =
                java.awt.Dimension(Integer.MAX_VALUE, itemPanel.preferredSize.height)
            itemsPanel.add(itemPanel)
            conversationPanels[conversation.id] = itemPanel
        }
    }
}