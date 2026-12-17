package ee.carlrobert.codegpt.ui.textarea

import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.ui.ColoredListCellRenderer
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.components.BorderLayoutPanel
import ee.carlrobert.codegpt.CodeGPTBundle
import ee.carlrobert.codegpt.util.coroutines.EdtDispatchers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import javax.swing.DefaultListModel
import javax.swing.JComponent
import javax.swing.JList
import javax.swing.event.DocumentEvent

internal class JavaSymbolPickerDialog(project: Project, initialQuery: String) : DialogWrapper(project) {
    private val owner = project
    private val group = ComposerSymbolsGroup(project)
    private val related = javax.swing.JPanel(java.awt.GridLayout(0, 1))
    private val boxes = linkedMapOf<RelatedSymbolFile, com.intellij.ui.components.JBCheckBox>()
    private var suggestions: Job? = null
    private val lifetime = SupervisorJob()
    private var search: Job? = null
    private val field = JBTextField(initialQuery, 30)
    private val status = JBLabel()
    private val entries = DefaultListModel<ComposerSymbolActionItem>()
    private val results = JBList(entries)
    val selectedSymbol: ComposerSymbolActionItem? get() = results.selectedValue

    init {
        title = CodeGPTBundle.get("ui.context.javaSymbols")
        setOKButtonText(CodeGPTBundle.get("ui.context.attachSymbol"))
        results.cellRenderer = object : ColoredListCellRenderer<ComposerSymbolActionItem>() {
            override fun customizeCellRenderer(
                list: JList<out ComposerSymbolActionItem>,
                value: ComposerSymbolActionItem?,
                index: Int,
                selected: Boolean,
                hasFocus: Boolean
            ) {
                if (value == null) return
                append(value.signature)
                if (value.includesCallers) append(" + callers")
                append("  " + value.relativePath, SimpleTextAttributes.GRAYED_ATTRIBUTES)
            }
        }
        results.addListSelectionListener {
            if (!it.valueIsAdjusting) {
                isOKActionEnabled = selectedSymbol != null
                suggest()
            }
        }
        field.document.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(event: DocumentEvent) = load()
        })
        field.addHierarchyListener { event ->
            if ((event.changeFlags and java.awt.event.HierarchyEvent.SHOWING_CHANGED.toLong()) != 0L && field.isShowing) {
                load()
            }
        }
        init()
    }

    private fun suggest() {
        suggestions?.cancel()
        boxes.clear()
        related.removeAll()
        related.revalidate()
        related.repaint()
        val symbol = selectedSymbol ?: return
        suggestions = CoroutineScope(lifetime + EdtDispatchers.Current).launch {
            delay(200)
            val files = try {
                symbol.relatedFiles(owner)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                emptyList()
            }
            if (symbol !== selectedSymbol || !lifetime.isActive || owner.isDisposed) return@launch
            for (file in files) {
                val label = file.reason + " | " + file.path + " | " + file.bytes + " bytes"
                val box = com.intellij.ui.components.JBCheckBox(label, false)
                boxes[file] = box
                related.add(box)
            }
            related.revalidate()
            related.repaint()
        }
    }

    fun attachSelectedFiles(project: Project, panel: UserInputPanel) {
        if (project !== owner || project.isDisposed) return
        val selected = com.intellij.openapi.application.runReadAction {
            boxes.filter { (file, box) -> box.isSelected && file.current(project) }.keys.map { it.file }
        }
        panel.includeFiles(selected.toMutableList())
    }

    private fun load() {
        search?.cancel()
        entries.clear()
        isOKActionEnabled = false
        val query = field.text.trim()
        if (query.length < 2) {
            status.text = CodeGPTBundle.get("ui.context.symbolPrompt")
            return
        }
        status.text = CodeGPTBundle.get("ui.context.symbolSearching")
        search = CoroutineScope(lifetime + EdtDispatchers.Current).launch {
            delay(150)
            val matches = group.getLookupItems(query)
            if (field.text.trim() != query) return@launch
            for (match in matches) entries.addElement(match)
            if (matches.isNotEmpty()) results.selectedIndex = 0
            status.text = if (matches.isEmpty()) CodeGPTBundle.get("ui.context.symbolsNotFound") else ""
        }
    }

    override fun getPreferredFocusedComponent(): JComponent = field

    override fun createCenterPanel(): JComponent = BorderLayoutPanel(0, JBUI.scale(6))
        .addToTop(field)
        .addToCenter(JBScrollPane(results).apply { preferredSize = JBUI.size(540, 210) })
        .addToBottom(BorderLayoutPanel().addToTop(status)
            .addToCenter(JBScrollPane(related).apply {
                preferredSize = JBUI.size(540, 110)
                border = javax.swing.BorderFactory.createTitledBorder("Related files to attach (optional)")
            }))

    override fun dispose() {
        lifetime.cancel()
        super.dispose()
    }
}
