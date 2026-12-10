// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.settings.models

import ai.koog.prompt.executor.clients.LLMClient
import com.intellij.openapi.components.service
import ee.carlrobert.codegpt.agent.clients.CustomOpenAILLMClient
import ee.carlrobert.codegpt.settings.service.FeatureType
import ee.carlrobert.codegpt.settings.service.ServiceType
import ee.carlrobert.codegpt.settings.service.custom.CustomServicesSettings

object LLMClientFactory {
    fun supportedServiceTypes(): Set<ServiceType> = setOf(ServiceType.CUSTOM_OPENAI)

    fun createClient(
        serviceType: ServiceType,
        featureType: FeatureType,
        selection: ModelSelection? = null
    ): LLMClient {
        val version = ee.carlrobert.codegpt.agent.clients.HttpClientProvider.configurationVersion()
        require(serviceType == ServiceType.CUSTOM_OPENAI)
        val settings = service<CustomServicesSettings>()
        val state = if (selection == null) {
            settings.customServiceStateForFeatureType(featureType)
        } else {
            require(selection.provider == serviceType)
            val selectedId = requireNotNull(selection.serviceId) { "No internal AI connection is selected" }
            settings.state.services.singleOrNull { it.id == selectedId }
                ?: error("The selected internal AI connection is unavailable")
        }
        val serviceId = state.id ?: error("No internal AI connection is selected")
        val usageModelId = (selection ?: service<ModelSettings>().getModelSelection(featureType))
            ?.takeIf { it.serviceId == serviceId }?.modelId
        return if (featureType == FeatureType.CODE_COMPLETION) {
            CustomOpenAILLMClient.fromCodeCompletionSettingsState(
                serviceId, state.codeCompletionSettings, configurationVersion = version, usageModelId = usageModelId
            )
        } else {
            CustomOpenAILLMClient.fromSettingsState(
                serviceId, state.chatCompletionSettings, configurationVersion = version,
                usageModelId = usageModelId, usageFeature = featureType
            )
        }
    }
}
