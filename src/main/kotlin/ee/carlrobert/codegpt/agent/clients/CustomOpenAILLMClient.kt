// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.agent.clients

import ai.koog.agents.core.tools.ToolDescriptor
import ai.koog.http.client.KoogHttpClientException
import ai.koog.prompt.dsl.Prompt
import ai.koog.prompt.executor.clients.ConnectionTimeoutConfig
import ai.koog.prompt.executor.clients.LLMClient
import ai.koog.prompt.executor.clients.openai.OpenAIClientSettings
import ai.koog.prompt.executor.clients.openai.base.AbstractOpenAILLMClient
import ai.koog.prompt.executor.clients.openai.base.OpenAICompatibleToolDescriptorSchemaGenerator
import ai.koog.prompt.executor.clients.openai.models.OpenAIChatCompletionStreamResponse
import ai.koog.prompt.streaming.buildStreamFrameFlow
import io.github.oshai.kotlinlogging.KLogger
import ai.koog.prompt.executor.clients.openai.OpenAIResponsesParams
import ai.koog.prompt.executor.clients.openai.base.models.*
import ai.koog.prompt.executor.clients.openai.models.OpenAIChatCompletionResponse
import ai.koog.prompt.llm.LLMCapability
import ai.koog.prompt.llm.LLMProvider
import ai.koog.prompt.llm.LLModel
import ai.koog.prompt.message.LLMChoice
import ai.koog.prompt.message.Message
import ai.koog.prompt.message.ResponseMetaInfo
import ai.koog.prompt.params.LLMParams
import ai.koog.prompt.streaming.StreamFrame
import com.fasterxml.jackson.core.type.TypeReference
import com.fasterxml.jackson.databind.ObjectMapper
import ee.carlrobert.codegpt.EncodingManager
import ee.carlrobert.codegpt.agent.agentJson
import ee.carlrobert.codegpt.codecompletions.InfillPromptTemplate
import ee.carlrobert.codegpt.codecompletions.InfillRequest
import ee.carlrobert.codegpt.settings.Placeholder
import ee.carlrobert.codegpt.settings.service.custom.CustomServiceChatCompletionSettingsState
import ee.carlrobert.codegpt.settings.service.custom.CustomServiceCodeCompletionSettingsState
import ee.carlrobert.codegpt.settings.service.custom.CustomServicePlaceholders
import ee.carlrobert.codegpt.settings.service.FeatureType
import ee.carlrobert.codegpt.settings.usage.UsageHistory
import ee.carlrobert.codegpt.util.JsonMapper
import io.ktor.client.*
import io.ktor.client.plugins.*
import io.ktor.client.plugins.api.*
import io.ktor.client.request.*
import io.ktor.http.*
import io.ktor.http.content.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.descriptors.elementNames
import kotlinx.serialization.json.*
import org.apache.commons.text.StringEscapeUtils
import java.lang.reflect.Proxy
import java.net.URI
import kotlin.time.Clock

/**
 * Implementation of [LLMClient] for OpenAI-compatible custom providers.
 *
 * Chat-completions requests keep the custom body/placeholder behavior.
 * Only approved internal chat-completions endpoints are supported.
 */
