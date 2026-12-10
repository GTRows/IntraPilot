// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.inlineedit.engine

import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.util.TextRange
import ee.carlrobert.codegpt.inlineedit.InlineEditInlay
import ee.carlrobert.codegpt.inlineedit.InlineEditSubmissionHandler

data class ApplyContext(
    val editor: EditorEx,
    val inlay: InlineEditInlay,
    val submissionHandler: InlineEditSubmissionHandler,
    val promptText: String,
    val lastAssistantResponse: String,
    val selectionRange: TextRange?
)

