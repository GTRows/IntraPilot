// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.settings.service.custom.form

import com.intellij.openapi.components.service
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.UIUtil
import com.intellij.util.xmlb.XmlSerializer
import ee.carlrobert.codegpt.agent.clients.CatalogModel
import ee.carlrobert.codegpt.agent.clients.ModelCatalogNotApproved
import ee.carlrobert.codegpt.completions.CancellableRequest
import ee.carlrobert.codegpt.completions.CompletionStreamEventListener
import ee.carlrobert.codegpt.settings.configuration.CodeCompletionSettingsState
import ee.carlrobert.codegpt.settings.models.ModelProviderRegistry
import ee.carlrobert.codegpt.settings.models.ModelSettings
import ee.carlrobert.codegpt.settings.service.FeatureType
import ee.carlrobert.codegpt.settings.service.ServiceType
import ee.carlrobert.codegpt.settings.service.custom.CustomServicesSettings
import ee.carlrobert.codegpt.settings.service.custom.CustomServiceChatCompletionSettingsState
import ee.carlrobert.codegpt.settings.service.custom.CustomServiceCodeCompletionSettingsState
import ee.carlrobert.codegpt.settings.service.custom.CustomServiceSettingsState
import ee.carlrobert.codegpt.settings.service.custom.CustomServicesState
import ee.carlrobert.codegpt.settings.service.custom.DetectedModelContext
import ee.carlrobert.codegpt.settings.service.custom.form.model.mapToData
import ee.carlrobert.codegpt.settings.service.custom.form.model.mapToState
import ee.carlrobert.codegpt.util.coroutines.EdtDispatchers
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.assertj.core.api.Assertions.assertThat
import javax.swing.JButton
import javax.swing.JComboBox
import javax.swing.JLabel
import javax.swing.JPanel

class CustomServiceListFormTest : BasePlatformTestCase() {

    fun testResetDiscardsTheFirstConnectionsDraft() = withConnectionForm { form, name ->
        name.text = "Discarded edit"
        assertThat(form.isModified()).isTrue()

        form.resetForm()
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()

        assertThat(name.text).isEqualTo("Saved connection")
        assertThat(form.isModified()).isFalse()
    }

    fun testFirstConnectionRemainsEditableAfterReset() = withConnectionForm { form, name ->
        form.resetForm()
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
        name.text = "New edit after reset"

        assertThat(form.isModified()).describedAs("New edits after Reset must enable Apply").isTrue()
    }

    fun testRapidConnectionSelectionDoesNotCopyTheFirstDraftAcrossConnections() {
        val settings = CustomServicesSettings()
        settings.state.services.single().name = "First connection"
        settings.state.services.add(CustomServiceSettingsState().apply { name = "Second connection" })
        settings.state.services.add(CustomServiceSettingsState().apply { name = "Third connection" })
        val scope = CoroutineScope(SupervisorJob() + EdtDispatchers.Default)
        try {
            val form = CustomServiceForm(settings, scope)
            val panel = form.getForm()
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            val name = UIUtil.uiTraverser(panel).filter(JBTextField::class.java).single { it.text == "First connection" }
            val connections = checkNotNull(UIUtil.uiTraverser(panel).filter(JBList::class.java).single())
            name.text = "First connection draft"
            connections.selectedIndex = 1
            connections.selectedIndex = 2
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            assertThat(name.text).isEqualTo("Third connection")
            form.applyChanges()
            assertThat(settings.state.services.map { it.name })
                .containsExactly("First connection draft", "Second connection", "Third connection")
        } finally {
            scope.cancel()
        }
    }

    fun testEmptyConnectionReplyShowsAnEmptyResponse() {
        val control = ConnectionTestControl()
        control.start { listener ->
            listener.onComplete(StringBuilder())
            completedRequest()
        }
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
        assertThat(control.status.text).contains("empty model response")
    }

    fun testConnectionProbeSupportsTextCompletionOnTheApprovedAdapter() {
        val model = ee.carlrobert.codegpt.completions.internalConnectionTestModel(
            "synthetic-model", "https://internal.example/v1/chat/completions"
        )
        assertThat(model.supports(ai.koog.prompt.llm.LLMCapability.Completion)).isTrue()
        assertThat(model.supports(ai.koog.prompt.llm.LLMCapability.OpenAIEndpoint.Completions)).isTrue()
    }

    fun testConnectionFailureReportsOnlyKnownHttpStatus() {
        val control = ConnectionTestControl()
        control.start { listener ->
            listener.onError(
                ee.carlrobert.codegpt.completions.CompletionError("Synthetic secret", "503"),
                IllegalStateException("Synthetic credential or URL")
            )
            completedRequest()
        }
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
        assertThat(control.status.text).contains("503").doesNotContain("Synthetic", "credential or URL")
    }

