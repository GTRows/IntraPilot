// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.codecompletions

import ee.carlrobert.codegpt.agent.tools.ModelFileAccess
import ee.carlrobert.codegpt.agent.clients.HttpClientProvider
import com.intellij.codeInsight.inline.completion.elements.InlineCompletionElement
import com.intellij.codeInsight.inline.completion.elements.InlineCompletionGrayTextElement
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.runInEdt
import com.intellij.openapi.application.runReadAction
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.util.TextRange
import ee.carlrobert.codegpt.completions.CompletionError
import ee.carlrobert.codegpt.completions.CompletionStreamEventListener
import ee.carlrobert.codegpt.ui.OverlayUtil.showNotification
import kotlinx.coroutines.channels.ProducerScope
import java.util.concurrent.atomic.AtomicBoolean

class CodeCompletionEventListener(
    private val editor: Editor,
    private val channel: ProducerScope<InlineCompletionElement>,
) : CompletionStreamEventListener {

    companion object {
        private val logger = thisLogger()
    }

    init { ModelFileAccess.requireAllowed(editor.document) }
    private val targetFile = com.intellij.openapi.fileEditor.FileDocumentManager.getInstance().getFile(editor.document)
    private val targetPath = targetFile?.path
    private val cancelled = AtomicBoolean(false)
    private val documentStamp = editor.document.modificationStamp
    private val cursorOffset = runReadAction { editor.caretModel.offset }
    private val prefix = editor.document.getText(TextRange(0, cursorOffset))
    private val suffix =
        editor.document.getText(TextRange(cursorOffset, editor.document.textLength))
    private val cache = editor.project?.service<CodeCompletionCacheService>()
    private val completionService = service<CodeCompletionService>()
    internal val requestVersion = completionService.editorRequestVersion()
    private val modelConfigurationVersion = HttpClientProvider.configurationVersion()

    override fun onOpen() = Unit

    override fun onMessage(message: String) = Unit

    override fun onComplete(messageBuilder: StringBuilder) {
        if (cancelled.get() || messageBuilder.isEmpty()) {
            channel.close()
            return
        }

        val finalResult = runReadAction {
            if (isCurrentPosition()) CodeCompletionFormatter(editor).format(messageBuilder.toString()) else ""
        }
        if (finalResult.isEmpty()) {
            channel.close()
            return
        }
        runInEdt {
            try {
                if (!runReadAction { isCurrentPosition() }) return@runInEdt
                val file = com.intellij.openapi.fileEditor.FileDocumentManager.getInstance().getFile(editor.document)
                if (file != targetFile || file?.path != targetPath || !ModelFileAccess.isAllowed(file)) {
                    cache?.clear()
                    return@runInEdt
                }
                if (channel.trySend(InlineCompletionGrayTextElement(finalResult)).isSuccess) {
                    cache?.setCache(editor, prefix, suffix, finalResult)
                }
            } finally {
                channel.close()
            }
        }
    }

    private fun isCurrentPosition(): Boolean =
        !cancelled.get() && !editor.isDisposed &&
            completionService.isCurrentEditorRequest(requestVersion) &&
            modelConfigurationVersion == HttpClientProvider.configurationVersion() &&
            editor.document.modificationStamp == documentStamp && editor.caretModel.offset == cursorOffset

    override fun onCancelled(messageBuilder: StringBuilder) {
        cancelled.set(true)
        channel.close()
    }

    override fun onError(error: CompletionError, ex: Throwable) {
        try {
            if (ex.message != "Canceled") {
                showNotification(error.message, NotificationType.ERROR)
                logger.error("Internal code completion failed")
            }
        } finally {
            channel.close()
        }
    }
}
