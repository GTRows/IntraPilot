// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.codecompletions

import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import ee.carlrobert.codegpt.agent.clients.CodeCompletionCapable
import ee.carlrobert.codegpt.agent.clients.CustomOpenAILLMClient
import ee.carlrobert.codegpt.agent.clients.toCompletionError
import ee.carlrobert.codegpt.completions.CancellableRequest
import ee.carlrobert.codegpt.completions.CompletionStreamEventListener
import ee.carlrobert.codegpt.settings.configuration.ConfigurationSettings
import ee.carlrobert.codegpt.settings.configuration.InlineHelpTrigger
import ee.carlrobert.codegpt.settings.models.ModelSettings
import ee.carlrobert.codegpt.settings.models.LLMClientFactory
import ee.carlrobert.codegpt.settings.service.FeatureType
import ee.carlrobert.codegpt.settings.service.ServiceType
import ee.carlrobert.codegpt.settings.service.ServiceType.*
import ee.carlrobert.codegpt.settings.service.custom.CustomServiceCodeCompletionSettingsState
import ee.carlrobert.codegpt.settings.service.custom.CustomServicesSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

@Service
class CodeCompletionService {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val editorJobs = SupervisorJob(scope.coroutineContext[Job])
    private val editorRequestVersion = AtomicLong()

    private val pause = EditorCompletionPause()

    fun pauseEditorCompletions() {
        pause.start()
        cancelEditorCompletions()
    }

    fun endPause() = pause.end()

    fun isPaused() = pause.active()

    fun cancelEditorCompletions() {
        editorRequestVersion.incrementAndGet()
        editorJobs.cancelChildren()
    }

    internal fun editorRequestVersion(): Long = editorRequestVersion.get()

    internal fun isCurrentEditorRequest(version: Long): Boolean =
        version == editorRequestVersion.get() &&
            ConfigurationSettings.getState().codeCompletionSettings.inlineHelpMode == InlineHelpTrigger.LINE_COMMENTS &&
            isCodeCompletionsEnabled()

    fun getSelectedModelCode(): String {
        return ModelSettings.getInstance().getModelForFeature(FeatureType.CODE_COMPLETION)
    }

    fun isCodeCompletionsEnabled(): Boolean = isCodeCompletionsEnabled(
        ModelSettings.getInstance().getServiceForFeature(FeatureType.CODE_COMPLETION)
    )

    fun isCodeCompletionsEnabled(selectedService: ServiceType): Boolean =
        !isPaused() && ModelSettings.getInstance().getModelSelection(FeatureType.CODE_COMPLETION) != null &&
            service<CustomServicesSettings>().customServiceStateForFeatureType(FeatureType.CODE_COMPLETION)
                .codeCompletionSettings.codeCompletionsEnabled

    fun getCodeCompletionAsync(
        infillRequest: InfillRequest,
        eventListener: CompletionStreamEventListener,
        requestVersion: Long = editorRequestVersion()
    ): CancellableRequest {
        return executeCodeCompletion(ServiceType.CUSTOM_OPENAI, infillRequest, eventListener, requestVersion)
    }


    fun testCustomOpenAIConnectionAsync(
        settings: CustomServiceCodeCompletionSettingsState,
        serviceId: String?,
        eventListener: CompletionStreamEventListener
    ): CancellableRequest {
        val version = ee.carlrobert.codegpt.agent.clients.HttpClientProvider.configurationVersion()
        return executeWithClient(
            clientProvider = {
                CustomOpenAILLMClient.fromCodeCompletionSettingsState(
                    requireNotNull(serviceId) { "Choose an approved internal service" },
                    settings,
                    configurationVersion = version
                )
            },
            infillRequest = InfillRequest.Builder("Hello", "!", 0).build(),
            eventListener = eventListener
        )
    }

    private fun executeCodeCompletion(
        serviceType: ServiceType,
        infillRequest: InfillRequest,
        eventListener: CompletionStreamEventListener,
        requestVersion: Long
    ): CancellableRequest {
        return executeWithClient(
            clientProvider = {
                if (!isCurrentEditorRequest(requestVersion)) throw CancellationException("Editor completion changed")
                val client = LLMClientFactory.createClient(serviceType, FeatureType.CODE_COMPLETION)
                client as? CodeCompletionCapable
                    ?: error("Code completion not supported by ${client::class.simpleName}")
            },
            infillRequest = infillRequest,
            eventListener = eventListener,
            requestContext = editorJobs
        )
    }


    private fun executeWithClient(
        clientProvider: () -> CodeCompletionCapable,
        infillRequest: InfillRequest,
        eventListener: CompletionStreamEventListener,
        requestContext: CoroutineContext = EmptyCoroutineContext
    ): CancellableRequest {
        val messageBuilder = StringBuilder()
        val job = scope.launch(requestContext) {
            var client: CodeCompletionCapable? = null
            try {
                val active = clientProvider()
                client = active
                val completion = if (requestContext === editorJobs &&
                    ConfigurationSettings.getState().codeCompletionSettings.streamCommentCompletions) {
                    kotlinx.coroutines.withContext(ee.carlrobert.codegpt.agent.clients.EditorCompletionStream) {
                        active.getCodeCompletion(infillRequest)
                    }
                } else active.getCodeCompletion(infillRequest)
                ensureActive()
                eventListener.onOpen()
                if (completion.isNotEmpty()) {
                    messageBuilder.append(completion)
                    eventListener.onMessage(completion)
                }
                eventListener.onComplete(messageBuilder)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (ex: Throwable) {
                eventListener.onError(ex.toCompletionError(), ex)
            } finally {
                runCatching { client?.close() }
            }
        }
        job.invokeOnCompletion { failure ->
            if (failure is CancellationException) eventListener.onCancelled(messageBuilder)
        }

        return CancellableRequest { job.cancel() }
    }
}

internal class EditorCompletionPause(private val now: () -> Long = System::nanoTime) {
    @Volatile private var started: Long? = null
    fun start() { started = now() }
    fun end() { started = null }
    fun active(): Boolean = started?.let { now() - it in 0L until 900_000_000_000L } ?: false
}
