// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.settings.prompts.form.details

import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.ui.CardLayoutPanel
import com.intellij.ui.dsl.builder.Align
import com.intellij.ui.dsl.builder.panel
import com.intellij.ui.layout.ComponentPredicate
import com.intellij.util.ui.components.BorderLayoutPanel
import ee.carlrobert.codegpt.settings.prompts.CommitMessageTemplate
import ee.carlrobert.codegpt.settings.prompts.CoreActionsState.Companion.DEFAULT_AUTO_APPLY_PROMPT
import ee.carlrobert.codegpt.settings.prompts.CoreActionsState.Companion.DEFAULT_INLINE_EDIT_PROMPT
import ee.carlrobert.codegpt.settings.prompts.CoreActionsState.Companion.DEFAULT_FIX_COMPILE_ERRORS_PROMPT
import ee.carlrobert.codegpt.settings.prompts.CoreActionsState.Companion.DEFAULT_GENERATE_COMMIT_MESSAGE_PROMPT
import ee.carlrobert.codegpt.settings.prompts.CoreActionsState.Companion.DEFAULT_GENERATE_NAME_LOOKUPS_PROMPT
import ee.carlrobert.codegpt.settings.prompts.CoreActionsState.Companion.DEFAULT_REVIEW_CHANGES_PROMPT
import javax.swing.JPanel

class CoreActionsDetailsPanel : PromptDetailsPanel {

    private val cardLayoutPanel =
        object : PromptEditorCards<CoreActionPromptDetails>() {
            override fun createEditor(details: CoreActionPromptDetails) =
                when (details.code) {

                    "AUTO_APPLY" -> CoreActionEditorPanel(
                        details,
                        DEFAULT_AUTO_APPLY_PROMPT,
                        "Template used for the 'Auto Apply' feature."
                    )

                    "INLINE_EDIT" -> CoreActionEditorPanel(
                        details,
                        DEFAULT_INLINE_EDIT_PROMPT,
                        "Template used for the 'Inline Edit' feature in the main editor."
                    )

                    "REVIEW_CHANGES" -> CoreActionEditorPanel(
                        details,
                        DEFAULT_REVIEW_CHANGES_PROMPT,
                        "Template used for reviewing changes in the commit dialog."
                    )

                    "FIX_COMPILE_ERRORS" -> CoreActionEditorPanel(
                        details,
                        DEFAULT_FIX_COMPILE_ERRORS_PROMPT,
                        "Template used for resolving compile errors in the code."
                    )

                    "GENERATE_COMMIT_MESSAGE" -> CoreActionEditorPanel(
                        details,
                        DEFAULT_GENERATE_COMMIT_MESSAGE_PROMPT,
                        CommitMessageTemplate.getHtmlDescription(),
                        listOf("{BRANCH_NAME}", "{DATE_ISO_8601}")
                    )

                    "GENERATE_NAME_LOOKUPS" -> CoreActionEditorPanel(
                        details,
                        DEFAULT_GENERATE_NAME_LOOKUPS_PROMPT,
                        "Template used for generating suitable lookup names for a given method or function body."
                    )

                    else -> null
                }

        }

    override fun getPanel(): CardLayoutPanel<*, *, *> = cardLayoutPanel

    override fun updateData(details: FormPromptDetails) {
        if (details !is CoreActionPromptDetails || details.code.isNullOrEmpty()) {
            return
        }

        cardLayoutPanel.select(details, true)
    }

    override fun remove(details: FormPromptDetails) {
        TODO("Not implemented")
    }

    private class CoreActionEditorPanel(
        details: CoreActionPromptDetails,
        private val defaultInstructions: String,
        private val description: String,
        highlightedPlaceholders: List<String> = emptyList()
    ) : AbstractEditorPromptPanel(details, highlightedPlaceholders) {

        override fun getPanel(): JPanel = panel {
            row {
                cell(BorderLayoutPanel().addToTop(editor.component))
                    .align(Align.FILL)
                    .resizableColumn()
            }
            row {
                link("Revert to default") {
                    updateEditorText(defaultInstructions)
                }
            }.visibleIf(object : ComponentPredicate() {
                override fun addListener(listener: (Boolean) -> Unit) {
                    editor.document.addDocumentListener(object : DocumentListener {
                        override fun documentChanged(event: DocumentEvent) {
                            listener(invoke())
                        }
                    }, this@CoreActionEditorPanel)
                }

                override fun invoke(): Boolean = defaultInstructions != editor.document.text
            })
            row {
                comment(description, 96)
            }
        }
    }
}