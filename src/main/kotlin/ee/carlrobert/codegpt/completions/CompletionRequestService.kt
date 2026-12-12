// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.completions

import ai.koog.agents.core.tools.ToolDescriptor
import ai.koog.prompt.dsl.Prompt
import com.intellij.openapi.project.Project
import ee.carlrobert.codegpt.agent.AgentFactory
import ee.carlrobert.codegpt.agent.clients.ConnectionPolicy
import ee.carlrobert.codegpt.agent.clients.HttpClientProvider
import ee.carlrobert.codegpt.agent.clients.InvalidModelSetupEndpoint
import ee.carlrobert.codegpt.agent.clients.MissingConnectionApprovalFile
import ee.carlrobert.codegpt.agent.clients.ModelSetupPrivateAddressRequired
import ee.carlrobert.codegpt.agent.clients.shouldStreamCustomOpenAI
import ee.carlrobert.codegpt.settings.models.ModelSelection
import ee.carlrobert.codegpt.settings.service.FeatureType
import ee.carlrobert.codegpt.settings.service.ServiceType
import ee.carlrobert.codegpt.settings.service.custom.CustomServiceChatCompletionSettingsState
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.content.TextContent
import io.ktor.utils.io.readRemaining
import kotlinx.io.readByteArray
import kotlinx.serialization.json.*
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
        val job = scope.launch {
            var failedStep = "approval"
            try {
                val id = requireNotNull(serviceId)
                val selectedModel = requireNotNull(modelId)
                val test = ConnectionPolicy.approveFromConnectionTest(
                    id, requireNotNull(settings.url), selectedModel, version
                )
                val connection = test.connection
                require(selectedModel in connection.models)
                failedStep = "credentials"
                connection.credentialVersion?.let {
                    ee.carlrobert.codegpt.credentials.CredentialsStore.requireCredentialVersion(id, it)
                }
                failedStep = "client"
                val client = HttpClientProvider.createTestHttpClient(test, version)
                try {
                    eventListener.onOpen()
                    failedStep = "request"
                    client.preparePost(connection.uri.toString()) {
                        setBody(TextContent(connectionProbeBody(selectedModel), ContentType.Application.Json))
                    }.execute { response ->
                        if (response.status.value !in 200..299) throw ProbeHttpFailure(response.status.value)
                        failedStep = "response"
                        val bytes = response.bodyAsChannel().readRemaining(PROBE_LIMIT + 1L).readByteArray()
                        check(validConnectionResponse(bytes))
                    }
                } finally {
                    HttpClientProvider.closeFamily(client)
                }
                failedStep = "approval"
                test.complete()
                eventListener.onComplete(StringBuilder("OK"))
            } catch (_: CancellationException) {
                eventListener.onCancelled(StringBuilder())
            } catch (exception: Exception) {
                val code = connectionFailureCode(exception, failedStep)
                eventListener.onError(CompletionError("Connection test failed", code), IllegalStateException(code))
            } finally {
                scope.cancel()
            }
        }

        return CancellableRequest { job.cancel() }
    }
}

private const val PROBE_LIMIT = 1024 * 1024
private class ProbeHttpFailure(val status: Int) : Exception()

internal fun connectionProbeBody(modelId: String): String = buildJsonObject {
    put("model", modelId)
    putJsonArray("messages") {
        addJsonObject {
            put("role", "user")
            put("content", "Reply with OK.")
        }
    }
}.toString()

internal fun validConnectionResponse(bytes: ByteArray): Boolean {
    if (bytes.size !in 1..PROBE_LIMIT) return false
    val body = Json.parseToJsonElement(bytes.decodeToString(throwOnInvalidSequence = true)).jsonObject
    if (body["error"]?.let { it != JsonNull } == true) return false
    val message = body["choices"]?.jsonArray?.firstOrNull()?.jsonObject?.get("message")?.jsonObject
    val content = message?.get("content") as? JsonPrimitive
    return message?.get("role") == JsonPrimitive("assistant") && content?.isString == true && content.content.isNotBlank()
}

internal fun connectionFailureCode(error: Throwable, step: String): String {
    val causes = generateSequence(error) { it.cause }.take(12).toList()
    return when {
        error is MissingConnectionApprovalFile -> "approvalMissing"
        error is InvalidModelSetupEndpoint -> "invalidSetupEndpoint"
        error is ModelSetupPrivateAddressRequired -> "privateAddressRequired"
        error is ProbeHttpFailure -> error.status.toString()
        causes.any { it is java.security.cert.CertPathValidatorException || it is java.security.cert.CertificateException } -> "certificate"
        causes.any { it is javax.net.ssl.SSLException } -> "tls"
        causes.any { it is java.net.UnknownHostException } -> "dns"
        causes.any { it is java.net.SocketTimeoutException || it is io.ktor.client.plugins.HttpRequestTimeoutException ||
            it is io.ktor.client.network.sockets.ConnectTimeoutException || it is io.ktor.client.network.sockets.SocketTimeoutException } -> "timeout"
        causes.any { it is java.net.ConnectException || it is java.net.NoRouteToHostException } -> "connect"
        else -> step
    }
}
