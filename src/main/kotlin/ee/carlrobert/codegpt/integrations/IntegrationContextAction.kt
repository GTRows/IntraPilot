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
import git4idea.repo.GitRepositoryManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import javax.swing.DefaultComboBoxModel
import javax.swing.JPanel
import java.awt.BorderLayout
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
            connection.allowsRead(provider, false) || connection.allowsRead(provider, true) || connection.canBrowse(provider)
        }
    }
}

internal fun prepareIntegrationSubmission(
    text: String,
    connections: Map<IntegrationProvider, IntegrationConnection>,
    review: (List<IntegrationLink>) -> String?
): String? {
    val links = IntegrationReader.links(text, connections)
    if (links.isEmpty()) return text
    val reference = review(links) ?: return null
    return if (reference.isEmpty()) text else "$text\n\n$reference"
}

internal fun reviewIntegrationLinks(project: Project, text: String): String? {
    if (!text.contains("https://", ignoreCase = true)) return text
    val connections = IntegrationProvider.entries.associateWith(service<IntegrationSettings>()::connection)
    return prepareIntegrationSubmission(text, connections) { links ->
        val dialog = IntegrationPreviewDialog(project, links.map { it.provider }.distinct(), links)
        if (!dialog.showAndGet() || project.isDisposed) null else dialog.reference
    }
}

