// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.settings.models

import ai.koog.prompt.llm.LLModel
import com.intellij.openapi.components.Service
import ee.carlrobert.codegpt.settings.service.FeatureType
import ee.carlrobert.codegpt.settings.service.ServiceType
import javax.swing.Icon

data class ModelSelection(
    val provider: ServiceType,
    val llmModel: LLModel,
    val displayName: String,
    val icon: Icon? = null,
    val serviceId: String? = null,
) {
    val modelId: String
        get() = llmModel.id

    val selectionId: String
        get() = serviceId ?: modelId

    val model: String
        get() = selectionId

    val id: String?
        get() = serviceId

    val fullDisplayName: String = "$provider - $displayName"

    fun menuName(feature: FeatureType): String {
        val connection = com.intellij.openapi.components.service<ee.carlrobert.codegpt.settings.service.custom.CustomServicesSettings>()
            .state.services.singleOrNull { it.id == serviceId } ?: return displayName
        val inline = feature == FeatureType.CODE_COMPLETION
        val endpoint = (if (inline) connection.codeCompletionSettings.url else connection.chatCompletionSettings.url)
            ?.trim()?.takeIf { it.isNotBlank() } ?: return displayName
        val checks = ee.carlrobert.codegpt.agent.clients.ModelCapabilityProbe.result(selectionId, endpoint, modelId)
        val contextSource = if (!inline && connection.detectedContextFor(modelId) != null) "detected" else "configured"
        val window = llmModel.contextLength ?: return displayName
        val reserve = llmModel.maxOutputTokens ?: 0L
        val evidence = checks?.label() ?: "Tools and stream unverified"
        return "$displayName   |   $window $contextSource, $reserve reserved for output   |   $evidence"
    }
}

@Service
class ModelCatalog {

    private val providerRegistry = ModelProviderRegistry()

    fun getAllModelsForFeature(featureType: FeatureType): List<ModelSelection> {
        return providerRegistry.modelsForFeature(featureType)
    }

    fun getDefaultModelForFeature(featureType: FeatureType): ModelSelection {
        error("Choose a configured internal model for $featureType")
    }


    fun getProvidersForFeature(featureType: FeatureType): List<ServiceType> {
        return providerRegistry.providersForFeature(featureType)
    }

    fun isFeatureSupportedByProvider(featureType: FeatureType, provider: ServiceType): Boolean {
        return providerRegistry.isFeatureSupported(featureType, provider)
    }

    fun findModel(provider: ServiceType, modelCode: String): ModelSelection? {
        return providerRegistry.findModel(provider, modelCode)
    }

    fun getModelDisplayName(provider: ServiceType, modelCode: String?): String {
        val code = modelCode?.takeIf { it.isNotBlank() }
        return if (code != null) {
            findModel(provider, code)?.displayName ?: code
        } else {
            getAllModels().firstOrNull { it.provider == provider }?.displayName ?: provider.name
        }
    }

    fun getAllModels(): List<ModelSelection> {
        return providerRegistry.allModels()
    }

}
