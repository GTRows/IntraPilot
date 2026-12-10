// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.inlineedit

import com.intellij.openapi.application.runInEdt
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import ee.carlrobert.codegpt.CodeGPTBundle
import ee.carlrobert.codegpt.codecompletions.CompletionProgressNotifier
import ee.carlrobert.codegpt.completions.ChatCompletionParameters
import ee.carlrobert.codegpt.completions.ChatError
import ee.carlrobert.codegpt.completions.CompletionResponseEventListener
import ee.carlrobert.codegpt.ui.OverlayUtil

class InlineAskResponseListener(
    private val project: Project,
    private val inlay: InlineEditInlay,
    private val isCurrentRequest: () -> Boolean,
) : CompletionResponseEventListener {

    private val logger = Logger.getInstance(InlineAskResponseListener::class.java)
    private val builder = StringBuilder()

    override fun handleMessage(message: String) {
        if (!isCurrentRequest()) return
        val firstResponse = builder.isEmpty() && message.isNotEmpty()
        builder.append(message)
        val response = builder.toString()
        runInEdt {
            if (!isCurrentRequest()) return@runInEdt
            if (firstResponse) {
                inlay.setThinkingVisible(true, CodeGPTBundle.get("requestProgress.generating"))
            }
            inlay.updateAskResponseStream(message)
            inlay.setAskLastAssistantResponse(response)
        }
    }

    override fun handleCompleted(fullMessage: String, callParameters: ChatCompletionParameters) {
        try {
            runInEdt {
                if (!isCurrentRequest()) return@runInEdt
                inlay.onCompletionFinished()
                inlay.setAskLastAssistantResponse(fullMessage)
                inlay.updateApplyVisibilityAfterComplete(fullMessage)
                CompletionProgressNotifier.update(project, false)
            }
        } catch (e: Exception) {
            logger.warn("Inline Ask completion finalize failed", e)
        }
    }

    override fun handleError(error: ChatError, ex: Throwable) {
        runInEdt {
            if (!isCurrentRequest()) return@runInEdt
            inlay.onCompletionFinished()
            CompletionProgressNotifier.update(project, false)
            val message = error.message.ifBlank { ex.message ?: "Something went wrong" }
            OverlayUtil.showNotification(message)
        }
    }
}