    fun testCanceledConnectionReplyDoesNotReplaceTheCurrentResult() {
        val control = ConnectionTestControl()
        lateinit var oldListener: CompletionStreamEventListener
        var canceled = false
        control.start { listener ->
            oldListener = listener
            CancellableRequest { canceled = true }
        }
        assertThat(control.cancel()).isTrue()
        assertThat(canceled).isTrue()
        control.start { listener ->
            listener.onComplete(StringBuilder("Synthetic reply"))
            completedRequest()
        }
        oldListener.onComplete(StringBuilder())
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
        assertThat(control.status.text).isEqualTo("The model responded.")
    }

    fun testChatAdvancedHeaderChangeClearsConnectionStatus() {
        val scope = CoroutineScope(SupervisorJob() + EdtDispatchers.Default)
        try {
            val form = CustomServiceChatCompletionForm(
                CustomServiceChatCompletionSettingsState().mapToData(), scope, { null }
            )
            val status = showMissingConnectionStatus(form.form)
            form.headers = mutableMapOf("X-Fixture" to "value")
            assertThat(status.text).isEmpty()
        } finally {
            scope.cancel()
        }
    }

    fun testChatModelDiscoveryUsesTheSelectedConnectionAndFillsTheDraft() {
        val scope = CoroutineScope(SupervisorJob() + EdtDispatchers.Default)
        val settings = CustomServiceChatCompletionSettingsState().apply {
            url = "https://model.internal.example/v1/chat/completions"
            body["model"] = "manual-draft"
        }
        val requests = mutableListOf<Pair<String, String>>()
        var serviceId = "first-synthetic"
        var credentialsSaved = false
        var response = CompletableDeferred<List<CatalogModel>>()
        val form = CustomServiceChatCompletionForm(settings.mapToData(), scope, { serviceId }, { credentialsSaved }) { id, endpoint ->
            requests.add(id to endpoint)
            response.await()
        }
        try {
            val panel = form.form
            val buttons = UIUtil.uiTraverser(panel).filter(JButton::class.java)
            val load = buttons.single { it.text == "Load Models" }
            assertThat(buttons.any { it.text == "Test Connection" }).isTrue()
            val choices = UIUtil.uiTraverser(panel).filter(JComboBox::class.java)
                .single { it.accessibleContext.accessibleName == "Available models" }
            assertThat(requests).isEmpty()

            load.doClick(0)
            assertThat(requests).isEmpty()
            credentialsSaved = true
            load.doClick(0)
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            assertThat(requests).containsExactly("first-synthetic" to requireNotNull(settings.url))
            assertThat(load.text).isEqualTo("Cancel Loading")
            response.complete(listOf(CatalogModel("approved-a", null), CatalogModel("approved-b", 12_288)))
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            assertThat(choices.isVisible).isTrue()
            assertThat(form.body["model"]).isEqualTo("manual-draft")
            choices.selectedIndex = 1
            assertThat(form.body["model"]).isEqualTo("approved-b")
            assertThat(form.detectedContext?.tokens).isEqualTo(12_288L)
            assertThat(settings.body["model"]).isEqualTo("manual-draft")

            response = CompletableDeferred()
            load.doClick(0)
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            response.completeExceptionally(IllegalStateException("Synthetic unavailable catalog"))
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            assertThat(form.detectedContext).isNull()

            response = CompletableDeferred()
            load.doClick(0)
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            form.cancelConnectionOperations()
            serviceId = "second-synthetic"
            form.url = "https://other.internal.example/v1/chat/completions"
            response.complete(listOf(CatalogModel("stale-option", 20_000)))
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            assertThat(choices.isVisible).isFalse()
            assertThat(choices.itemCount).isZero()
            assertThat(form.body["model"]).isEqualTo("approved-b")
            assertThat(form.detectedContext).isNull()

            response = CompletableDeferred()
            load.doClick(0)
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            assertThat(requests.last()).isEqualTo("second-synthetic" to form.url)
            load.doClick(0)
            response.complete(listOf(CatalogModel("canceled-option", 10_000)))
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            assertThat(load.text).isEqualTo("Load Models")
            assertThat(choices.itemCount).isZero()

            response = CompletableDeferred()
            load.doClick(0)
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            response.completeExceptionally(ModelCatalogNotApproved())
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            assertThat(load.text).isEqualTo("Load Models")
            assertThat(UIUtil.uiTraverser(panel).filter(JLabel::class.java)
                .any { it.text == "Model listing is not enabled for this connection." }).isTrue()
        } finally {
            form.cancelConnectionOperations()
            scope.cancel()
        }
    }

