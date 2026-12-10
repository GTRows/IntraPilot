// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.inlineedit.engine

import com.intellij.openapi.application.runInEdt
import com.intellij.openapi.components.service
import com.intellij.openapi.util.TextRange
import ee.carlrobert.codegpt.agent.tools.ModelFileAccess
import ee.carlrobert.codegpt.completions.CompletionService
import ee.carlrobert.codegpt.completions.InlineEditCompletionParameters
import ee.carlrobert.codegpt.inlineedit.InlineEditSearchReplaceListener

class SearchReplaceApplyStrategy : ApplyStrategy {
    override fun apply(ctx: ApplyContext) {
        val editor = ctx.editor
        val inlay = ctx.inlay
        if (!ModelFileAccess.isAllowed(editor.virtualFile)) return

        val range = ctx.selectionRange ?: TextRange(editor.selectionModel.selectionStart, editor.selectionModel.selectionEnd)
        val selectedText = if (range.isEmpty) null else editor.document.getText(range)
        val requestId = System.nanoTime()
        editor.putUserData(InlineEditSearchReplaceListener.REQUEST_ID_KEY, requestId)
        runInEdt { inlay.showApplyWaiting() }

        val file = editor.virtualFile
        val parameters = InlineEditCompletionParameters(
            selectedText,
            file?.path,
            file?.extension,
            editor.project?.basePath,
            null,
            null,
            ctx.submissionHandler.getSessionConversation(),
            null,
            null,
            editor.caretModel.offset
        )

        val listener = InlineEditSearchReplaceListener(
            editor,
            inlay.observableProperties,
            range,
            requestId,
            ctx.submissionHandler.getSessionConversation()
        )
        editor.putUserData(InlineEditSearchReplaceListener.LISTENER_KEY, listener)

        try {
            val request = service<CompletionService>().getInlineEditCompletion(parameters, listener)
            ctx.submissionHandler.trackRequest(requestId, request)
        } catch (_: Exception) {
            runInEdt {
                inlay.onCompletionFinished()
            }
        }
    }
}
