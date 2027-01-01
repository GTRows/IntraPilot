package ee.carlrobert.codegpt.integrations

import ee.carlrobert.codegpt.CodeGPTBundle
import com.intellij.openapi.components.service
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.options.Configurable
import com.intellij.openapi.options.ConfigurationException
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBPasswordField
import com.intellij.ui.components.JBTabbedPane
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.FormBuilder
import ee.carlrobert.codegpt.credentials.CredentialsStore
import com.intellij.ui.DocumentAdapter
import ee.carlrobert.codegpt.util.coroutines.EdtDispatchers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import javax.swing.event.DocumentEvent
import java.awt.datatransfer.StringSelection
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JComponent
import javax.swing.JPanel

class IntegrationsConfigurable(private val project: com.intellij.openapi.project.Project) : Configurable {
    private val research = WikiConfigurable(project)
    private val sites = SiteEditor(project)
    private var fields: Map<IntegrationProvider, ConnectionFields> = emptyMap()
    private val settings: IntegrationSettings get() = service()

    override fun getDisplayName() = CodeGPTBundle.get("ui.integration.internalIntegrations")

    override fun createComponent(): JComponent {
        fields = IntegrationProvider.entries.associateWith { ConnectionFields(it) }
        reset()
        return JBTabbedPane().apply {
            fields.forEach { (provider, form) ->
                val panel = if (provider == IntegrationProvider.CONFLUENCE) FormBuilder.createFormBuilder()
                    .addComponent(form.panel()).addSeparator().addComponent(research.createComponent()).panel
                else form.panel()
                addTab(provider.label, com.intellij.ui.components.JBScrollPane(panel))
            }
            addTab("Other", sites.panel)
        }
    }

    override fun isModified() = sites.modified() || research.isModified() || fields.values.any { it.modified() }

    override fun apply() {
        sites.validate()
        val connections = fields.mapValues { (_, form) -> form.validated() }
        val provider = IntegrationProvider.CONFLUENCE
        val wiki = fields.getValue(provider)
        val current = connections.getValue(provider)
        val old = settings.connection(provider)
        val token = when {
            wiki.removeToken.isSelected -> null
            wiki.newToken().isNotEmpty() -> "pending"
            current.baseUrl == old.baseUrl -> settings.localBinding(provider, old)
            else -> null
        }
        if (token != null && token != "pending" && (research.isModified() || wiki.modified()) &&
            !wiki.removeToken.isSelected && CredentialsStore.bindingId(provider.credentialKey) != token)
            throw ConfigurationException("The saved Confluence token is unavailable. Enter the token again.")
        val saveResearch = if (research.isModified() || wiki.modified()) research.prepare(current, token) else null
        val bindings = mutableMapOf<IntegrationProvider, String?>()
        fields.forEach { (provider, form) ->
            val value = form.newToken()
            if (value.isNotEmpty() || form.removeToken.isSelected) {
                CredentialsStore.setCredential(provider.credentialKey, value.ifEmpty { null })
                bindings[provider] = if (value.isEmpty()) null else CredentialsStore.bindingId(provider.credentialKey)
            }
        }
        saveResearch?.invoke(bindings.getOrDefault(provider, token))
        settings.save(connections, bindings)
        sites.save()
        reset()
    }

    override fun reset() {
        sites.reset()
        research.reset()
        fields.forEach { (provider, form) -> form.reset(settings.connection(provider)) }
    }

    override fun disposeUIResources() {
        sites.dispose()
        fields.values.forEach { it.dispose() }
        fields = emptyMap()
    }