private class IntegrationPreviewDialog(
    project: Project,
    providers: List<IntegrationProvider>,
    private val directLinks: List<IntegrationLink> = emptyList()
) : DialogWrapper(project) {
    private val scope = CoroutineScope(SupervisorJob())
    private val provider = ComboBox(providers.toTypedArray())
    private val search = JCheckBox(CodeGPTBundle.get("ui.integration.searchPages"))
    private val target = JBTextField(36)
    private val repositories = ComboBox<String>()
    private val filter = JBTextField(18).apply { emptyText.text = CodeGPTBundle.get("ui.integration.filter") }
    private val browse = JButton(CodeGPTBundle.get("ui.integration.find")).apply {
        addActionListener { findRepositories() }
    }
    private val repositorySearch = JPanel(BorderLayout(6, 0)).apply {
        add(filter, BorderLayout.CENTER)
        add(browse, BorderLayout.EAST)
    }
    private val localRepositories = service<IntegrationSettings>().connection(IntegrationProvider.BITBUCKET).let { connection ->
        val base = if (directLinks.isEmpty() && IntegrationProvider.BITBUCKET in providers && connection.enabled && connection.scope.isBlank())
            runCatching { IntegrationPolicy.parseBase(connection.baseUrl) }.getOrNull() else null
        if (base == null) emptyList() else project.service<GitRepositoryManager>().repositories
            .flatMap { it.remotes }.flatMap { it.urls }
            .mapNotNull { IntegrationReader.remoteRepository(base, it) }.distinct()
    }
    private val preview = JBTextArea(14, 65).apply { isEditable = false }
    private val status = JBLabel()
    private var job: Job? = null
    private val load = JButton(CodeGPTBundle.get("ui.integration.preview")).apply { addActionListener { loadPreview() } }

    var reference: String? = null
        private set

    init {
        title = CodeGPTBundle.get("ui.integration.attachInternalContext")
        setOKButtonText(CodeGPTBundle.get(if (directLinks.isEmpty()) "ui.integration.attachToDraft" else "ui.integration.attachAndSend"))
        setRepositories(localRepositories)
        init()
        clearPreview()
        repositories.addActionListener { clearPreview() }
        filter.document.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(event: DocumentEvent) = clearPreview()
        })
        provider.addActionListener { clearPreview() }
        search.addActionListener { clearPreview() }
        target.document.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(event: DocumentEvent) = clearPreview()
        })
    }

    override fun createLeftSideActions(): Array<javax.swing.Action> {
        if (directLinks.isEmpty()) return super.createLeftSideActions()
        return arrayOf(object : DialogWrapperAction(CodeGPTBundle.get("ui.integration.sendLinkOnly")) {
            override fun doAction(e: java.awt.event.ActionEvent) {
                reference = ""
                close(OK_EXIT_CODE)
            }
        })
    }

    override fun getPreferredFocusedComponent(): JComponent = if (directLinks.isEmpty()) target else load

    override fun createCenterPanel(): JComponent {
        if (directLinks.isNotEmpty()) {
            val targets = JBTextArea(directLinks.size.coerceAtMost(5), 65).apply {
                isEditable = false
                text = directLinks.joinToString("\n") { it.provider.label + "  " + it.url }
                caretPosition = 0
            }
            return FormBuilder.createFormBuilder()
                .addComponent(JBScrollPane(targets))
                .addComponent(load)
                .addComponent(status)
                .addComponentFillVertically(JBScrollPane(preview), 0)
                .panel
        }
        return FormBuilder.createFormBuilder()
        .addLabeledComponent(CodeGPTBundle.get("ui.integration.integration"), provider)
        .addComponentToRightColumn(repositorySearch)
        .addComponentToRightColumn(repositories)
        .addLabeledComponent(CodeGPTBundle.get("ui.integration.reference"), target)
        .addComponentToRightColumn(search)
        .addComponentToRightColumn(load)
        .addComponentToRightColumn(status)
        .addComponentFillVertically(JBScrollPane(preview), 0)
        .panel
    }

    private fun clearPreview() {
        job?.cancel()
        job = null
        reference = null
        preview.text = ""
        setOKActionEnabled(false)
        if (directLinks.isNotEmpty()) {
            load.isEnabled = directLinks.size <= IntegrationReader.MAX_LINKS
            status.text = if (load.isEnabled) CodeGPTBundle.get("ui.integration.previewBeforeSending")
                else CodeGPTBundle.get("ui.integration.tooManyLinks", IntegrationReader.MAX_LINKS)
            return
        }
        status.text = CodeGPTBundle.get("ui.integration.enterALinkOrIdThenPreviewItsContent")
        val selection = provider.selectedItem as? IntegrationProvider
        val connection = selection?.let { service<IntegrationSettings>().connection(it) }
        val canRead = selection != null && connection?.allowsRead(selection, false) == true
        val canSearch = selection != null && connection?.allowsRead(selection, true) == true
        repositorySearch.isVisible = selection != null && connection?.canBrowse(selection) == true
        browse.isEnabled = repositorySearch.isVisible
        repositories.isVisible = selection == IntegrationProvider.BITBUCKET && connection?.scope.isNullOrEmpty() &&
            (repositorySearch.isVisible || localRepositories.isNotEmpty())
        if (selection == IntegrationProvider.BITBUCKET && !canRead)
            status.text = CodeGPTBundle.get("ui.integration.searchOnly")
        search.isVisible = canSearch
        search.isEnabled = canRead && canSearch
        search.isSelected = canSearch && (!canRead || search.isSelected)
        if (search.isVisible && search.isSelected) status.text = CodeGPTBundle.get("ui.integration.enterAPlainTextSearchTerm")
        load.isEnabled = canRead || canSearch
    }

    private fun setRepositories(names: List<String>) {
        val prompt = CodeGPTBundle.get("ui.integration.chooseRepository")
        repositories.model = DefaultComboBoxModel((listOf(prompt) + names).toTypedArray())
        repositories.selectedIndex = if (names.size == 1) 1 else 0
    }

    private fun findRepositories() {
        val query = filter.text.trim()
        clearPreview()
        browse.isEnabled = false
        load.isEnabled = false
        status.text = CodeGPTBundle.get("ui.integration.testing")
        job = scope.launch(EdtDispatchers.Current, start = CoroutineStart.LAZY) {
            try {
                val names = IntegrationReader.repositories(query)
                ensureActive()
                job = null
                setRepositories(names)
                clearPreview()
                if (names.isEmpty()) status.text = CodeGPTBundle.get("ui.integration.noRepositories")
            } catch (error: Exception) {
                ensureActive()
                job = null
                clearPreview()
                status.text = IntegrationReader.diagnostic(error)
            }
        }
        job?.start()
    }

    private fun loadPreview() {
        val selection = provider.selectedItem as? IntegrationProvider ?: return
        val resource = target.text.trim()
        if (directLinks.isEmpty() && resource.isBlank()) return
        clearPreview()
        val searchSpace = search.isVisible && search.isSelected
        status.text = CodeGPTBundle.get("ui.integration.readingTheApprovedService")
        load.isEnabled = false
        job = scope.launch(EdtDispatchers.Current, start = CoroutineStart.LAZY) {
            try {
                val result = if (directLinks.isNotEmpty()) IntegrationReader.previewLinks(directLinks)
                else IntegrationReader.preview(selection, resource, searchSpace,
                    if (repositories.isVisible && repositories.selectedIndex > 0) repositories.selectedItem as? String else null)
                ensureActive()
                reference = result
                preview.text = result
                preview.caretPosition = 0
                status.text = ""
                setOKActionEnabled(true)
            } catch (error: Exception) {
                ensureActive()
                status.text = IntegrationReader.diagnostic(error)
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
