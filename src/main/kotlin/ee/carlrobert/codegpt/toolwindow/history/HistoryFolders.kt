// Modified by the IntraPilot contributors.
package ee.carlrobert.codegpt.toolwindow.history

import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.ui.Messages
import ee.carlrobert.codegpt.ui.PilotIcon
import ee.carlrobert.codegpt.CodeGPTBundle
import java.awt.BorderLayout
import com.intellij.util.ui.JBUI
import javax.swing.*

object HistoryFolders {
    private const val CATALOG = "intrapilot.history.categories"

    private fun valid(value: String) = value.length <= 40 &&
        value.none { it.isISOControl() || it == '<' || it == '>' }

    private fun names() = PropertiesComponent.getInstance().getValue(CATALOG).orEmpty()
        .lines().filter { it.isNotBlank() && valid(it) }

    @Synchronized
    internal fun remember(values: Iterable<String>) {
        val before = names()
        val after = (before + values.filter { it.isNotBlank() && valid(it) }).distinct().sortedWith(String.CASE_INSENSITIVE_ORDER)
        if (before != after) PropertiesComponent.getInstance().setValue(CATALOG, after.joinToString("\n"))
    }

    internal class Picker(private val reload: () -> Unit, newTab: (String) -> Unit) : JPanel(BorderLayout(4, 0)) {
        private class Choice(val value: String?) {
            override fun toString() = when (value) {
                null -> CodeGPTBundle.get("ui.category.all")
                "" -> CodeGPTBundle.get("ui.category.recent")
                else -> value
            }
        }

        private val combo = JComboBox<Choice>().apply {
            accessibleContext.accessibleName = CodeGPTBundle.get("ui.category.title")
            minimumSize = java.awt.Dimension(50, preferredSize.height)
        }
        private var changing = false
        val selected: String? get() = (combo.selectedItem as? Choice)?.value

        init {
            isOpaque = false
            refresh("")
            combo.addActionListener { if (!changing) reload() }
            add(combo, BorderLayout.CENTER)
            val tools = JPanel(java.awt.FlowLayout(java.awt.FlowLayout.TRAILING, 2, 0)).apply { isOpaque = false }
            fun button(name: String, symbol: Icon, action: () -> Unit) {
                tools.add(JButton(symbol).apply {
                    toolTipText = name
                    preferredSize = JBUI.size(26, 26)
                    isContentAreaFilled = false
                    border = JBUI.Borders.empty(3)
                    cursor = java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.HAND_CURSOR)
                    accessibleContext.accessibleName = name
                    addActionListener { action() }
                })
            }
            button(CodeGPTBundle.get("ui.category.create"), PilotIcon.CATEGORY) {
                val input = Messages.showInputDialog(this, CodeGPTBundle.get("ui.category.title"),
                    CodeGPTBundle.get("ui.category.create"), PilotIcon.CATEGORY)?.trim()
                if (input != null) {
                    if (!valid(input) || input.isBlank()) {
                        Messages.showErrorDialog(this, CodeGPTBundle.get("ui.category.invalid"), CodeGPTBundle.get("ui.category.title"))
                    } else {
                        remember(listOf(input))
                        refresh(input)
                        reload()
                    }
                }
            }
            button(CodeGPTBundle.get("ui.category.start"), PilotIcon.NEW) { newTab(selected.orEmpty()) }
            add(tools, BorderLayout.EAST)
            addHierarchyListener { if (isShowing) refresh() }
        }

        fun refresh(selection: String? = selected) {
            changing = true
            try {
                val choices = listOf("", null) + names()
                combo.model = DefaultComboBoxModel(choices.map(::Choice).toTypedArray())
                combo.selectedIndex = choices.indexOf(selection).coerceAtLeast(0)
            } finally {
                changing = false
            }
        }
    }

    private fun key(id: String) = "intrapilot.history.folder.$id"

    fun label(id: String): String = PropertiesComponent.getInstance().getValue(key(id)).orEmpty()

    fun title(id: String, text: String): String = label(id).let { if (it.isBlank()) text else "[$it] $text" }

    @JvmStatic
    fun clear(id: String) = PropertiesComponent.getInstance().unsetValue(key(id))

    internal fun assign(id: String, input: String): Boolean {
        val value = input.trim()
        if (!valid(value)) return false
        if (value.isNotEmpty()) remember(listOf(value))
        if (value.isEmpty()) clear(id) else PropertiesComponent.getInstance().setValue(key(id), value)
        return true
    }

    fun choose(parent: JComponent, id: String): Boolean {
        val options = JComboBox((listOf("") + names()).toTypedArray()).apply {
            isEditable = true
            selectedItem = label(id)
        }
        if (JOptionPane.showConfirmDialog(parent, options, CodeGPTBundle.get("ui.category.move"),
                JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE) != JOptionPane.OK_OPTION) return false
        val input = options.editor.item?.toString() ?: return false
        if (assign(id, input)) return true
        Messages.showErrorDialog(parent, CodeGPTBundle.get("ui.category.invalid"), CodeGPTBundle.get("ui.category.title"))
        return false
    }
}
