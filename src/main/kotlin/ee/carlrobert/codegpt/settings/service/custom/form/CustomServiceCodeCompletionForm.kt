// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.settings.service.custom.form

import com.intellij.icons.AllIcons.General
import com.intellij.ide.HelpTooltip
import com.intellij.openapi.components.service
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.panel.ComponentPanelBuilder
import com.intellij.ui.EnumComboBoxModel
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.FormBuilder
import ee.carlrobert.codegpt.CodeGPTBundle
import ee.carlrobert.codegpt.codecompletions.CodeCompletionService
import ee.carlrobert.codegpt.codecompletions.InfillPromptTemplate
import ee.carlrobert.codegpt.codecompletions.InfillRequest
import ee.carlrobert.codegpt.settings.Placeholder
import ee.carlrobert.codegpt.settings.service.custom.CustomServiceCodeCompletionSettingsState
import ee.carlrobert.codegpt.settings.service.custom.CustomServiceFormTabbedPane
import ee.carlrobert.codegpt.settings.service.custom.form.model.CustomServiceCodeCompletionSettingsData
import ee.carlrobert.codegpt.ui.URLTextField
import org.apache.commons.text.StringEscapeUtils
import java.awt.BorderLayout
import java.awt.FlowLayout
import javax.swing.Box
import javax.swing.JPanel
import javax.swing.event.DocumentEvent

class CustomServiceCodeCompletionForm(
    state: CustomServiceCodeCompletionSettingsData,
    val getServiceId: () -> String?
) {

    private val featureEnabledCheckBox = JBCheckBox(
        CodeGPTBundle.get("codeCompletionsForm.enableFeatureText"),
        state.codeCompletionsEnabled
    )
    private val parseResponseAsChatCompletionsCheckBox = JBCheckBox(
        CodeGPTBundle.get("codeCompletionsForm.parseResponseAsChatCompletions"),
        state.parseResponseAsChatCompletions
    )
    private val promptTemplateComboBox =
        ComboBox(EnumComboBoxModel(InfillPromptTemplate::class.java)).apply {
            selectedItem = state.infillTemplate
            setSelectedItem(InfillPromptTemplate.CODE_LLAMA)
            addItemListener {
                updatePromptTemplateHelpTooltip(it.item as InfillPromptTemplate)
            }
        }
    private val promptTemplateHelpText = JBLabel(General.ContextHelp)
    private val urlField = URLTextField(state.url, 30)
    private val tabbedPane = CustomServiceFormTabbedPane(state.headers, state.body)
    private val connectionTest = ConnectionTestControl()

    init {
        connectionTest.button.addActionListener { if (!connectionTest.cancel()) testConnection() }
        urlField.document.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(event: DocumentEvent) = cancelConnectionTest()
        })
        tabbedPane.onRequestChanged(::cancelConnectionTest)
        parseResponseAsChatCompletionsCheckBox.addItemListener { cancelConnectionTest() }
        promptTemplateComboBox.addItemListener { cancelConnectionTest() }
        updatePromptTemplateHelpTooltip(state.infillTemplate)
    }

    var codeCompletionsEnabled: Boolean
        get() = featureEnabledCheckBox.isSelected
        set(enabled) {
            featureEnabledCheckBox.isSelected = enabled
        }

    var parseResponseAsChatCompletions: Boolean
        get() = parseResponseAsChatCompletionsCheckBox.isSelected
        set(enabled) {
            parseResponseAsChatCompletionsCheckBox.isSelected = enabled
        }

    var infillTemplate: InfillPromptTemplate
        get() = promptTemplateComboBox.item
        set(template) {
            promptTemplateComboBox.selectedItem = template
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
        get() = tabbedPane.body
        set(value) {
            tabbedPane.body = value
        }

    val form: JPanel
        get() = FormBuilder.createFormBuilder()
            .addVerticalGap(8)
            .addComponent(featureEnabledCheckBox)
            .addVerticalGap(4)
            .addComponent(parseResponseAsChatCompletionsCheckBox)
            .addVerticalGap(4)
            .addLabeledComponent(
                "FIM template:",
                JPanel(FlowLayout(FlowLayout.LEADING, 0, 0)).apply {
                    add(promptTemplateComboBox)
                    add(Box.createHorizontalStrut(4))
                    add(promptTemplateHelpText)
                })
            .addLabeledComponent(
                CodeGPTBundle.get("settingsConfigurable.service.custom.openai.url.label"),
                JPanel(BorderLayout(8, 0)).apply {
                    add(urlField, BorderLayout.CENTER)
                    add(connectionTest.button, BorderLayout.EAST)
                }
            )
            .addComponentToRightColumn(connectionTest.status)
            .addComponent(tabbedPane)
            .addComponent(
                ComponentPanelBuilder.createCommentComponent(
                    getHtmlDescription(),
                    true,
                    100
                )
            )
            .addComponentFillVertically(JPanel(), 0)
            .panel

    private fun getHtmlDescription(): String {
        val placeholderDescriptions = listOf(
            Placeholder.FIM_PROMPT,
            Placeholder.PREFIX,
            Placeholder.SUFFIX
        ).joinToString("\n") {
            "<li><strong>\$${it.name}</strong>: ${it.description}</li>"
        }

        return buildString {
            append("<html>\n")
            append("<body>\n")
            append("<p>Use the following placeholders to insert dynamic values:</p>\n")
            append("<ul>$placeholderDescriptions</ul>\n")
            append("</body>\n")
            append("</html>")
        }
    }

    fun resetForm(settings: CustomServiceCodeCompletionSettingsState) {
        featureEnabledCheckBox.isSelected = settings.codeCompletionsEnabled
        parseResponseAsChatCompletionsCheckBox.isSelected = settings.parseResponseAsChatCompletions
        promptTemplateComboBox.selectedItem = settings.infillTemplate
        urlField.text = settings.url
        tabbedPane.headers = settings.headers
        tabbedPane.body = settings.body
        updatePromptTemplateHelpTooltip(settings.infillTemplate)
    }

    private fun testConnection() {
        val serviceId = getServiceId()
        if (serviceId.isNullOrBlank() || urlField.text.isBlank() || tabbedPane.body["model"]?.toString().isNullOrBlank()) {
            connectionTest.status.text = CodeGPTBundle.get("ui.connection.enterAnEndpointAndModelId")
            return
        }
        val settings = CustomServiceCodeCompletionSettingsState().apply {
            codeCompletionsEnabled = true
            parseResponseAsChatCompletions = this@CustomServiceCodeCompletionForm.parseResponseAsChatCompletions
            infillTemplate = this@CustomServiceCodeCompletionForm.infillTemplate
            url = urlField.text.trim()
            headers.clear()
            headers.putAll(tabbedPane.headers)
            body.clear()
            body.putAll(tabbedPane.body)
        }

        connectionTest.start { listener ->
            service<CodeCompletionService>().testCustomOpenAIConnectionAsync(settings, serviceId, listener)
        }
    }

    fun cancelConnectionTest() = connectionTest.clear()

    private fun updatePromptTemplateHelpTooltip(template: InfillPromptTemplate) {
        promptTemplateHelpText.setToolTipText(null)

        val description = StringEscapeUtils.escapeHtml4(
            template.buildPrompt(
                InfillRequest.Builder("PREFIX", "SUFFIX", 0).build(),
            )
        )
        HelpTooltip()
            .setTitle(template.toString())
            .setDescription("<html><p>$description</p></html>")
            .installOn(promptTemplateHelpText)
    }
}