class CustomOpenAILLMClient private constructor(
    settings: OpenAIClientSettings,
    private val chatState: CustomServiceChatCompletionSettingsState? = null,
    private val codeCompletionState: CustomServiceCodeCompletionSettingsState? = null,
    private val baseClient: HttpClient,
    private val usageModelId: String? = null,
    private val usageFeature: FeatureType? = null,
    clock: Clock = Clock.System
) : AbstractOpenAILLMClient<OpenAIChatCompletionResponse, OpenAIChatCompletionStreamResponse>(
    apiKey = "",
    settings = settings,
    baseClient = baseClient,
    clock = clock,
    logger = silentModelLogger,
    toolsConverter = AgentToolSchemaGenerator(),
), CodeCompletionCapable {

    private val responseTimeout = settings.timeoutConfig.socketTimeoutMillis

    data object CustomOpenAI : LLMProvider("custom-openai", "Custom OpenAI")

    private var onThinkingDelta: ((String) -> Unit)? = null

    internal fun observeThinking(observer: (String) -> Unit) {
        onThinkingDelta = observer
    }

    companion object {
        fun fromSettingsState(
            serviceId: String,
            state: CustomServiceChatCompletionSettingsState,
            timeoutConfig: ConnectionTimeoutConfig = HttpClientProvider.modelTimeouts(state.shouldStream()),
            configurationVersion: Long = HttpClientProvider.configurationVersion(),
            usageModelId: String? = null,
            usageFeature: FeatureType? = null,
        ): CustomOpenAILLMClient {
            val settings = createClientSettings(
                url = state.url ?: throw IllegalStateException("Url not set"),
                timeoutConfig = timeoutConfig
            )
            val clientWithCustomHeaders = HttpClientProvider.createHttpClient(serviceId, requireNotNull(state.url), configurationVersion, state.shouldStream()).config {
                install(FlattenCustomOpenAIAdditionalPropertiesPlugin)

            }
            return CustomOpenAILLMClient(
                settings = settings,
                chatState = state,
                baseClient = clientWithCustomHeaders,
                usageModelId = usageModelId,
                usageFeature = usageFeature
            )
        }

        fun fromCodeCompletionSettingsState(
            serviceId: String,
            state: CustomServiceCodeCompletionSettingsState,
            timeoutConfig: ConnectionTimeoutConfig = ConnectionTimeoutConfig(),
            configurationVersion: Long = HttpClientProvider.configurationVersion(),
            usageModelId: String? = null,
        ): CustomOpenAILLMClient {
            return CustomOpenAILLMClient(
                settings = createClientSettings(
                    url = state.url ?: throw IllegalStateException("Url not set"),
                    timeoutConfig = timeoutConfig
                ),
                codeCompletionState = state,
                baseClient = HttpClientProvider.createHttpClient(serviceId, requireNotNull(state.url), configurationVersion),
                usageModelId = usageModelId,
                usageFeature = FeatureType.CODE_COMPLETION
            )
        }

        private fun createClientSettings(
            url: String,
            timeoutConfig: ConnectionTimeoutConfig
        ): OpenAIClientSettings {
            require(!url.trimEnd('/').endsWith("/responses")) { "Use an approved internal chat-completions endpoint" }
            val uri = ConnectionPolicy.parseUri(url)
            val authority = uri.authority ?: uri.host
            val path = buildString {
                append(uri.path)
                uri.query?.takeIf { it.isNotBlank() }?.let { append("?").append(it) }
            }
            return OpenAIClientSettings(
                baseUrl = "${uri.scheme}://${authority}",
                chatCompletionsPath = path,
                responsesAPIPath = path,
                timeoutConfig = timeoutConfig
            )
        }
    }

    override fun llmProvider(): LLMProvider = CustomOpenAI

    override suspend fun moderate(prompt: Prompt, model: LLModel): ai.koog.prompt.dsl.ModerationResult =
        throw UnsupportedOperationException("Only approved internal chat completions are supported")

    override suspend fun models(): List<LLModel> =
        throw UnsupportedOperationException("Model IDs must be explicitly configured and approved")

    private fun LLModel.hasResponsesEndpointCapability(): Boolean =
        this.capabilities?.any { it == LLMCapability.OpenAIEndpoint.Responses } == true

    private fun requireChatState(): CustomServiceChatCompletionSettingsState {
        return requireNotNull(chatState) {
            "Custom OpenAI chat request requested on a code-completion-only client"
        }
    }

    private fun requireCodeCompletionState(): CustomServiceCodeCompletionSettingsState {
        return requireNotNull(codeCompletionState) {
            "Custom OpenAI code completion requested on a chat-only client"
        }
    }

    override suspend fun execute(
        prompt: Prompt,
        model: LLModel,
        tools: List<ToolDescriptor>
    ): List<Message.Response> {
        val state = requireChatState()
        val finalPrompt = prompt.prepareForModel(model, state)
        return try {
            val responses = kotlinx.coroutines.withTimeoutOrNull(responseTimeout) {
                super.execute(finalPrompt, model, tools)
            } ?: throw java.net.SocketTimeoutException("Internal model request timed out")
            responses.also { recordResponse(finalPrompt, it) }
        } catch (failure: Exception) {
            throw safeModelFailure(failure)
        }
    }

    override fun executeStreaming(
        prompt: Prompt,
        model: LLModel,
        tools: List<ToolDescriptor>
    ): Flow<StreamFrame> {
        val state = requireChatState()
        val finalPrompt = prompt.prepareForModel(model, state)
        return super.executeStreaming(finalPrompt, model, tools)
            .catch { throw safeModelFailure(it) }
            .withStreamingUsage(finalPrompt, usageModelId, usageFeature)
    }

    override suspend fun executeMultipleChoices(
        prompt: Prompt,
        model: LLModel,
        tools: List<ToolDescriptor>
    ): List<LLMChoice> {
        val state = requireChatState()
        return try {
            val finalPrompt = prompt.prepareForModel(model, state)
            super.executeMultipleChoices(finalPrompt, model, tools).also { recordResponse(finalPrompt, it.flatten()) }
        } catch (failure: Exception) {
            throw safeModelFailure(failure)
        }
    }

    private fun Prompt.prepareForModel(
        model: LLModel,
        state: CustomServiceChatCompletionSettingsState
    ): Prompt {
        return when {
            model.hasResponsesEndpointCapability() ->
                error("Use an approved internal chat-completions endpoint")

            params is OpenAIResponsesParams ->
                withParams(params.toCustomOpenAIParams(state))

            else -> this
        }.let { prepared ->
            val projected = projectRepeatedReads(prepared.messages)
            if (projected === prepared.messages) prepared else prepared.copy(messages = projected)
        }
    }

    override fun decodeResponse(data: String): OpenAIChatCompletionResponse {
        return json.decodeFromString(data)
    }

    override suspend fun getCodeCompletion(infillRequest: InfillRequest): String {
        val state = requireCodeCompletionState()
        val url = requireNotNull(state.url)
        val payload = postCompletionJson(
            client = baseClient,
            url = url,
            headers = emptyMap(),
            body = buildCodeCompletionRequestBody(state, infillRequest)
        )

        val response = JsonMapper.mapper.readTree(payload)
        val text = if (
            state.infillTemplate == InfillPromptTemplate.CHAT_COMPLETION ||
            state.parseResponseAsChatCompletions
        ) {
            parseOpenAIChatCompletion(response, chatBasedFim = state.infillTemplate == InfillPromptTemplate.CHAT_COMPLETION)
        } else {
            parseOpenAITextCompletion(response)
        }
        val usage = response.path("usage")
        UsageHistory.recordCompletedResponse(
            usage.path("prompt_tokens").takeIf { it.isIntegralNumber && it.canConvertToInt() }?.intValue(),
            usage.path("completion_tokens").takeIf { it.isIntegralNumber && it.canConvertToInt() }?.intValue(),
            usage.path("total_tokens").takeIf { it.isIntegralNumber && it.canConvertToInt() }?.intValue(),
            usageModelId, usageFeature,
            usage.path("prompt_tokens_details").path("cached_tokens").takeIf { it.isIntegralNumber && it.canConvertToInt() }?.intValue(),
            usage.path("completion_tokens_details").path("reasoning_tokens").takeIf { it.isIntegralNumber && it.canConvertToInt() }?.intValue()
        ) {
            estimateText(infillRequest.prefix) + estimateText(infillRequest.suffix) + estimateText(text)
        }
        return text
    }

    override fun processProviderChatResponse(response: OpenAIChatCompletionResponse): List<LLMChoice> {
        require(response.choices.isNotEmpty()) { "Empty model response" }
        val meta = createMetaInfo(response.usage).withTokenDetails(response.usage)
        val choices = response.choices.map { it.message.toMessageResponses(it.finishReason, meta) }
        return choices
    }

    override fun decodeStreamingResponse(data: String): OpenAIChatCompletionStreamResponse =
        decodeInternalChatStreamChunk(json, data, onThinkingDelta)

    override fun processStreamingResponse(response: Flow<OpenAIChatCompletionStreamResponse>): Flow<StreamFrame> = buildStreamFrameFlow {
        var finishReason: String? = null
        var usage: OpenAIUsage? = null
        response.collect { chunk ->
            chunk.choices.firstOrNull()?.let { choice ->
                choice.delta.content?.let { emitTextDelta(it, choice.index) }
                choice.delta.toolCalls?.forEach { call ->
                    emitToolCallDelta(call.id, call.function?.name, call.function?.arguments, call.index)
                }
                choice.finishReason?.let { finishReason = it }
            }
            chunk.usage?.let { usage = it }
        }
        emitEnd(finishReason, usage?.let { createMetaInfo(it).withTokenDetails(it) })
    }

    private fun recordResponse(prompt: Prompt, responses: List<Message.Response>) {
        val meta = responses.firstOrNull()?.metaInfo ?: return
        meta.recordUsage(usageModelId, usageFeature) {
            estimatePrompt(prompt) + responses.sumOf { estimateText(it.content) }
        }
    }

    override fun close() {
        HttpClientProvider.closeFamily(baseClient)
        super.close()
    }

    override fun serializeProviderChatRequest(
        messages: List<OpenAIMessage>,
        model: LLModel,
        tools: List<OpenAITool>?,
        toolChoice: OpenAIToolChoice?,
        params: LLMParams,
        stream: Boolean
    ): String {
        val state = requireChatState()
        val customParams: CustomOpenAIParams = params.toCustomOpenAIParams(state)
        val streamRequest = stream && state.shouldStream()
        val preferences = if (streamRequest) UsageHistory.getInstance()?.preferences() else null
        val additionalProperties = buildCustomOpenAIAdditionalProperties(
            body = state.body,
            messages = messages,
            streamRequest = streamRequest,
            json = json,
            requestUsage = preferences?.tracking == true && preferences.streamUsage
        )
        val responseFormat = createResponseFormat(customParams.schema, model)
        val request = CustomOpenAIChatCompletionRequest(
            messages = messages,
            model = model.id,
            stream = streamRequest,
            temperature = customParams.temperature,
            tools = tools,
            toolChoice = customParams.toolChoice?.toOpenAIToolChoice(),
            topP = customParams.topP,
            topLogprobs = customParams.topLogprobs,
            maxTokens = customParams.maxTokens,
            frequencyPenalty = customParams.frequencyPenalty,
            presencePenalty = customParams.presencePenalty,
            responseFormat = responseFormat,
            stop = customParams.stop,
            logprobs = customParams.logprobs,
            topK = customParams.topK,
            repetitionPenalty = customParams.repetitionPenalty,
            minP = customParams.minP,
            topA = customParams.topA,
            prediction = customParams.speculation?.let { OpenAIStaticContent(Content.Text(it)) },
            transforms = customParams.transforms,
            models = customParams.models,
            route = customParams.route,
            user = customParams.user,
            additionalProperties = additionalProperties,
        )

        return json.encodeToString(CustomOpenAIChatCompletionRequestSerializer, request)
    }

    private fun buildCodeCompletionRequestBody(
        state: CustomServiceCodeCompletionSettingsState,
        infillRequest: InfillRequest
    ): String {
        return if (state.infillTemplate == InfillPromptTemplate.CHAT_COMPLETION) {
            val messages = listOf(
                mapOf(
                    "role" to "system",
                    "content" to (
                            "You are a code completion assistant. Complete the code between the given prefix and suffix. " +
                                    "Return only the missing code that should be inserted, without any formatting, explanations, or markdown."
                            )
                ),
                mapOf(
                    "role" to "user",
                    "content" to (
                            "<PREFIX>\n${infillRequest.prefix}\n</PREFIX>\n\n" +
                                    "<SUFFIX>\n${infillRequest.suffix}\n</SUFFIX>\n\nComplete:"
                            )
                )
            )
            val transformedBody = state.body.entries.mapNotNull { (key, value) ->
                when (key.lowercase()) {
                    "messages" -> key to messages
                    "prompt", "suffix" -> null
                    "stream" -> key to false
                    else -> key to transformCodeCompletionValue(
                        value = value,
                        template = InfillPromptTemplate.CHAT_COMPLETION,
                        infillRequest = infillRequest
                    )
                }
            }.toMap().toMutableMap()

            if (!transformedBody.containsKey("messages")) {
                transformedBody["messages"] = messages
            }

            JsonMapper.mapper.writeValueAsString(transformedBody)
        } else {
            JsonMapper.mapper.writeValueAsString(
                state.body.entries.associate { (key, value) ->
                    when (key.lowercase()) {
                        "stop" -> key to transformCodeCompletionStopValue(
                            value = value,
                            template = state.infillTemplate,
                            infillRequest = infillRequest
                        )

                        "stream" -> key to false
                        else -> key to transformCodeCompletionValue(
                            value = value,
                            template = state.infillTemplate,
                            infillRequest = infillRequest
                        )
                    }
                }
            )
        }
    }

    private fun transformCodeCompletionStopValue(
        value: Any,
        template: InfillPromptTemplate,
        infillRequest: InfillRequest
    ): Any {
        if (value !is String) {
            return transformCodeCompletionValue(value, template, infillRequest)
        }

        if (value.isEmpty()) {
            return value
        }

        return if (value.startsWith("[") && value.endsWith("]")) {
            ObjectMapper().readValue(value, object : TypeReference<List<String>>() {})
        } else {
            value.split(",").map { StringEscapeUtils.unescapeJava(it.trim()) }
        }
    }

    private fun transformCodeCompletionValue(
        value: Any,
        template: InfillPromptTemplate,
        infillRequest: InfillRequest
    ): Any {
        if (value !is String) {
            return when (value) {
                is Map<*, *> -> value.entries
                    .filter { it.key != null }
                    .associate { (nestedKey, nestedValue) ->
                        nestedKey.toString() to transformCodeCompletionValue(
                            value = nestedValue ?: "",
                            template = template,
                            infillRequest = infillRequest
                        )
                    }

                is Iterable<*> -> value.map {
                    transformCodeCompletionValue(it ?: "", template, infillRequest)
                }

                is Array<*> -> value.map {
                    transformCodeCompletionValue(it ?: "", template, infillRequest)
                }

                else -> value
            }
        }

        require(!value.contains(CUSTOM_SERVICE_API_KEY_PLACEHOLDER)) { "Credentials cannot enter a model request body" }
        val replaced = value

        return when (replaced) {
            Placeholder.FIM_PROMPT.code -> template.buildPrompt(infillRequest)
            Placeholder.PREFIX.code -> infillRequest.prefix
            Placeholder.SUFFIX.code -> infillRequest.suffix
            else -> replaced.takeIf {
                it.contains(Placeholder.PREFIX.code) || it.contains(Placeholder.SUFFIX.code)
            }?.replace(Placeholder.PREFIX.code, infillRequest.prefix)
                ?.replace(Placeholder.SUFFIX.code, infillRequest.suffix)
                ?: replaced
        }
    }
}

