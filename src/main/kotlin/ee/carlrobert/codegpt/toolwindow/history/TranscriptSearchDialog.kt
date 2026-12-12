package ee.carlrobert.codegpt.toolwindow.history

import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.DoubleClickListener
import com.intellij.ui.SearchTextField
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.FormBuilder
import ee.carlrobert.codegpt.CodeGPTBundle
import ee.carlrobert.codegpt.toolwindow.chat.ui.ChatToolWindowScrollablePanel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.Dimension
import java.awt.event.MouseEvent
import javax.swing.DefaultListModel
import javax.swing.JComponent
import javax.swing.event.DocumentEvent

class TranscriptSearchDialog private constructor(project: Project, private val turns: List<TranscriptTurn>) :
    DialogWrapper(project) {
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var searchJob: Job? = null
    private val field = SearchTextField()
    private val displayModel = DefaultListModel<String>()
    private val list = JBList(displayModel)
    private var matches = emptyList<TranscriptMatch>()
    private val status = com.intellij.ui.components.JBLabel()

    init {
        title = CodeGPTBundle.get("ui.history.findInConversation")
        setOKButtonText(CodeGPTBundle.get("ui.history.goToMessage"))
        init()
        setOKActionEnabled(false)
        list.selectionMode = javax.swing.ListSelectionModel.SINGLE_SELECTION
        list.addListSelectionListener { setOKActionEnabled(list.selectedIndex in matches.indices) }
        object : DoubleClickListener() {
            override fun onDoubleClick(event: MouseEvent): Boolean {
                if (list.selectedIndex !in matches.indices) return false
                doOKAction()
                return true
            }
        }.installOn(list)
        field.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) = refresh()
        })
    }

    override fun getPreferredFocusedComponent(): JComponent = field.textEditor

    override fun createCenterPanel(): JComponent = FormBuilder.createFormBuilder()
        .addComponent(field)
        .addComponentFillVertically(JBScrollPane(list).apply { preferredSize = Dimension(540, 280) }, 0)
        .addComponent(status)
        .panel

    private fun refresh() {
        searchJob?.cancel()
        matches = emptyList()
        displayModel.clear()
        status.text = ""
        setOKActionEnabled(false)
        val query = field.text
        if (query.isBlank()) return
        searchJob = scope.launch {
            val result = withContext(Dispatchers.Default) { TranscriptSearch.find(turns, query) { ensureActive() } }
            ensureActive()
            matches = result
            displayModel.addAll(result.map {
                val label = CodeGPTBundle.get(if (it.response) "ui.history.answerMatch" else "ui.history.promptMatch")
                "$label    ${it.snippet}"
            })
            if (result.isNotEmpty()) list.selectedIndex = 0
            status.text = when {
                result.isEmpty() -> CodeGPTBundle.get("ui.history.noMessageMatches")
                result.size == TranscriptSearch.RESULT_LIMIT -> CodeGPTBundle.get("ui.history.messageMatchLimit")
                else -> ""
            }
        }
    }

    override fun dispose() {
        scope.cancel()
        super.dispose()
    }

    companion object {
        @JvmStatic
        fun show(project: Project, transcript: ChatToolWindowScrollablePanel) {
            val dialog = TranscriptSearchDialog(project, transcript.snapshotTranscript())
            if (dialog.showAndGet() && !project.isDisposed) {
                dialog.matches.getOrNull(dialog.list.selectedIndex)?.let {
                    transcript.scrollToMessage(it.turnId, it.response)
                }
            }
        }
    }
}
