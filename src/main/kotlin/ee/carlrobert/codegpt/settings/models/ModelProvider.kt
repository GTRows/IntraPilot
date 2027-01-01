// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.settings.models

import ai.koog.prompt.llm.LLMCapability
import ai.koog.prompt.llm.LLMProvider
import ai.koog.prompt.llm.LLModel
import com.intellij.openapi.components.service
import ee.carlrobert.codegpt.agent.clients.CustomOpenAILLMClient
import ee.carlrobert.codegpt.settings.service.FeatureType
import ee.carlrobert.codegpt.settings.service.ServiceType
import ee.carlrobert.codegpt.settings.service.custom.DEFAULT_CUSTOM_OPENAI_MAX_OUTPUT_TOKENS
import ee.carlrobert.codegpt.settings.service.custom.CustomServiceSettingsState
import ee.carlrobert.codegpt.settings.service.custom.CustomServicesSettings
import ee.carlrobert.codegpt.settings.service.custom.configuredOutputLimits
import java.net.URI

interface ModelProvider {
    val serviceType: ServiceType
    val supportedFeatures: Set<FeatureType>
    fun modelsForFeature(featureType: FeatureType): List<ModelSelection>
}

class ModelProviderRegistry(
    private val providers: List<ModelProvider> = defaultModelProviders()
) {

    fun allProviders(): List<ModelProvider> = providers

    fun provider(serviceType: ServiceType): ModelProvider? =
        providers.firstOrNull { it.serviceType == serviceType }

    fun requireProvider(serviceType: ServiceType): ModelProvider {
        return provider(serviceType)
            ?: throw IllegalArgumentException("No ModelProvider for $serviceType")
    }

    fun providersForFeature(featureType: FeatureType): List<ServiceType> {
        return providers.filter { featureType in it.supportedFeatures }.map { it.serviceType }
    }

    fun isFeatureSupported(featureType: FeatureType, serviceType: ServiceType): Boolean {
        return featureType in requireProvider(serviceType).supportedFeatures
    }

    fun modelsForFeature(featureType: FeatureType): List<ModelSelection> {
        return providers
            .asSequence()
            .filter { featureType in it.supportedFeatures }
            .flatMap { it.modelsForFeature(featureType).asSequence() }
            .distinctBy { "${it.provider}:${it.selectionId}" }
            .toList()
    }

    fun allModels(): List<ModelSelection> {
        return providers
            .asSequence()
            .flatMap { provider ->
                FeatureType.entries.asSequence()
                    .filter { it in provider.supportedFeatures }
                    .flatMap { provider.modelsForFeature(it).asSequence() }
            }
            .distinctBy { "${it.provider}:${it.selectionId}" }
            .toList()
    }

    fun findModel(serviceType: ServiceType, modelCode: String): ModelSelection? {
        return allModels().findConfiguredModel(serviceType, modelCode)
    }
}

internal fun List<ModelSelection>.findConfiguredModel(serviceType: ServiceType, modelCode: String): ModelSelection? {
    val candidates = filter { it.provider == serviceType }
    val exactSelections = candidates.filter { it.selectionId == modelCode }
    return if (exactSelections.isNotEmpty()) exactSelections.singleOrNull()
    else candidates.singleOrNull { it.modelId == modelCode }
}

private fun defaultModelProviders(): List<ModelProvider> = listOf(CustomOpenAIModelProvider())

private fun virtualModel(provider:LLMProvider,modelId:String,capabilities:List<LLMCapability>,contextLength:Long,maxOutputTokens:Long?):LLModel =
    LLModel(id=modelId,provider=provider,capabilities=capabilities,contextLength=contextLength,maxOutputTokens=maxOutputTokens)

private fun formatCustomModelDisplayName(serviceName:String,modelName:String):String =
    "${serviceName.trim().ifBlank { "Internal AI" }} (${modelName.trim()})"

private class CustomOpenAIModelProvider : ModelProvider {
    override val serviceType: ServiceType = ServiceType.CUSTOM_OPENAI
    override val supportedFeatures: Set<FeatureType> = setOf(
        FeatureType.AGENT,
        FeatureType.CHAT,
        FeatureType.CODE_COMPLETION,
        FeatureType.AUTO_APPLY,
        FeatureType.COMMIT_MESSAGE,
        FeatureType.INLINE_EDIT,
        FeatureType.LOOKUP,
    )

    private fun isResponsesApiUrl(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        return try {
            val path = URI(url.trim()).path?.trimEnd('/') ?: return false
            path.endsWith("/responses")
        } catch (_: Exception) {
            false
        }
    }

    private fun buildModels(
        useChatContext: Boolean = true,
        modelExtractor: (CustomServiceSettingsState) -> String?
    ): List<ModelSelection> {
        return runCatching {
            service<CustomServicesSettings>().state.services.mapNotNull { svc ->
                val serviceId = svc.id ?: return@mapNotNull null
                val serviceName = svc.name ?: ""
                val modelName =
                    modelExtractor(svc)?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val displayName = formatCustomModelDisplayName(serviceName, modelName)
                val detectedContext = if (useChatContext) svc.detectedContextFor(modelName) else null
                val contextLength = detectedContext ?: svc.contextWindowSize.coerceAtLeast(1L)
                val requestBody = if (useChatContext) svc.chatCompletionSettings.body else svc.codeCompletionSettings.body
                val configuredOutput = requestBody.configuredOutputLimits().filter { it > 0 }.maxOrNull()
                val defaultOutput = (contextLength / 4).coerceIn(1L, DEFAULT_CUSTOM_OPENAI_MAX_OUTPUT_TOKENS)
                val outputReserve = (configuredOutput ?: defaultOutput).coerceAtMost((contextLength - 1L).coerceAtLeast(1L))
                val additionalOpenAICapability =
                    if (isResponsesApiUrl(svc.chatCompletionSettings.url)) {
                        LLMCapability.OpenAIEndpoint.Responses
                    } else {
                        LLMCapability.OpenAIEndpoint.Completions
                    }

                ModelSelection(
                    provider = serviceType,
                    llmModel = virtualModel(
                        CustomOpenAILLMClient.CustomOpenAI,
                        modelName,
                        listOf(
                            LLMCapability.Temperature,
                            LLMCapability.Schema.JSON.Basic,
                            LLMCapability.Schema.JSON.Standard,
                            LLMCapability.Speculation,
                            LLMCapability.Tools,
                            LLMCapability.ToolChoice,
                            LLMCapability.Document,
                            LLMCapability.Completion,
                            LLMCapability.MultipleChoices,
                        ) + additionalOpenAICapability + if (useChatContext && svc.imageInput) listOf(LLMCapability.Vision.Image) else emptyList(),
                        contextLength = contextLength,
                        maxOutputTokens = outputReserve
                    ),
                    displayName = displayName,
                    serviceId = serviceId,
                )
            }
        }.getOrDefault(emptyList())
    }

    override fun modelsForFeature(featureType: FeatureType): List<ModelSelection> {
        return when (featureType) {
            FeatureType.CODE_COMPLETION -> buildModels(useChatContext = false) { svc ->
                svc.codeCompletionSettings.body["model"] as? String
            }

            else -> buildModels { svc ->
                svc.chatCompletionSettings.body["model"] as? String
            }
        }
    }
}