internal enum class RequestRejection(val hint: String) {
    CONTEXT("The request exceeds the context limit. Compact the conversation or reduce attachments."),
    TOOLS("The server rejected the tool configuration. Check tool support for the selected model."),
    MODEL("The server rejected the model selection. Check the model ID in Connections."),
    HISTORY("The server rejected the message history. Retry from an earlier turn or start a new conversation."),
    STREAM("The server rejected streaming options. Check streaming token counts in Usage settings."),
    OUTPUT("The server rejected the output token limit. Check the model's output settings."),
    UNKNOWN("Check the model, context limit and tool support.");

    companion object {
        fun fromBody(body: String?): RequestRejection {
            if (body.isNullOrBlank() || body.length > 8192) return UNKNOWN
            val root = try {
                JsonMapper.mapper.readTree(body) ?: return UNKNOWN
            } catch (_: com.fasterxml.jackson.core.JsonProcessingException) {
                return UNKNOWN
            }
            val error = root.get("error") ?: root
            val code = error.path("code").asText().lowercase()
            val type = error.path("type").asText().lowercase()
            val param = error.path("param").asText().substringBefore('[').substringBefore('.')
            val message = error.path("message").asText().trimStart().lowercase()
            return when {
                code == "context_length_exceeded" || type == "context_length_exceeded" ||
                    message.startsWith("this model's maximum context length") ||
                    message.startsWith("maximum context length exceeded") -> CONTEXT
                code == "model_not_found" || param == "model" -> MODEL
                param in setOf("tools", "tool_choice", "parallel_tool_calls", "functions") ||
                    code == "unsupported_tools" || message.startsWith("tool choice is not supported") -> TOOLS
                param == "stream_options" -> STREAM
                param in setOf("max_tokens", "max_completion_tokens") -> OUTPUT
                param == "messages" || code == "invalid_messages" -> HISTORY
                else -> UNKNOWN
            }
        }

        fun fromFailure(failure: Throwable): RequestRejection {
            val http = generateSequence(failure) { it.cause }.take(10)
                .filterIsInstance<KoogHttpClientException>().firstOrNull { it.statusCode == 400 }
                ?: return UNKNOWN
            return entries.firstOrNull { http.message?.contains(it.hint) == true } ?: UNKNOWN
        }
    }
}

