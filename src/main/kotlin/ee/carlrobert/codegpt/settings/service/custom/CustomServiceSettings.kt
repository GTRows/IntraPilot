// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.settings.service.custom

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.core.type.TypeReference
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import com.intellij.openapi.components.*
import com.intellij.util.xmlb.annotations.OptionTag
import ee.carlrobert.codegpt.codecompletions.InfillPromptTemplate
import ee.carlrobert.codegpt.settings.service.FeatureType
import ee.carlrobert.codegpt.settings.models.ModelSettings
import ee.carlrobert.codegpt.settings.service.ServiceType
import ee.carlrobert.codegpt.settings.service.custom.template.CustomServiceChatCompletionTemplate
import ee.carlrobert.codegpt.settings.service.custom.template.CustomServiceCodeCompletionTemplate
import ee.carlrobert.codegpt.settings.service.custom.template.CustomServiceTemplate
import ee.carlrobert.codegpt.util.BaseConverter
import java.util.UUID
import ee.carlrobert.codegpt.util.MapConverter

private const val DEFAULT_SERVICE_SETTINGS_NAME = "Default"
const val DEFAULT_CUSTOM_OPENAI_CONTEXT_WINDOW_SIZE = 200_000L
const val DEFAULT_CUSTOM_OPENAI_MAX_OUTPUT_TOKENS = 32_768L

data class DetectedModelContext(val endpoint: String, val model: String, val tokens: Long) {
    internal fun matches(endpoint: String?, model: String?): Boolean =
        this.endpoint == endpoint?.trim() && this.model == model?.trim() && tokens in 1L..Int.MAX_VALUE.toLong()
}

internal fun Map<String, Any>.configuredOutputLimits(): List<Long> =
    listOf("max_tokens", "maxTokens", "max_completion_tokens", "max_output_tokens", "maxOutputTokens").mapNotNull { key ->
        get(key)?.let { (it as? Number)?.toLong() ?: it.toString().toLongOrNull() }
    }

@Service
@State(
    name = "CodeGPT_CustomServicesSettings",
    storages = [Storage("CodeGPT_CustomServicesSettings.xml", roamingType = RoamingType.DISABLED)]
)
class CustomServicesSettings :
    SimplePersistentStateComponent<CustomServicesState>(CustomServicesState()) {



    override fun loadState(state: CustomServicesState) {
        ee.carlrobert.codegpt.agent.clients.HttpClientProvider.invalidate()
        super.loadState(state)
        ee.carlrobert.codegpt.agent.clients.HttpClientProvider.invalidate()
    }

    fun customServiceStateForFeatureType(featureType: FeatureType): CustomServiceSettingsState {
        val modelSelection = service<ModelSettings>()
        val featureSelection = modelSelection.getModelSelectionForFeature(featureType)

        if (featureSelection.provider != ServiceType.CUSTOM_OPENAI)
            throw IllegalStateException(
                "Current selected ServiceType (${featureSelection}) is not of type 'CUSTOM_OPENAI'. " +
                        "This function should not be called in this context!"
            )

        return this.state.services.find { it.id == featureSelection.serviceId }
            ?: throw IllegalStateException("Unable to find custom service with id '${featureSelection.serviceId}'.")
    }
}

private class CustomServiceSettingsListConverter : BaseConverter<List<CustomServiceSettingsState>>(
    object : TypeReference<List<CustomServiceSettingsState>>() {}
) {
    private val mapper = ObjectMapper()
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .enable(DeserializationFeature.FAIL_ON_NUMBERS_FOR_ENUMS)

    override fun fromString(value: String): List<CustomServiceSettingsState> {
        val entries = try {
            mapper.readTree(value)
        } catch (_: JsonProcessingException) {
            null
        }
        val services = entries?.takeIf { it.isArray }?.mapNotNull { entry ->
            if (!entry.isObject || entry.path("template").asText() != CustomServiceTemplate.INTERNAL.name) {
                return@mapNotNull null
            }
            try {
                mapper.treeToValue(entry, CustomServiceSettingsState::class.java)
            } catch (_: JsonProcessingException) {
                null
            }
        }.orEmpty()
        return services.ifEmpty { listOf(CustomServiceSettingsState()) }
    }
}

@JsonIgnoreProperties(ignoreUnknown = true)
class CustomServicesState(
    initialState: CustomServiceSettingsState = CustomServiceSettingsState()
) : BaseState() {
    @get:OptionTag(converter = CustomServiceSettingsListConverter::class)
    var services by list<CustomServiceSettingsState>()

    init {
        services.add(initialState)
    }
}

@JsonIgnoreProperties(ignoreUnknown = true)
class CustomServiceSettingsState : BaseState() {
    var id by string(UUID.randomUUID().toString())
    var name by string(DEFAULT_SERVICE_SETTINGS_NAME)
    var template by enum(CustomServiceTemplate.INTERNAL)
    var contextWindowSize by property(DEFAULT_CUSTOM_OPENAI_CONTEXT_WINDOW_SIZE)
    var imageInput by property(false)
    var useDetectedContext by property(true)
    var detectedContextTokens by property(0L)
    var detectedContextModel by string()
    var detectedContextEndpoint by string()
    var chatCompletionSettings by property(CustomServiceChatCompletionSettingsState())
    var codeCompletionSettings by property(CustomServiceCodeCompletionSettingsState())

    @Deprecated("", ReplaceWith("this.chatCompletionSettings.url"))
    var url by string()

    @Deprecated("", ReplaceWith("this.chatCompletionSettings.headers"))
    var headers by map<String, String>()

    @get:OptionTag(converter = MapConverter::class)
    @Deprecated("", ReplaceWith("this.chatCompletionSettings.body"))
    var body by map<String, Any>()

    internal fun detectedContext(): DetectedModelContext? {
        val endpoint = detectedContextEndpoint ?: return null
        val model = detectedContextModel ?: return null
        return DetectedModelContext(endpoint, model, detectedContextTokens).takeIf {
            it.matches(chatCompletionSettings.url, chatCompletionSettings.body["model"] as? String)
        }
    }

    internal fun detectedContextFor(model: String): Long? =
        detectedContext()?.takeIf { useDetectedContext && it.model == model.trim() }?.tokens
}

@JsonIgnoreProperties(ignoreUnknown = true)
class CustomServiceChatCompletionSettingsState : BaseState() {
    var url by string(CustomServiceChatCompletionTemplate.INTERNAL.url)
    var headers by map<String, String>()

    @get:OptionTag(converter = MapConverter::class)
    var body by map<String, Any>()

    init {
        headers.putAll(CustomServiceChatCompletionTemplate.INTERNAL.headers)
        body.putAll(CustomServiceChatCompletionTemplate.INTERNAL.body)
    }
}

@JsonIgnoreProperties(ignoreUnknown = true)
class CustomServiceCodeCompletionSettingsState : BaseState() {
    var codeCompletionsEnabled by property(false)
    var parseResponseAsChatCompletions by property(false)
    var infillTemplate by enum(InfillPromptTemplate.OPENAI)
    var url by string(CustomServiceCodeCompletionTemplate.INTERNAL.url)
    var headers by map<String, String>()

    @get:OptionTag(converter = MapConverter::class)
    var body by map<String, Any>()

    init {
        headers.putAll(CustomServiceCodeCompletionTemplate.INTERNAL.headers)
        body.putAll(CustomServiceCodeCompletionTemplate.INTERNAL.body)
    }
}
