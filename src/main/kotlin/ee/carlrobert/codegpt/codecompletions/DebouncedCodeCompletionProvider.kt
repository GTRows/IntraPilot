// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.codecompletions

import ee.carlrobert.codegpt.agent.tools.ModelFileAccess
import com.intellij.codeInsight.inline.completion.*
import com.intellij.codeInsight.inline.completion.elements.InlineCompletionGrayTextElement
import com.intellij.codeInsight.inline.completion.suggestion.InlineCompletionSingleSuggestion
import com.intellij.codeInsight.inline.completion.suggestion.InlineCompletionSuggestion
import com.intellij.openapi.application.runReadAction
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.EditorKind
import ee.carlrobert.codegpt.CodeGPTBundle
import ee.carlrobert.codegpt.completions.CancellableRequest
import ee.carlrobert.codegpt.settings.configuration.ConfigurationSettings
import ee.carlrobert.codegpt.settings.configuration.InlineHelpTrigger
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.emptyFlow
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration
import kotlin.time.DurationUnit
import kotlin.time.toDuration

class DebouncedCodeCompletionProvider : DebouncedInlineCompletionProvider() {

    private val currentCallRef = AtomicReference<CancellableRequest?>(null)

    override val id: InlineCompletionProviderID
        get() = InlineCompletionProviderID("CodeGPTInlineCompletionProvider")

    override val suggestionUpdateManager: CodeCompletionSuggestionUpdateAdapter
        get() = CodeCompletionSuggestionUpdateAdapter()

    override val insertHandler: InlineCompletionInsertHandler
        get() = CodeCompletionInsertHandler()

    override val providerPresentation: InlineCompletionProviderPresentation
        get() = CodeCompletionProviderPresentation()

    override fun shouldBeForced(request: InlineCompletionRequest): Boolean {
        return isCommentTyping(request.event) && tryFindCache(request) != null
    }

    override suspend fun getSuggestionDebounced(request: InlineCompletionRequest): InlineCompletionSuggestion {
        val editor = request.editor
        val stamp = editor.document.modificationStamp
        if (!isCurrentCommentRequest(request, stamp)) {
            return InlineCompletionSingleSuggestion.build(elements = emptyFlow())
        }
        if (runCatching { ModelFileAccess.requireAllowed(editor.document) }.isFailure) {
            currentCallRef.getAndSet(null)?.cancel()
            editor.project?.service<CodeCompletionCacheService>()?.clear()
            return InlineCompletionSingleSuggestion.build(elements = emptyFlow())
        }
        val project =
            editor.project ?: return InlineCompletionSingleSuggestion.build(elements = emptyFlow())

        return InlineCompletionSingleSuggestion.build(elements = channelFlow {
            if (!isCurrentCommentRequest(request, stamp)) return@channelFlow
            currentCallRef.getAndSet(null)?.cancel()
            val cacheValue = tryFindCache(request)
            if (cacheValue != null) {
                trySend(InlineCompletionGrayTextElement(cacheValue))
                return@channelFlow
            }

            val progress = CompletionProgressNotifier.begin(
                project,
                CodeGPTBundle.get("requestProgress.codeCompletion")
            )
            try {
                val eventListener = CodeCompletionEventListener(request.editor, this)
                val infillRequest = InfillRequestUtil.buildInfillRequest(request)
                if (!isCurrentCommentRequest(request, stamp)) return@channelFlow
                val call = service<CodeCompletionService>().getCodeCompletionAsync(
                    infillRequest,
                    eventListener,
                    eventListener.requestVersion
                )
                val cancelSuggestion = CancellableRequest {
                    channel.close()
                    call.cancel()
                }
                currentCallRef.getAndSet(cancelSuggestion)?.cancel()
                try {
                    awaitClose()
                } finally {
                    currentCallRef.compareAndSet(cancelSuggestion, null)
                    call.cancel()
                }
            } finally {
                progress.close()
            }
        })
    }

    private fun tryFindCache(request: InlineCompletionRequest): String? {
        val editor = request.editor
        val project = editor.project ?: return null
        return project.service<CodeCompletionCacheService>().getCache(editor)
    }

    override suspend fun getDebounceDelay(request: InlineCompletionRequest): Duration {
        val debounceMs = CompletionTracker.calcDebounceTime(request.editor)
        CompletionTracker.updateLastCompletionRequestTime(request.editor)
        return debounceMs.toDuration(DurationUnit.MILLISECONDS)
    }

    override fun isEnabled(event: InlineCompletionEvent): Boolean {
        return isCommentTyping(event) && service<CodeCompletionService>().isCodeCompletionsEnabled()
    }

    private fun isCurrentCommentRequest(request: InlineCompletionRequest, stamp: Long): Boolean = runReadAction {
        val editor = request.editor
        !editor.isDisposed && !editor.selectionModel.hasSelection() &&
            editor.document.modificationStamp == stamp && editor.caretModel.offset == request.endOffset &&
            isEnabled(request.event)
    }

    private fun isCommentTyping(event: InlineCompletionEvent): Boolean {
        if (event !is InlineCompletionEvent.DocumentChange ||
            ConfigurationSettings.getState().codeCompletionSettings.inlineHelpMode != InlineHelpTrigger.LINE_COMMENTS
        ) return false

        val editor = event.editor
        val typed = event.typing.typed
        if (editor.isDisposed || editor.isViewer || editor.editorKind != EditorKind.MAIN_EDITOR ||
            editor.document.isInBulkUpdate ||
            typed.isBlank() || '\n' in typed || '\r' in typed
        ) return false

        return runReadAction {
            standaloneLineCommentIndent(editor, event.typing.range.endOffset, requireContent = true) != null
        }
    }
}
