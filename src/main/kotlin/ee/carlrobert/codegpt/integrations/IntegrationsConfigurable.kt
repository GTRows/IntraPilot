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
import java.awt.datatransfer.StringSelection
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JComponent
import javax.swing.JPanel

class IntegrationsConfigurable : Configurable {
    private var fields: Map<IntegrationProvider, ConnectionFields> = emptyMap()
    private val settings: IntegrationSettings get() = service()

    override fun getDisplayName() = CodeGPTBundle.get("ui.integration.internalIntegrations")

    override fun createComponent(): JComponent {
        fields = IntegrationProvider.entries.associateWith { ConnectionFields(it) }
        reset()
        return JBTabbedPane().apply {
            fields.forEach { (provider, form) -> addTab(provider.label, form.panel()) }
        }
    }

    override fun isModified(): Boolean = fields.any { (provider, form) ->
        form.connection() != settings.connection(provider) || form.token.password.isNotEmpty() || form.removeToken.isSelected
    }

    override fun apply() {
        val connections = fields.mapValues { (provider, form) ->
            val connection = form.connection()
            try {
                if (connection.enabled || connection.baseUrl.isNotEmpty()) IntegrationPolicy.parseBase(connection.baseUrl)
                if (connection.enabled || connection.scope.isNotEmpty()) IntegrationPolicy.validateScope(provider, connection.scope)
                require(!form.removeToken.isSelected || form.token.password.isEmpty())
            } catch (_: Exception) {
                throw ConfigurationException(CodeGPTBundle.get("ui.integration.invalidConnection", provider.label))
            }
            connection
        }
        fields.forEach { (provider, form) ->
            val password = form.token.password
            try {
                if (form.removeToken.isSelected) {
                    CredentialsStore.setCredential(provider.credentialKey, null)
                } else if (password.isNotEmpty()) {
                    CredentialsStore.setCredential(provider.credentialKey, String(password))
                }
            } finally {
                password.fill('\u0000')
            }
        }
        settings.save(connections)
        reset()
    }

    override fun reset() {
        fields.forEach { (provider, form) -> form.reset(settings.connection(provider)) }
    }

    override fun disposeUIResources() {
        fields.values.forEach { it.token.text = "" }
        fields = emptyMap()
    }

    private class ConnectionFields(private val provider: IntegrationProvider) {
        private val enabled = JCheckBox(CodeGPTBundle.get("ui.integration.enable", provider.label))
        private val baseUrl = JBTextField(32)
        private val scope = JBTextField(32)
        private val readResource = JCheckBox(when (provider) {
            IntegrationProvider.BITBUCKET, IntegrationProvider.GITHUB -> CodeGPTBundle.get("ui.integration.readPullRequestsAndDiffs")
            IntegrationProvider.CONFLUENCE -> CodeGPTBundle.get("ui.integration.readApprovedPages")
            IntegrationProvider.GITLAB -> CodeGPTBundle.get("ui.integration.readMergeRequestsAndDiffs")
        })
        private val searchSpace = JCheckBox(CodeGPTBundle.get("ui.integration.searchTheApprovedSpace"))
        val token = JBPasswordField().apply { columns = 32 }
        val removeToken = JCheckBox(CodeGPTBundle.get("ui.integration.removeSavedToken"))
        private val bindingStatus = JBLabel()

        init {
            enabled.addItemListener { updatePermissionAvailability() }
        }

        fun connection() = IntegrationConnection(
            enabled.isSelected, baseUrl.text.trim(), scope.text.trim(), readResource.isSelected, searchSpace.isSelected
        )

        fun reset(connection: IntegrationConnection) {
            enabled.isSelected = connection.enabled
            baseUrl.text = connection.baseUrl
            scope.text = connection.scope
            readResource.isSelected = connection.readResource
            searchSpace.isSelected = connection.searchSpace
            updatePermissionAvailability()
            token.text = ""
            removeToken.isSelected = false
            bindingStatus.text = ""
        }

        private fun updatePermissionAvailability() {
            readResource.isEnabled = enabled.isSelected
            searchSpace.isEnabled = enabled.isSelected
        }

        fun panel(): JPanel {
            val binding = JButton(CodeGPTBundle.get("ui.integration.copyCredentialBindingId")).apply {
                addActionListener {
                    val id = runCatching { CredentialsStore.bindingId(provider.credentialKey) }.getOrNull()
                    if (id == null) {
                        bindingStatus.text = CodeGPTBundle.get("ui.integration.saveAReadOnlyTokenBeforeCopyingItsBindingId")
                    } else {
                        CopyPasteManager.getInstance().setContents(StringSelection(id))
                        bindingStatus.text = CodeGPTBundle.get("ui.integration.bindingIdCopiedForAdministratorApproval")
                    }
                }
            }
            return FormBuilder.createFormBuilder()
                .addComponent(enabled)
                .addLabeledComponent(CodeGPTBundle.get("ui.integration.serverUrl"), baseUrl)
                .addLabeledComponent(if (provider == IntegrationProvider.CONFLUENCE) CodeGPTBundle.get("ui.integration.spaceKey") else CodeGPTBundle.get("ui.integration.repository"), scope)
                .addComponentToRightColumn(JBLabel(CodeGPTBundle.get("ui.integration.scopeFormat", provider.scopeExample)))
                .addLabeledComponent(CodeGPTBundle.get("ui.integration.allowedActions"), readResource)
                .apply {
                    if (provider == IntegrationProvider.CONFLUENCE) addComponentToRightColumn(searchSpace)
                }
                .addLabeledComponent(CodeGPTBundle.get("ui.integration.newReadOnlyToken"), token)
                .addComponentToRightColumn(removeToken)
                .addComponentToRightColumn(binding)
                .addComponentToRightColumn(bindingStatus)
                .addComponent(JBLabel(CodeGPTBundle.get("ui.integration.theServerScopeAndCredentialBindingRequireAdministratorApproval")))
                .addComponentFillVertically(JPanel(), 0).panel
        }
    }
}
