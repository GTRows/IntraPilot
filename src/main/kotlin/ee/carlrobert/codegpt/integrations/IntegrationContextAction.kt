package ee.carlrobert.codegpt.integrations

import ee.carlrobert.codegpt.CodeGPTBundle
import com.intellij.icons.AllIcons
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.FormBuilder
import ee.carlrobert.codegpt.ui.textarea.UserInputPanel
import ee.carlrobert.codegpt.ui.textarea.lookup.action.AbstractLookupActionItem
import ee.carlrobert.codegpt.util.coroutines.EdtDispatchers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JComponent
import javax.swing.event.DocumentEvent

internal class IntegrationContextAction : AbstractLookupActionItem() {
    override val displayName = CodeGPTBundle.get("ui.integration.internalContext")
    override val icon = AllIcons.General.Web
    override val enabled: Boolean
        get() = enabledProviders().isNotEmpty()

    override fun execute(project: Project, userInputPanel: UserInputPanel) {
        val providers = enabledProviders()
        if (providers.isEmpty()) return
        val dialog = IntegrationPreviewDialog(project, providers)
        if (dialog.showAndGet() && !project.isDisposed) {
            dialog.reference?.let(userInputPanel::attachIntegrationReference)
        }
    }

    private fun enabledProviders(): List<IntegrationProvider> {
        val settings = service<IntegrationSettings>()
        return IntegrationProvider.entries.filter { provider ->
            val connection = settings.connection(provider)
            connection.allowsRead(provider, false) || connection.allowsRead(provider, true)
        }
    }
}

private class IntegrationPreviewDialog(project: Project, providers: List<IntegrationProvider>) : DialogWrapper(project) {
    private val scope = CoroutineScope(SupervisorJob())
    private val provider = ComboBox(providers.toTypedArray())
    private val search = JCheckBox(CodeGPTBundle.get("ui.integration.searchTheApprovedConfluenceSpace"))
    private val target = JBTextField(36)
    private val preview = JBTextArea(14, 65).apply { isEditable = false }
    private val status = JBLabel()
    private var job: Job? = null
    private val load = JButton(CodeGPTBundle.get("ui.integration.preview")).apply { addActionListener { loadPreview() } }

    var reference: String? = null
        private set

    init {
        title = CodeGPTBundle.get("ui.integration.attachInternalContext")
        setOKButtonText(CodeGPTBundle.get("ui.integration.attachToDraft"))
        init()
        clearPreview()
        provider.addActionListener { clearPreview() }
        search.addActionListener { clearPreview() }
        target.document.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(event: DocumentEvent) = clearPreview()
        })
    }

    override fun getPreferredFocusedComponent(): JComponent = target

    override fun createCenterPanel(): JComponent = FormBuilder.createFormBuilder()
        .addLabeledComponent(CodeGPTBundle.get("ui.integration.integration"), provider)
        .addLabeledComponent(CodeGPTBundle.get("ui.integration.reference"), target)
        .addComponentToRightColumn(search)
        .addComponentToRightColumn(load)
        .addComponentToRightColumn(status)
        .addComponentFillVertically(JBScrollPane(preview), 0)
        .panel

    private fun clearPreview() {
        job?.cancel()
        job = null
        reference = null
        preview.text = ""
        status.text = CodeGPTBundle.get("ui.integration.enterALinkOrIdThenPreviewItsContent")
        val selection = provider.selectedItem as? IntegrationProvider
        val connection = selection?.let { service<IntegrationSettings>().connection(it) }
        val canRead = selection != null && connection?.allowsRead(selection, false) == true
        val canSearch = selection != null && connection?.allowsRead(selection, true) == true
        search.isVisible = canSearch
        search.isEnabled = canRead && canSearch
        search.isSelected = canSearch && (!canRead || search.isSelected)
        if (search.isVisible && search.isSelected) status.text = CodeGPTBundle.get("ui.integration.enterAPlainTextSearchTerm")
        load.isEnabled = canRead || canSearch
        setOKActionEnabled(false)
    }

    private fun loadPreview() {
        val selection = provider.selectedItem as? IntegrationProvider ?: return
        val resource = target.text.trim()
        if (resource.isBlank()) return
        clearPreview()
        val searchSpace = search.isVisible && search.isSelected
        status.text = CodeGPTBundle.get("ui.integration.readingTheApprovedService")
        load.isEnabled = false
        job = scope.launch(EdtDispatchers.Current, start = CoroutineStart.LAZY) {
            try {
                val result = IntegrationReader.preview(selection, resource, searchSpace)
                ensureActive()
                reference = result
                preview.text = result
                preview.caretPosition = 0
                status.text = ""
                setOKActionEnabled(true)
            } catch (_: Exception) {
                ensureActive()
                status.text = CodeGPTBundle.get("ui.integration.unableToReadCheckTheLinkOrIdApprovalAndSavedToken")
            } finally {
                if (isActive) {
                    job = null
                    load.isEnabled = true
                }
            }
        }
        job?.start()
    }

    override fun dispose() {
        scope.cancel()
        super.dispose()
    }
}