internal fun safeModelFailure(failure: Throwable): Throwable {
    if (failure is CancellationException) return failure
    val causes = generateSequence(failure) { it.cause }.take(10).toList()
    val http = causes.filterIsInstance<KoogHttpClientException>().firstOrNull { it.statusCode != null }
    val status = http?.statusCode
    if (status == null && RetryingPromptExecutor.isRetryableFailure(failure)) {
        return java.net.SocketTimeoutException("Internal model request timed out")
    }
    val safeMessage = if (status == 400) {
        val reason = if (http.errorBody == null) RequestRejection.fromFailure(http)
            else RequestRejection.fromBody(http.errorBody)
        "Internal model request failed. " + reason.hint
    } else "Internal model request failed"
    return KoogHttpClientException(clientName = "InternalAI", statusCode = status,
        errorBody = null, message = safeMessage, cause = null)
}

internal class AgentToolSchemaGenerator : OpenAICompatibleToolDescriptorSchemaGenerator() {
    override fun generate(toolDescriptor: ToolDescriptor): JsonObject {
        val schema = super.generate(toolDescriptor)
        fun JsonObject.required(vararg fields: String) =
            JsonObject(this + ("required" to JsonArray(fields.map { JsonPrimitive(it) })))

        fun JsonObject.items(key: String, vararg fields: String): JsonObject {
            val properties = getValue("properties").jsonObject
            val array = properties.getValue(key).jsonObject
            val item = array.getValue("items").jsonObject.required(*fields)
            val updated = JsonObject(array + ("items" to item))
            return JsonObject(this + ("properties" to JsonObject(properties + (key to updated))))
        }

        return when (toolDescriptor.name) {
            "Read" -> schema.required("file_path")
            "IntelliJSearch" -> schema.required("pattern")
            "Edit" -> schema.required("file_path", "old_string", "new_string", "short_description")
            "EditSymbol" -> schema.required("file_path", "symbol", "new_body", "short_description")
            "MultiEdit" -> schema.required("file_path", "edits", "short_description")
                .items("edits", "old_string", "new_string")
            "TodoWrite" -> schema.items("todos", "content", "activeForm", "status")
            else -> schema
        }
    }
}

