// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.settings.models

import ai.koog.prompt.llm.LLModel
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.*
import ee.carlrobert.codegpt.agent.clients.ConnectionPolicy
import ee.carlrobert.codegpt.settings.service.FeatureType
import ee.carlrobert.codegpt.settings.service.ModelChangeNotifier
import ee.carlrobert.codegpt.settings.service.ServiceType
import ee.carlrobert.codegpt.settings.service.custom.CustomServicesSettings

@Service
@State(
    name = "CodeGPT_ModelSettings",
    storages = [Storage("CodeGPT_ModelSettings.xml")]
)
class ModelSettings : SimplePersistentStateComponent<ModelSettingsState>(ModelSettingsState()) {

    private data class PublisherMethod(
        val publisher: (ModelChangeNotifier, String, ServiceType) -> Unit
    )

    private val publisherMethods = mapOf(
        FeatureType.AGENT to PublisherMethod { publisher, model, serviceType ->
            publisher.agentModelChanged(model, serviceType)
        },
        FeatureType.CHAT to PublisherMethod { publisher, model, serviceType ->
            publisher.chatModelChanged(model, serviceType)
        },
        FeatureType.CODE_COMPLETION to PublisherMethod { publisher, model, serviceType ->
            publisher.codeModelChanged(model, serviceType)
        },
        FeatureType.AUTO_APPLY to PublisherMethod { publisher, model, serviceType ->
            publisher.autoApplyModelChanged(model, serviceType)
        },
        FeatureType.COMMIT_MESSAGE to PublisherMethod { publisher, model, serviceType ->
            publisher.commitMessageModelChanged(model, serviceType)
        },
        FeatureType.INLINE_EDIT to PublisherMethod { publisher, model, serviceType ->
            publisher.inlineEditModelChanged(model, serviceType)
        },
        FeatureType.NEXT_EDIT to PublisherMethod { publisher, model, serviceType ->
            publisher.nextEditModelChanged(model, serviceType)
        },
        FeatureType.LOOKUP to PublisherMethod { publisher, model, serviceType ->
            publisher.nameLookupModelChanged(model, serviceType)
        }
    )

    private fun getModelDetailsState(featureType: FeatureType): ModelDetailsState? {
        return state.getModelSelection(featureType)
    }

    private fun getPublisherMethod(featureType: FeatureType): PublisherMethod {
        return publisherMethods[featureType] ?: error("No publisher method for $featureType")
    }

    fun getAvailableModels(featureType: FeatureType): List<ModelSelection> {
        return service<ModelCatalog>().getAllModelsForFeature(featureType)
    }

    fun getAvailableProviders(featureType: FeatureType): List<ServiceType> {
        return service<ModelCatalog>().getProvidersForFeature(featureType)
    }

    fun isFeatureSupportedByProvider(featureType: FeatureType, provider: ServiceType): Boolean {
        return service<ModelCatalog>().isFeatureSupportedByProvider(featureType, provider)
    }

    fun findModel(provider: ServiceType, modelCode: String): ModelSelection? {
        return service<ModelCatalog>().findModel(provider, modelCode)
    }

    fun getDefaultModelSelection(featureType: FeatureType): ModelSelection {
        return service<ModelCatalog>().getDefaultModelForFeature(featureType)
    }

    fun getModelDisplayName(provider: ServiceType, modelCode: String?): String {
        return service<ModelCatalog>().getModelDisplayName(provider, modelCode)
    }

    override fun loadState(state: ModelSettingsState) {
        val oldState = this.state
        ee.carlrobert.codegpt.agent.clients.HttpClientProvider.invalidate()
        super.loadState(state)
        ee.carlrobert.codegpt.agent.clients.HttpClientProvider.invalidate()

        notifyIfChanged(oldState, this.state)
    }

    fun setModel(featureType: FeatureType, model: String?, serviceType: ServiceType) {
        setModelWithProvider(featureType, model, serviceType)
    }

