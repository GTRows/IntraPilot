// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.completions

import ai.koog.agents.core.tools.ToolDescriptor
import ai.koog.prompt.dsl.Prompt
import ai.koog.prompt.dsl.prompt
import ai.koog.prompt.llm.LLMCapability
import ai.koog.prompt.llm.LLModel
import com.intellij.openapi.project.Project
import ee.carlrobert.codegpt.agent.AgentFactory
import ee.carlrobert.codegpt.agent.clients.ConnectionPolicy
import ee.carlrobert.codegpt.agent.clients.CustomOpenAILLMClient
import ee.carlrobert.codegpt.agent.clients.HttpClientProvider
import ee.carlrobert.codegpt.agent.clients.InvalidModelSetupEndpoint
import ee.carlrobert.codegpt.agent.clients.MissingConnectionApprovalFile
import ee.carlrobert.codegpt.agent.clients.ModelSetupPrivateAddressRequired
import ee.carlrobert.codegpt.agent.clients.shouldStreamCustomOpenAI
import ee.carlrobert.codegpt.completions.factory.ResponsesApiUtil
import ee.carlrobert.codegpt.settings.models.ModelSelection
import ee.carlrobert.codegpt.settings.service.FeatureType
import ee.carlrobert.codegpt.settings.service.ServiceType
import ee.carlrobert.codegpt.settings.service.custom.CustomServiceChatCompletionSettingsState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import javax.swing.JPanel

object CompletionRequestService {

    fun getCompletion(
        serviceType: ServiceType,
        featureType: FeatureType,
        prompt: Prompt,
        modelSelection: ModelSelection,
        tools: List<ToolDescriptor> = emptyList()
    ): String {
        val executor = AgentFactory.createExecutor(serviceType, featureType = featureType, selection = modelSelection)
        return try {
            runBlocking {
                val responses = executor.execute(prompt, modelSelection.llmModel, tools)
                CompletionTextExtractor.extract(responses)
            }
        } finally {
            runCatching { executor.close() }
        }
    }

    fun getCompletionAsync(
        serviceType: ServiceType,
        featureType: FeatureType,
        prompt: Prompt,
        modelSelection: ModelSelection,
        eventListener: CompletionStreamEventListener,
        tools: List<ToolDescriptor> = emptyList()
    ): CancellableRequest {
        val request = CompletionRunnerRequest.Streaming(
            executor = AgentFactory.createExecutor(serviceType, featureType = featureType, selection = modelSelection),
            model = modelSelection.llmModel,
            prompt = prompt,
            eventListener = eventListener,
            tools = tools,
            mode = StreamingMode.STREAMING,
            cancellationResultBuilder = { StringBuilder(it) }
        )
        return CompletionRunnerFactory.create(request).run(request)
    }

    @JvmStatic
    fun getChatCompletionAsync(
        project: Project,
        serviceType: ServiceType,
        prompt: Prompt,
        modelSelection: ModelSelection,
        callParameters: ChatCompletionParameters,
        eventListener: ChatStreamEventListener,
        onToolCallUIUpdate: ((JPanel) -> Unit)? = null
    ): CancellableRequest {
        val request = CompletionRunnerRequest.Chat(
            project = project,
            serviceType = serviceType,
            executor = AgentFactory.createExecutor(serviceType, featureType = FeatureType.CHAT, selection = modelSelection),
            model = modelSelection.llmModel,
            prompt = prompt,
            callParameters = callParameters,
            eventListener = eventListener,
            stream = shouldStreamCustomOpenAI(modelSelection),
            onToolCallUIUpdate = onToolCallUIUpdate ?: {}
        )
        return CompletionRunnerFactory.create(request).run(request)
    }

    internal fun testCustomServiceConnectionAsync(
        settings: CustomServiceChatCompletionSettingsState,
        serviceId: String?,
        modelId: String?,
        eventListener: CompletionStreamEventListener
    ): CancellableRequest {
        val version = HttpClientProvider.configurationVersion()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val model = internalConnectionTestModel(modelId.orEmpty(), settings.url)
        val testPrompt = prompt("custom-service-test-connection") {
            user("Test connection")
        }

        val job = scope.launch {
            var client: CustomOpenAILLMClient? = null
            val messageBuilder = StringBuilder()
            var failedStep = "approval"
            try {
                val id = requireNotNull(serviceId)
                val selectedModel = requireNotNull(modelId)
                val connection = ConnectionPolicy.approveFromConnectionTest(
                    id, requireNotNull(settings.url), selectedModel, version
                )
                require(selectedModel in connection.models)
                failedStep = "credentials"
                connection.credentialVersion?.let {
                    ee.carlrobert.codegpt.credentials.CredentialsStore.requireCredentialVersion(id, it)
                }
                failedStep = "request"
                client = CustomOpenAILLMClient.fromSettingsState(id, settings, configurationVersion = version)
                ConnectionPolicy.verify(connection)
                eventListener.onOpen()
                val responses = client.execute(testPrompt, model, emptyList())
                val text = CompletionTextExtractor.extract(responses)
                if (text.isNotBlank()) {
                    messageBuilder.append(text)
                    eventListener.onMessage(text)
                }
                eventListener.onComplete(StringBuilder(messageBuilder))
            } catch (_: CancellationException) {
                eventListener.onCancelled(StringBuilder(messageBuilder))
            } catch (exception: Throwable) {
                val status = generateSequence(exception) { it.cause?.takeIf { cause -> cause !== it } }
                    .take(8)
                    .filterIsInstance<ai.koog.http.client.KoogHttpClientException>()
                    .firstNotNullOfOrNull { it.statusCode }
                val code = when (exception) {
                    is MissingConnectionApprovalFile -> "approvalMissing"
                    is InvalidModelSetupEndpoint -> "invalidSetupEndpoint"
                    is ModelSetupPrivateAddressRequired -> "privateAddressRequired"
                    else -> status?.toString() ?: failedStep
                }
                eventListener.onError(CompletionError("Connection test failed", code), exception)
            } finally {
                runCatching { client?.close() }
                scope.cancel()
            }
        }

        return CancellableRequest { job.cancel() }
    }
}

internal fun internalConnectionTestModel(modelId: String, endpoint: String?): LLModel = LLModel(
    id = modelId,
    provider = CustomOpenAILLMClient.CustomOpenAI,
    capabilities = listOf(
        LLMCapability.Completion,
        if (ResponsesApiUtil.isResponsesApiUrl(endpoint)) LLMCapability.OpenAIEndpoint.Responses
        else LLMCapability.OpenAIEndpoint.Completions,
    ),
    contextLength = 128_000,
    maxOutputTokens = 4_096
)