internal fun decodeInternalChatStreamChunk(
    json: Json,
    data: String,
    onThinkingDelta: ((String) -> Unit)?
): OpenAIChatCompletionStreamResponse {
    if (onThinkingDelta == null) return json.decodeFromString(data)

    val raw = json.parseToJsonElement(data)
    val chunk = json.decodeFromJsonElement<OpenAIChatCompletionStreamResponse>(raw)
    val choices = (raw as? JsonObject)?.get("choices") as? JsonArray
    val delta = (choices?.firstOrNull() as? JsonObject)?.get("delta") as? JsonObject
    if (delta != null) {
        val text = sequenceOf("reasoning_summary", "reasoning_content", "reasoning").firstNotNullOfOrNull { key ->
            (delta[key] as? JsonPrimitive)?.takeIf { it.isString && it.content.isNotEmpty() }?.content
        }
        text?.let(onThinkingDelta)
    }
    return chunk
}

internal fun buildCustomOpenAIAdditionalProperties(
    body: Map<String, Any>,
    messages: List<OpenAIMessage>,
    streamRequest: Boolean,
    json: Json,
    requestUsage: Boolean = false
): Map<String, JsonElement>? = body
    .filterKeys { it !in CUSTOM_OPENAI_RESERVED_BODY_KEYS }
    .mapValues { (key, value) ->
        transformCustomOpenAIBodyValue(
            key = key,
            value = value,
            streamRequest = streamRequest,
            messages = messages,
            json = json
        )
    }
    .let { properties ->
        val options = properties["stream_options"] ?: JsonObject(emptyMap())
        if (streamRequest && requestUsage && options is JsonObject && "include_usage" !in options) {
            properties + ("stream_options" to JsonObject(options + ("include_usage" to JsonPrimitive(true))))
        } else properties
    }
    .takeIf { it.isNotEmpty() }