    private inner class ConnectionFields(private val provider: IntegrationProvider) {
        private val enabled = JCheckBox(CodeGPTBundle.get("ui.integration.enable", provider.label))
        private val baseUrl = JBTextField(32)
        private val scope = JBTextField(32)
        private val allow = JBTextField(32)
        private val deny = JBTextField(32)
        private val readResource = JCheckBox(when (provider) {
            IntegrationProvider.BITBUCKET, IntegrationProvider.GITHUB -> CodeGPTBundle.get("ui.integration.readPullRequests")
            IntegrationProvider.CONFLUENCE -> CodeGPTBundle.get("ui.integration.readPages")
            IntegrationProvider.GITLAB -> CodeGPTBundle.get("ui.integration.readMergeRequests")
        })
        private val searchSpace = JCheckBox(CodeGPTBundle.get("ui.integration.searchPages"))
        private val readDiff = JCheckBox(CodeGPTBundle.get("ui.integration.readDiff"))
        private val searchRepositories = JCheckBox(CodeGPTBundle.get("ui.integration.searchRepositories"))
        private val askCreate = JCheckBox(CodeGPTBundle.get("ui.integration.askCreate"))
        private val askComment = JCheckBox(CodeGPTBundle.get("ui.integration.askComment"))
        val token = JBPasswordField().apply { columns = 32 }
        val removeToken = JCheckBox(CodeGPTBundle.get("ui.integration.removeSavedToken"))
        private val bindingStatus = JBLabel()

        private val tasks = CoroutineScope(SupervisorJob())
        private var testJob: Job? = null
        private val testButton = JButton(CodeGPTBundle.get("ui.integration.test")).apply {
            addActionListener { testConnection() }
        }

        init {
            listOf(enabled, readResource, searchSpace, readDiff, searchRepositories, askCreate, askComment, removeToken).forEach {
                it.addItemListener { changed() }
            }
            listOf(baseUrl, scope, token, allow, deny).forEach {
                it.document.addDocumentListener(object : DocumentAdapter() {
                    override fun textChanged(event: DocumentEvent) = changed()
                })
            }
        }

        private fun changed() {
            testJob?.cancel()
            bindingStatus.text = ""
            updatePermissionAvailability()
        }

        fun modified() = connection() != settings.connection(provider) || token.document.length > 0 || removeToken.isSelected

        fun newToken(): String {
            val password = token.password
            return try {
                val raw = String(password).trim()
                if (provider.supportsDiscovery && raw.startsWith("Bearer ", true)) raw.substring(7).trim() else raw
            } finally {
                password.fill('\u0000')
            }
        }

        fun validated(): IntegrationConnection {
            val current = connection()
            val value = newToken()
            if (token.document.length > 0 && (removeToken.isSelected ||
                    value.length !in 8..4096 || value.any { it !in '!'..'~' })) {
                throw ConfigurationException(CodeGPTBundle.get("ui.integration.invalidToken", provider.label))
            }
            val url = if (current.enabled || current.baseUrl.isNotEmpty() || value.isNotEmpty()) {
                try {
                    IntegrationPolicy.parseBase(current.baseUrl).toASCIIString()
                } catch (_: Exception) {
                    throw ConfigurationException(CodeGPTBundle.get("ui.integration.invalidUrl", provider.label))
                }
            } else ""
            try { current.filters.validate(provider) } catch (_: IllegalArgumentException) {
                throw ConfigurationException("Use comma-separated " + provider.scopeExample + " values in " + provider.label + " filters.")
            }
            if (current.scope.isNotEmpty()) {
                try {
                    IntegrationPolicy.validateScope(provider, current.scope)
                } catch (_: IllegalArgumentException) {
                    throw ConfigurationException(CodeGPTBundle.get("ui.integration.invalidScope", provider.label, provider.scopeExample))
                }
            }
            val old = settings.connection(provider)
            if (provider.supportsDiscovery && current.enabled && value.isEmpty() && !removeToken.isSelected &&
                old.baseUrl != url && settings.localBinding(provider, old) != null) {
                throw ConfigurationException(CodeGPTBundle.get("ui.integration.reenterToken", provider.label))
            }
            return current.copy(baseUrl = url)
        }

        private fun testConnection() {
            if (modified()) {
                bindingStatus.text = CodeGPTBundle.get("ui.connection.applyBeforeTesting")
                return
            }
            testButton.isEnabled = false
            bindingStatus.text = CodeGPTBundle.get("ui.integration.testing")
            testJob = tasks.launch(EdtDispatchers.Current) {
                try {
                    IntegrationReader.test(provider)
                    ensureActive()
                    bindingStatus.text = CodeGPTBundle.get("ui.integration.reachable")
                } catch (error: Exception) {
                    ensureActive()
                    bindingStatus.text = IntegrationReader.diagnostic(error)
                } finally {
                    if (coroutineContext[Job]?.isActive == true) updatePermissionAvailability()
                }
            }
        }

        fun dispose() {
            tasks.cancel()
            token.text = ""
        }

        fun connection() = IntegrationConnection(
            enabled.isSelected, baseUrl.text.trim(), scope.text.trim(), readResource.isSelected, searchSpace.isSelected,
            readDiff.isSelected, searchRepositories.isSelected, askCreate.isSelected, askComment.isSelected, ScopeFilters(allow.text.trim(), deny.text.trim())
        )

        fun reset(connection: IntegrationConnection) {
            enabled.isSelected = connection.enabled
            baseUrl.text = connection.baseUrl
            scope.text = connection.scope
            allow.text = connection.filters.allow
            deny.text = connection.filters.deny
            readResource.isSelected = connection.readResource
            searchSpace.isSelected = connection.searchSpace
            readDiff.isSelected = connection.readDiff
            searchRepositories.isSelected = connection.searchRepositories
            askCreate.isSelected = connection.askCreate
            askComment.isSelected = connection.askComment
            changed()
            token.text = ""
            removeToken.isSelected = false
            token.emptyText.text = if (settings.localBinding(provider, connection) != null)
                CodeGPTBundle.get("ui.integration.savedToken") else ""
        }

        private fun updatePermissionAvailability() {
            readResource.isEnabled = enabled.isSelected
            searchSpace.isEnabled = enabled.isSelected
            readDiff.isEnabled = enabled.isSelected
            searchRepositories.isEnabled = enabled.isSelected
            askCreate.isEnabled = enabled.isSelected
            askComment.isEnabled = enabled.isSelected
            testButton.isEnabled = enabled.isSelected
        }

        fun panel(): JPanel {
            val binding = JButton(CodeGPTBundle.get("ui.integration.copyCredentialBindingId")).apply {
                addActionListener {
                    val id = runCatching { CredentialsStore.bindingId(provider.credentialKey) }.getOrNull()
                    if (id == null) {
                        bindingStatus.text = CodeGPTBundle.get("ui.integration.saveTokenBeforeBinding")
                    } else {
                        CopyPasteManager.getInstance().setContents(StringSelection(id))
                        bindingStatus.text = CodeGPTBundle.get("ui.integration.bindingIdCopiedForAdministratorApproval")
                    }
                }
            }
            return FormBuilder.createFormBuilder()
                .addComponent(enabled)
                .addComponent(JBLabel(CodeGPTBundle.get("ui.integration.agentLinkRead")))
                .addLabeledComponent(CodeGPTBundle.get("ui.integration.serverUrl"), baseUrl)
                .addLabeledComponent(CodeGPTBundle.get(when (provider) {
                    IntegrationProvider.BITBUCKET -> "ui.integration.httpToken"
                    IntegrationProvider.CONFLUENCE -> "ui.integration.personalToken"
                    else -> "ui.integration.newAccessToken"
                }), token)
                .addComponentToRightColumn(removeToken)
                .addLabeledComponent(CodeGPTBundle.get(when (provider) {
                    IntegrationProvider.BITBUCKET -> "ui.integration.optionalRepository"
                    IntegrationProvider.CONFLUENCE -> "ui.integration.optionalSpace"
                    else -> "ui.integration.repository"
                }), scope)
                .addComponentToRightColumn(JBLabel(when (provider) {
                    IntegrationProvider.BITBUCKET -> CodeGPTBundle.get("ui.integration.repoHelp")
                    IntegrationProvider.CONFLUENCE -> CodeGPTBundle.get("ui.integration.spaceHelp")
                    else -> CodeGPTBundle.get("ui.integration.scopeFormat", provider.scopeExample) + " Optional for links. Required for review actions."
                }))
                .addLabeledComponent("Allow only (optional)", allow)
                .addLabeledComponent("Exclude (optional)", deny)
                .addComponentToRightColumn(JBLabel("Comma-separated " + provider.scopeExample + " values. Exclusions take priority."))
                .addLabeledComponent(CodeGPTBundle.get("ui.integration.allowedActions"), readResource)
                .apply {
                    if (provider == IntegrationProvider.CONFLUENCE) addComponentToRightColumn(searchSpace)
                    else addComponentToRightColumn(readDiff)
                    if (provider == IntegrationProvider.BITBUCKET) addComponentToRightColumn(searchRepositories)
                    if (provider != IntegrationProvider.CONFLUENCE) {
                        addComponentToRightColumn(askCreate)
                        addComponentToRightColumn(askComment)
                        addComponentToRightColumn(JBLabel(CodeGPTBundle.get("ui.integration.askHelp")))
                    }
                    if (provider.supportsDiscovery) addComponentToRightColumn(testButton)
                    else {
                        addComponentToRightColumn(binding)
                        addComponent(JBLabel(CodeGPTBundle.get("ui.integration.theServerScopeAndCredentialBindingRequireAdministratorApproval")))
                    }
                }
                .addComponentToRightColumn(bindingStatus)
                .addComponentFillVertically(JPanel(), 0).panel
        }
    }
}
