// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.settings.service.custom.form

import com.intellij.openapi.ui.ComboBox
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.FormBuilder
import ee.carlrobert.codegpt.CodeGPTBundle
import ee.carlrobert.codegpt.agent.clients.CatalogModel
import ee.carlrobert.codegpt.agent.clients.MissingConnectionApprovalFile
import ee.carlrobert.codegpt.agent.clients.ModelCatalogNotApproved
import ee.carlrobert.codegpt.agent.clients.ModelDiscovery
import ee.carlrobert.codegpt.completions.CompletionRequestService
import ee.carlrobert.codegpt.settings.service.custom.CustomServiceChatCompletionSettingsState
import ee.carlrobert.codegpt.settings.service.custom.CustomServiceFormTabbedPane
import ee.carlrobert.codegpt.settings.service.custom.form.model.CustomServiceChatCompletionSettingsData
import ee.carlrobert.codegpt.ui.URLTextField
import ee.carlrobert.codegpt.util.coroutines.EdtDispatchers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.awt.BorderLayout
import java.awt.Component
import javax.swing.DefaultComboBoxModel
import javax.swing.DefaultListCellRenderer
import javax.swing.JButton
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.JToggleButton
import javax.swing.event.DocumentEvent

class CustomServiceChatCompletionForm internal constructor(
    state: CustomServiceChatCompletionSettingsData,
    private val scope: CoroutineScope,
    private val getServiceId: () -> String?,
    private val canLoadCatalog: (String) -> Boolean = { true },
    private val isSavedConnection: (String, String, String) -> Boolean = { _, _, _ -> true },
    private val listModels: suspend (String, String) -> List<CatalogModel> = ModelDiscovery::listModels
) {

    private val urlField = URLTextField(state.url, 30)
    private val modelField = JBTextField(state.body["model"]?.toString().orEmpty(), 30)
    private val tabbedPane = CustomServiceFormTabbedPane(state.headers, state.body - "model")
    private val connectionTest = ConnectionTestControl()
    private val checkModel = JButton("Check model skills").apply {
        toolTipText = "Send three synthetic requests through the saved approved route. No tool runs or project data."
    }
    private val modelEvidence = JBLabel()
    private var probe: Job? = null
    private val loadModels = JButton(CodeGPTBundle.get("ui.connection.loadModels"))
    private val catalogStatus = JBLabel()
    private val availableModels = ComboBox<String>().apply {
        isVisible = false
        accessibleContext.accessibleName = CodeGPTBundle.get("ui.connection.availableModels")
        renderer = object : DefaultListCellRenderer() {
            init {
                putClientProperty("html.disable", true)
            }

            override fun getListCellRendererComponent(
                list: JList<*>?, value: Any?, index: Int, isSelected: Boolean, cellHasFocus: Boolean
            ): Component = super.getListCellRendererComponent(
                list, value ?: "Choose a listed model", index, isSelected, cellHasFocus
            )
        }
    }
    private var catalogRequest: Job? = null
    internal var onTargetChanged: () -> Unit = {}
    internal val modelId: String get() = modelField.text.trim()

    init {
        checkModel.addActionListener {
            if (probe != null) cancelProbe() else checkCapabilities()
        }
        connectionTest.button.addActionListener {
            if (!connectionTest.cancel()) testConnection()
        }
        loadModels.addActionListener {
            if (catalogRequest != null) {
                clearCatalog()
                catalogStatus.text = "Model loading canceled."
            } else {
                loadCatalog()
            }
        }
        availableModels.addActionListener {
            val selection = availableModels.selectedItem as? String ?: return@addActionListener
            modelField.text = selection
            availableModels.selectedIndex = -1
        }
        urlField.document.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(event: DocumentEvent) {
                cancelConnectionOperations()
                onTargetChanged()
            }
        })
        modelField.document.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(event: DocumentEvent) {
                connectionTest.clear()
                cancelProbe()
                onTargetChanged()
            }
        })
        tabbedPane.onRequestChanged {
            connectionTest.clear()
            cancelProbe()
        }
    }

    var url: String
        get() = urlField.text
        set(url) {
            urlField.text = url
        }

    var headers: MutableMap<String, String>
        get() = tabbedPane.headers
        set(value) {
            tabbedPane.headers = value
        }

    var body: MutableMap<String, Any>
        get() = tabbedPane.body.apply {
            remove("model")
            modelField.text.trim().takeIf { it.isNotEmpty() }?.let { put("model", it) }
        }
        set(value) {
            modelField.text = value["model"]?.toString().orEmpty()
            tabbedPane.body = (value - "model").toMutableMap()
        }

    val form: JPanel
        get() {
            tabbedPane.isVisible = false
            val advanced = JToggleButton("Advanced request options").apply {
                addActionListener {
                    tabbedPane.isVisible = isSelected
                    parent?.revalidate()
                }
            }
            return FormBuilder.createFormBuilder()
            .addVerticalGap(8)
            .addLabeledComponent(
                CodeGPTBundle.get("settingsConfigurable.service.custom.openai.url.label"),
                JPanel(BorderLayout(8, 0)).apply {
                    add(urlField, BorderLayout.CENTER)
                    add(connectionTest.button, BorderLayout.EAST)
                }
            )
            .addLabeledComponent(CodeGPTBundle.get("ui.connection.modelId"), JPanel(BorderLayout(8, 0)).apply {
                add(modelField, BorderLayout.CENTER)
                add(loadModels, BorderLayout.EAST)
            })
            .addComponentToRightColumn(availableModels)
            .addComponentToRightColumn(catalogStatus)
            .addComponentToRightColumn(connectionTest.status)
            .addComponentToRightColumn(JBLabel("Test Connection checks the saved configuration and model response."))
            .addComponentToRightColumn(JBLabel("Network isolation is unverified. It requires independent traffic monitoring."))
            .addComponentToRightColumn(checkModel)
            .addComponentToRightColumn(modelEvidence)
            .addComponentToRightColumn(advanced)
            .addComponent(tabbedPane)
            .addComponentFillVertically(JPanel(), 0)
            .panel
        }

    fun resetForm(settings: CustomServiceChatCompletionSettingsState) {
        urlField.text = settings.url
        tabbedPane.headers = settings.headers
        body = settings.body
    }

    private fun loadCatalog() {
        val serviceId = getServiceId()
        val endpoint = urlField.text.trim()
        if (serviceId.isNullOrBlank() || endpoint.isEmpty()) {
            catalogStatus.text = "Select a connection and enter its endpoint."
            return
        }
        if (!canLoadCatalog(serviceId)) {
            catalogStatus.text = CodeGPTBundle.get("ui.connection.context.saveCredentials")
            return
        }

        clearCatalog()
        loadModels.text = "Cancel Loading"
        catalogStatus.text = "Loading available models..."
        catalogRequest = scope.launch(EdtDispatchers.Current, start = CoroutineStart.LAZY) {
            try {
                val models = listModels(serviceId, endpoint)
                ensureActive()
                if (getServiceId() != serviceId || urlField.text.trim() != endpoint || !canLoadCatalog(serviceId)) {
                    return@launch
                }
                availableModels.model = DefaultComboBoxModel(models.map(CatalogModel::id).toTypedArray()).apply {
                    selectedItem = null
                }
                availableModels.isVisible = models.isNotEmpty()
                catalogStatus.text = if (models.isEmpty()) "No approved models were listed." else ""
            } catch (_: MissingConnectionApprovalFile) {
                ensureActive()
                catalogStatus.text = CodeGPTBundle.get("ui.connection.diagnostics.approvalMissing")
            } catch (_: ModelCatalogNotApproved) {
                ensureActive()
                catalogStatus.text = "Model listing is not enabled for this connection."
            } catch (failure: ee.carlrobert.codegpt.agent.clients.ModelCatalogHttpError) {
                ensureActive()
                catalogStatus.text = CodeGPTBundle.get("ui.connection.diagnostics.catalog", failure.status)
            } catch (_: Exception) {
                ensureActive()
                catalogStatus.text = "Could not load models. Check approval, the catalog endpoint, and saved credentials."
            } finally {
                if (isActive) {
                    catalogRequest = null
                    loadModels.text = CodeGPTBundle.get("ui.connection.loadModels")
                }
            }
        }
        catalogRequest?.start()
    }

    private fun clearCatalog() {
        catalogRequest?.cancel()
        catalogRequest = null
        availableModels.model = DefaultComboBoxModel()
        availableModels.isVisible = false
        catalogStatus.text = ""
        loadModels.text = CodeGPTBundle.get("ui.connection.loadModels")
    }

    private fun testConnection() {
        val serviceId = getServiceId()
        val endpoint = urlField.text.trim()
        val modelId = modelField.text.trim()
        if (serviceId.isNullOrBlank() || modelId.isEmpty() || endpoint.isEmpty()) {
            connectionTest.status.text = CodeGPTBundle.get("ui.connection.enterAnEndpointAndModelId")
            return
        }
        if (!isSavedConnection(serviceId, endpoint, modelId)) {
            connectionTest.status.text = CodeGPTBundle.get("ui.connection.applyBeforeTesting")
            return
        }
        val settings = CustomServiceChatCompletionSettingsState().apply {
            url = endpoint
            headers.clear()
            headers.putAll(tabbedPane.headers)
            body.clear()
            body.putAll(this@CustomServiceChatCompletionForm.body)
        }

        connectionTest.start { listener ->
            CompletionRequestService.testCustomServiceConnectionAsync(settings, serviceId, modelId, listener)
        }
    }

    private fun cancelProbe() {
        probe?.cancel()
        probe = null
        modelEvidence.text = ""
        checkModel.text = "Check model skills"
    }

    private fun checkCapabilities() {
        val id = getServiceId()
        val endpoint = urlField.text.trim()
        val model = modelId
        if (id.isNullOrBlank() || model.isBlank() || endpoint.isBlank() ||
            !isSavedConnection(id, endpoint, model) || !canLoadCatalog(id)) {
            modelEvidence.text = "Apply the connection first, then use Test Connection."
            return
        }
        checkModel.text = "Cancel model checks"
        modelEvidence.text = "Checking synthetic tool calls and streamed JSON..."
        probe = scope.launch(EdtDispatchers.Current, start = CoroutineStart.LAZY) {
            try {
                val checks = ee.carlrobert.codegpt.agent.clients.ModelCapabilityProbe.run(id, endpoint, model)
                ensureActive()
                if (getServiceId() == id && isSavedConnection(id, endpoint, model) &&
                    modelId == model && urlField.text.trim() == endpoint) {
                    modelEvidence.text = checks.passed.toString() + "/4 | " + checks.label() + " | " + checks.recommendation
                }
            } catch (_: Exception) {
                ensureActive()
                modelEvidence.text = "Checks incomplete. Verify model approval and the saved connection."
            } finally {
                if (isActive) {
                    probe = null
                    checkModel.text = "Check model skills"
                }
            }
        }
        probe?.start()
    }

    fun cancelConnectionOperations() {
        cancelProbe()
        connectionTest.clear()
        clearCatalog()
    }
}