internal fun transformCustomOpenAIBodyValue(
    key: String?,
    value: Any?,
    streamRequest: Boolean,
    messages: List<OpenAIMessage>,
    json: Json
): JsonElement {
    return when (value) {
        null -> JsonNull
        is JsonElement -> value
        is String -> when {
            !streamRequest && key == "stream" -> JsonPrimitive(false)
            CustomServicePlaceholders.isMessages(value) -> json.parseToJsonElement(
                json.encodeToString(ListSerializer(OpenAIMessage.serializer()), messages)
            )

            CustomServicePlaceholders.isPrompt(value) -> JsonPrimitive(
                renderCustomOpenAIPrompt(
                    messages,
                    json
                )
            )

            value.contains($$"$CUSTOM_SERVICE_API_KEY") -> {
                error("Credentials cannot enter a model request body")
            }

            else -> JsonPrimitive(value)
        }

        is Number -> JsonPrimitive(value)
        is Boolean -> JsonPrimitive(value)
        is Map<*, *> -> JsonObject(
            value.entries
                .filter { (nestedKey, _) -> nestedKey != null }
                .associate { (nestedKey, nestedValue) ->
                    nestedKey.toString() to transformCustomOpenAIBodyValue(
                        key = nestedKey.toString(),
                        value = nestedValue,
                        streamRequest = streamRequest,
                        messages = messages,
                                    json = json
                    )
                }
        )

        is Iterable<*> -> JsonArray(
            value.map { item ->
                transformCustomOpenAIBodyValue(
                    key = null,
                    value = item,
                    streamRequest = streamRequest,
                    messages = messages,
                            json = json
                )
            }
        )

        is Array<*> -> JsonArray(
            value.map { item ->
                transformCustomOpenAIBodyValue(
                    key = null,
                    value = item,
                    streamRequest = streamRequest,
                    messages = messages,
                            json = json
                )
            }
        )

        else -> JsonPrimitive(value.toString())
    }
}