    fun testContextLimitRoundTripsAndRequiresMatchingEndpointAndModel() {
        val endpoint = "https://model.internal.example/v1/chat/completions"
        val state = CustomServiceSettingsState().apply {
            contextWindowSize = 8_192
            chatCompletionSettings.url = endpoint
            chatCompletionSettings.body["model"] = "approved-a"
        }
        assertThat(state.detectedContextFor("approved-a")).isNull()
        val saved = state.mapToData().copy(detectedContext = DetectedModelContext(endpoint, "approved-a", 12_288))
        val restored = saved.mapToState()
        restored.codeCompletionSettings.body["model"] = "synthetic-editor"
        restored.codeCompletionSettings.body["max_tokens"] = 64
        assertThat(restored.detectedContextFor("approved-a")).isEqualTo(12_288L)
        assertThat(saved.copy(useDetectedContext = false).mapToState().detectedContextFor("approved-a")).isNull()
        assertThat(restored.detectedContextFor("approved-b")).isNull()

        val services = service<CustomServicesSettings>().state.services
        services.add(restored)
        try {
            val registry = ModelProviderRegistry()
            fun agentModel() = registry.modelsForFeature(FeatureType.AGENT)
                .single { it.serviceId == restored.id }.llmModel
            assertThat(agentModel().contextLength).isEqualTo(12_288L)
            assertThat(agentModel().maxOutputTokens).isEqualTo(3_072L)
            val roles = ModelSettings()
            roles.state.setModelSelection(FeatureType.AGENT, restored.id, ServiceType.CUSTOM_OPENAI)
            roles.state.setModelSelection(FeatureType.CODE_COMPLETION, restored.id, ServiceType.CUSTOM_OPENAI)
            assertThat(roles.getAgentModel().contextLength).isEqualTo(12_288L)
            val completionModel = roles.getModelSelectionForFeature(FeatureType.CODE_COMPLETION).llmModel
            assertThat(completionModel.id).isEqualTo("synthetic-editor")
            assertThat(completionModel.contextLength).isEqualTo(8_192L)
            assertThat(completionModel.maxOutputTokens).isEqualTo(64L)
            restored.chatCompletionSettings.body["max_tokens"] = 256
            assertThat(agentModel().maxOutputTokens).isEqualTo(256L)
            restored.chatCompletionSettings.body["max_tokens"] = 16_384
            assertThat(agentModel().maxOutputTokens).isEqualTo(12_287L)
            restored.useDetectedContext = false
            assertThat(agentModel().contextLength).isEqualTo(8_192L)
        } finally {
            services.remove(restored)
        }

        restored.useDetectedContext = true
        restored.chatCompletionSettings.url = "https://other.internal.example/v1/chat/completions"
        assertThat(restored.detectedContextFor("approved-a")).isNull()
        assertThat(restored.contextWindowSize).isEqualTo(8_192L)
    }

    fun testEditorCompletionAndGitDiffRequireOptInAndPreserveSavedChoices() {
        val connection = CustomServiceSettingsState()
        val form = CustomServiceCodeCompletionForm(connection.codeCompletionSettings.mapToData()) { connection.id }
        val editorSettings = CodeCompletionSettingsState()
        assertThat(form.codeCompletionsEnabled).isFalse()
        assertThat(editorSettings.gitDiffEnabled).isFalse()

        connection.codeCompletionSettings.codeCompletionsEnabled = true
        editorSettings.gitDiffEnabled = true
        val restoredConnections = XmlSerializer.deserialize(
            XmlSerializer.serialize(CustomServicesState(connection)), CustomServicesState::class.java
        )
        val restoredEditor = XmlSerializer.deserialize(
            XmlSerializer.serialize(editorSettings), CodeCompletionSettingsState::class.java
        )
        form.resetForm(restoredConnections.services.single().codeCompletionSettings)
        assertThat(form.codeCompletionsEnabled).isTrue()
        assertThat(restoredEditor.gitDiffEnabled).isTrue()
    }

    fun testEditorAdvancedModelChangeClearsConnectionStatus() {
        val form = CustomServiceCodeCompletionForm(CustomServiceCodeCompletionSettingsState().mapToData()) { null }
        val status = showMissingConnectionStatus(form.form)
        form.body = mutableMapOf("model" to "synthetic-model")
        assertThat(status.text).isEmpty()
    }

    private fun showMissingConnectionStatus(panel: JPanel): JLabel {
        val testLabel = ee.carlrobert.codegpt.CodeGPTBundle.get("settingsConfigurable.service.custom.openai.testConnection.label")
        UIUtil.uiTraverser(panel).filter(JButton::class.java).single { it.text == testLabel }.doClick()
        return UIUtil.uiTraverser(panel).filter(JLabel::class.java)
            .single { it.text == "Enter an endpoint and model ID." }
    }

    private fun completedRequest() = CancellableRequest {}

    private fun withConnectionForm(check: (CustomServiceForm, JBTextField) -> Unit) {
        val settings = CustomServicesSettings()
        settings.state.services.single().name = "Saved connection"
        val scope = CoroutineScope(SupervisorJob() + EdtDispatchers.Default)
        try {
            val form = CustomServiceForm(settings, scope)
            val panel = form.getForm()
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            val field = UIUtil.uiTraverser(panel).filter(JBTextField::class.java)
                .single { it.text == "Saved connection" }
            check(form, field)
        } finally {
            scope.cancel()
        }
    }
}