    fun setModelWithProvider(
        featureType: FeatureType,
        model: String?,
        serviceType: ServiceType
    ) {
        ee.carlrobert.codegpt.agent.clients.HttpClientProvider.invalidate()
        state.setModelSelection(featureType, model, serviceType)
        ee.carlrobert.codegpt.agent.clients.HttpClientProvider.invalidate()
        notifyModelChange(featureType, model, serviceType)
    }

    fun getModelSelection(featureType: FeatureType): ModelSelection? {
        val details = getModelDetailsState(featureType)
        return details?.model?.let { model ->
            details.provider?.let { provider ->
                getAvailableModels(featureType).findConfiguredModel(provider, model)
            }
        }
    }

    fun getApprovedTabModels(featureType: FeatureType): List<ModelSelection> =
        getAvailableModels(featureType).filter(::hasApprovedChatRoute)

    fun getTabModelSelection(featureType: FeatureType, selectionId: String?): ModelSelection? =
        SessionModelChoice(selectionId).resolve(
            { getModelSelection(featureType) },
            { id -> getAvailableModels(featureType).singleOrNull { it.selectionId == id && hasApprovedChatRoute(it) } }
        )

    private fun hasApprovedChatRoute(selection: ModelSelection): Boolean = runCatching {
        val id = requireNotNull(selection.serviceId)
        val connection = service<CustomServicesSettings>().state.services.single { it.id == id }
        selection.modelId in ConnectionPolicy.approve(id, requireNotNull(connection.chatCompletionSettings.url)).models
    }.getOrDefault(false)

    fun getStoredModelForFeature(featureType: FeatureType): String? {
        return getModelDetailsState(featureType)?.model
    }

    fun getStoredProviderForFeature(featureType: FeatureType): ServiceType? {
        return getModelDetailsState(featureType)?.provider
    }

    fun getAgentModel(): LLModel {
        return getModelSelectionForFeature(FeatureType.AGENT).llmModel
    }

    fun getModelSelectionForFeature(featureType: FeatureType): ModelSelection {
        return getModelSelection(featureType) ?: error("Choose a configured internal model for $featureType")
    }


    fun getServiceForFeature(featureType: FeatureType): ServiceType {
        return ServiceType.CUSTOM_OPENAI
    }

    fun getModelForFeature(featureType: FeatureType): String {
        return getModelSelectionForFeature(featureType).model
    }

    fun syncWithAvailableCustomOpenAIModels(preferredServiceId: String? = null) {
        FeatureType.entries.forEach { featureType ->
            val stored = getStoredModelForFeature(featureType) ?: return@forEach
            if (getAvailableModels(featureType).findConfiguredModel(ServiceType.CUSTOM_OPENAI, stored) == null) {
                setModelWithProvider(featureType, null, ServiceType.CUSTOM_OPENAI)
            }
        }
    }


    private fun notifyModelChange(
        featureType: FeatureType,
        model: String?,
        serviceType: ServiceType
    ) {
        val publisher = ApplicationManager.getApplication().messageBus
            .syncPublisher(ModelChangeNotifier.getTopic())

        val safeModel = model ?: ""
        publisher.modelChanged(featureType, safeModel, serviceType)

        getPublisherMethod(featureType).publisher(publisher, safeModel, serviceType)
    }

    private fun notifyIfChanged(oldState: ModelSettingsState, newState: ModelSettingsState) {
        FeatureType.entries.forEach { featureType ->
            val oldModel = getModelFromState(oldState, featureType)
            val newModel = getModelFromState(newState, featureType)

            if (oldModel != newModel) {
                val service = getStoredProviderForFeature(featureType) ?: return
                notifyModelChange(featureType, newModel, service)
            }
        }
    }

    private fun getModelFromState(state: ModelSettingsState, featureType: FeatureType): String? {
        return state.getModelSelection(featureType)?.model
    }


    companion object {

        @JvmStatic
        fun getInstance(): ModelSettings = service()
    }
}