internal fun renderCustomOpenAIPrompt(messages: List<OpenAIMessage>, json: Json): String {
    return messages.joinToString(separator = "\n\n") { message ->
        message.content?.text()?.takeIf { it.isNotBlank() }
            ?: json.encodeToString(OpenAIMessage.serializer(), message)
    }
}

private val FlattenCustomOpenAIAdditionalPropertiesPlugin = createClientPlugin(
    "FlattenCustomOpenAIAdditionalProperties"
) {
    transformRequestBody { _, content, _ ->
        val requestBody = content as? String ?: return@transformRequestBody null
        val flattened = flattenSerializedAdditionalProperties(
            requestBody,
            agentJson
        )
        if (flattened == requestBody) {
            null
        } else {
            TextContent(flattened, ContentType.Application.Json)
        }
    }
}

internal fun flattenSerializedAdditionalProperties(
    requestBody: String,
    json: Json
): String {
    val payload = runCatching { json.parseToJsonElement(requestBody) }.getOrNull()?.jsonObject
        ?: return requestBody
    val additionalProperties = payload["additional_properties"] as? JsonObject
        ?: return requestBody

    val flattened = buildJsonObject {
        payload.entries
            .filterNot { (key, _) -> key == "additional_properties" }
            .forEach { (key, value) -> put(key, value) }
        additionalProperties.entries
            .filterNot { (key, _) -> payload.containsKey(key) }
            .forEach { (key, value) -> put(key, value) }
    }

    return flattened.toString()
}

internal object CustomOpenAIChatCompletionRequestSerializer :
    CustomOpenAIAdditionalPropertiesFlatteningSerializer(CustomOpenAIChatCompletionRequest.serializer())

