package ee.carlrobert.codegpt.ui.textarea

import com.intellij.ui.ColoredListCellRenderer
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBUI
import ee.carlrobert.codegpt.CodeGPTBundle
import java.awt.BorderLayout
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.ListSelectionModel
import javax.swing.SwingUtilities

internal class SlashCommandMenu(
    private val onChoose: (Entry) -> Unit,
    private val onDismiss: () -> Unit
) : JPanel(BorderLayout()) {
    data class Entry(val name: String, val skillDescription: String? = null, val builtIn: Boolean = false,
                     val parameters: List<String> = emptyList(), val manualOnly: Boolean = false)

    private var loading = false
    private val hint = JBLabel().apply { border = JBUI.Borders.empty(3, 8) }
    private val rows = JBList<Entry>().apply {
        isFocusable = false
        selectionMode = ListSelectionModel.SINGLE_SELECTION
        cellRenderer = object : ColoredListCellRenderer<Entry>() {
            override fun customizeCellRenderer(
                list: JList<out Entry>, value: Entry, index: Int, selected: Boolean, hasFocus: Boolean
            ) {
                append("/" + value.name, SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES)
                if (value.parameters.isNotEmpty()) {
                    append(value.parameters.joinToString(" ", prefix = " ") { "<$it>" }, SimpleTextAttributes.GRAYED_ATTRIBUTES)
                }
                if (value.manualOnly) append("  Manual only", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                val detail = if (value.builtIn) value.skillDescription.orEmpty() else value.skillDescription?.let { CodeGPTBundle.get("ui.command.skill") + "  " + it }
                    ?: CodeGPTBundle.get("ui.command.project")
                append("    " + detail, SimpleTextAttributes.GRAYED_ATTRIBUTES)
            }
        }
        addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(event: MouseEvent) {
                if (!SwingUtilities.isLeftMouseButton(event) || event.clickCount != 1) return
                val index = locationToIndex(event.point)
                if (index >= 0 && getCellBounds(index, index)?.contains(event.point) == true) {
                    onChoose(model.getElementAt(index))
                }
            }
        })
    }
    private val scroll = JBScrollPane(rows).apply {
        horizontalScrollBarPolicy = JBScrollPane.HORIZONTAL_SCROLLBAR_NEVER
        border = JBUI.Borders.empty()
    }
    internal val selectedEntry: Entry? get() = rows.selectedValue

    init {
        isVisible = false
        border = JBUI.Borders.empty(3, 6)
        add(scroll, BorderLayout.CENTER)
        add(hint, BorderLayout.SOUTH)
    }

    fun showMatches(entries: List<Entry>?, prefix: String, chat: Boolean) {
        val matches = entries.orEmpty().filter { it.name.startsWith(prefix, ignoreCase = true) }
        loading = entries == null
        val oldSize = if (isVisible) preferredSize else null
        rows.setListData(matches.toTypedArray())
        rows.visibleRowCount = matches.size.coerceIn(1, 5)
        scroll.isVisible = matches.isNotEmpty()
        if (matches.isNotEmpty()) {
            rows.selectedIndex = 0
            rows.ensureIndexIsVisible(0)
        }
        hint.text = CodeGPTBundle.get(when {
            entries == null -> "ui.command.loading"
            chat && entries.isEmpty() -> "ui.command.chatEmpty"
            matches.isEmpty() -> "ui.command.noMatches"
            else -> "ui.command.keys"
        })
        isVisible = true
        firePropertyChange("preferredSize", oldSize, preferredSize)
        revalidate()
        repaint()
    }

    fun dismiss() {
        if (!isVisible) return
        isVisible = false
        rows.setListData(emptyArray<Entry>())
        firePropertyChange("preferredSize", preferredSize, null)
    }

    fun handleKey(event: KeyEvent): Boolean {
        if (!isVisible || event.modifiersEx != 0) return false
        val count = rows.model.size
        when (event.keyCode) {
            KeyEvent.VK_ESCAPE -> onDismiss()
            KeyEvent.VK_ENTER, KeyEvent.VK_TAB -> if (!loading) onChoose(selectedEntry ?: return false)
            KeyEvent.VK_UP, KeyEvent.VK_DOWN -> {
                if (count == 0) return false
                val delta = if (event.keyCode == KeyEvent.VK_UP) -1 else 1
                rows.selectedIndex = (rows.selectedIndex + delta + count) % count
                rows.ensureIndexIsVisible(rows.selectedIndex)
            }
            else -> return false
        }
        event.consume()
        return true
    }
}