abstract class CustomOpenAIAdditionalPropertiesFlatteningSerializer(tSerializer: KSerializer<CustomOpenAIChatCompletionRequest>) :
    JsonTransformingSerializer<CustomOpenAIChatCompletionRequest>(tSerializer) {

    private val additionalPropertiesField = "additional_properties"

    @OptIn(ExperimentalSerializationApi::class)
    private val knownProperties = tSerializer.descriptor.elementNames

    override fun transformSerialize(element: JsonElement): JsonElement {
        val obj = element.jsonObject

        return buildJsonObject {
            obj.entries.asSequence()
                .filterNot { (key, _) -> key == additionalPropertiesField }
                .forEach { (key, value) -> put(key, value) }

            obj[additionalPropertiesField]?.jsonObject?.entries
                ?.filterNot { (key, _) -> obj.containsKey(key) }
                ?.forEach { (key, value) -> put(key, value) }
        }
    }

    override fun transformDeserialize(element: JsonElement): JsonElement {
        val obj = element.jsonObject
        val (known, additional) = obj.entries.partition { (key, _) -> key in knownProperties }

        return buildJsonObject {
            known.forEach { (key, value) -> put(key, value) }

            if (additional.isNotEmpty()) {
                put(
                    additionalPropertiesField,
                    buildJsonObject {
                        additional.forEach { (key, value) -> put(key, value) }
                    }
                )
            }
        }
    }
}

private val silentModelLogger: KLogger = KLogger::class.java.let { loggerType ->
    loggerType.cast(
        Proxy.newProxyInstance(loggerType.classLoader, arrayOf(loggerType)) { proxy, method, arguments ->
            when (method.name) {
                "getName", "toString" -> "IntraPilot model transport"
                "equals" -> proxy === arguments?.singleOrNull()
                "hashCode" -> System.identityHashCode(proxy)
                "isLoggingOff" -> true
                "exit", "throwing" -> arguments?.singleOrNull()
                else -> if (method.returnType == Boolean::class.javaPrimitiveType) false else null
            }
        }
    )
}

private const val CACHED = "cached_tokens"
private const val REASONING = "reasoning_tokens"

internal fun ResponseMetaInfo.withTokenDetails(usage: OpenAIUsage?): ResponseMetaInfo {
    val cached = usage?.promptTokensDetails?.cachedTokens
    val reasoning = usage?.completionTokensDetails?.reasoningTokens
    if (cached == null && reasoning == null) return this
    return copy(metadata = buildJsonObject {
        metadata?.forEach { (key, value) -> put(key, value) }
        cached?.let { put(CACHED, it) }
        reasoning?.let { put(REASONING, it) }
    })
}

private fun ResponseMetaInfo?.recordUsage(model: String?, feature: FeatureType?, estimate: () -> Long) {
    UsageHistory.recordCompletedResponse(
        this?.inputTokensCount, this?.outputTokensCount, this?.totalTokensCount, model, feature,
        (this?.metadata?.get(CACHED) as? JsonPrimitive)?.intOrNull,
        (this?.metadata?.get(REASONING) as? JsonPrimitive)?.intOrNull,
        estimate
    )
}

private fun estimateText(text: String): Long = EncodingManager.getInstance().countTokens(text).toLong()

private fun estimatePrompt(prompt: Prompt): Long =
    prompt.messages.sumOf { estimateText(it.content) + 4L }

internal fun Flow<StreamFrame>.withStreamingUsage(
    prompt: Prompt,
    model: String?,
    feature: FeatureType?
): Flow<StreamFrame> = flow {
    var textChars = 0L
    var toolChars = 0L
    var completeText = 0L
    var completeTools = 0L
    var recorded = false
    val history = UsageHistory.getInstance()
    val tracking = history?.preferences()?.tracking == true
    collect { frame ->
        if (tracking && !recorded) {
            when (frame) {
                is StreamFrame.TextDelta -> textChars += frame.text.length
                is StreamFrame.ToolCallDelta -> toolChars += frame.content.orEmpty().length
                is StreamFrame.TextComplete -> completeText += estimateText(frame.text)
                is StreamFrame.ToolCallComplete -> completeTools += estimateText(frame.content)
                is StreamFrame.End -> {
                    recorded = true
                    val meta = frame.metaInfo
                    meta.recordUsage(model, feature) {
                        // Delta-only streams lack complete text. Never count both representations.
                        val text = completeText.takeIf { it > 0 } ?: (textChars + 3) / 4
                        val tools = completeTools.takeIf { it > 0 } ?: (toolChars + 3) / 4
                        estimatePrompt(prompt) + text + tools
                    }
                }
                else -> Unit
            }
        }
        emit(frame)
    }
}
