// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.settings.prompts.form.details

import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.openapi.observable.properties.AtomicBooleanProperty
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBTextField
import com.intellij.ui.CardLayoutPanel
import com.intellij.ui.dsl.builder.Align
import com.intellij.ui.dsl.builder.panel
import com.intellij.ui.layout.ComponentPredicate
import com.intellij.util.ui.components.BorderLayoutPanel
import ee.carlrobert.codegpt.settings.prompts.ChatActionsState.Companion.DEFAULT_EXPLAIN_PROMPT
import ee.carlrobert.codegpt.settings.prompts.ChatActionsState.Companion.DEFAULT_FIND_BUGS_PROMPT
import ee.carlrobert.codegpt.settings.prompts.ChatActionsState.Companion.DEFAULT_OPTIMIZE_PROMPT
import ee.carlrobert.codegpt.settings.prompts.ChatActionsState.Companion.DEFAULT_REFACTOR_PROMPT
import ee.carlrobert.codegpt.settings.prompts.ChatActionsState.Companion.DEFAULT_WRITE_TESTS_PROMPT
import javax.swing.JPanel

class ChatActionsDetailsPanel(startInNewWindow: AtomicBooleanProperty) : PromptDetailsPanel {

    private val cardLayoutPanel =
        object : PromptEditorCards<ChatActionPromptDetails>() {
            override fun createEditor(details: ChatActionPromptDetails): AbstractEditorPromptPanel {
                val defaultInstructions = when (details.code) {
                    "FIND_BUGS" -> DEFAULT_FIND_BUGS_PROMPT
                    "WRITE_TESTS" -> DEFAULT_WRITE_TESTS_PROMPT
                    "EXPLAIN" -> DEFAULT_EXPLAIN_PROMPT
                    "REFACTOR" -> DEFAULT_REFACTOR_PROMPT
                    "OPTIMIZE" -> DEFAULT_OPTIMIZE_PROMPT
                    else -> null
                }

                return ChatActionEditorPanel(details, defaultInstructions, startInNewWindow)
            }
        }

    override fun getPanel(): CardLayoutPanel<*, *, *> = cardLayoutPanel

    override fun updateData(details: FormPromptDetails) {
        if (details !is ChatActionPromptDetails) {
            return
        }

        cardLayoutPanel.select(details, true)
    }

    override fun remove(details: FormPromptDetails) {
        if (details !is ChatActionPromptDetails) {
            return
        }

        cardLayoutPanel.getValue(details, false)?.let(cardLayoutPanel::remove)
    }

    private class ChatActionEditorPanel(
        private val details: ChatActionPromptDetails,
        private val defaultInstructions: String?,
        private val startInNewWindow: AtomicBooleanProperty,
    ) : AbstractEditorPromptPanel(details, listOf("{SELECTION}")) {

        private val nameField = JBTextField(details.name)
        private val startInNewChatCheckBox = JBCheckBox(
            "Start in a new chat window",
            startInNewWindow.get()
        ).apply {
            startInNewWindow.afterChange(this@ChatActionEditorPanel) { isSelected = it }
        }

        override fun getPanel(): JPanel = panel {
            row {
                cell(BorderLayoutPanel().addToTop(editor.component)).align(Align.FILL)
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
                    }, this@ChatActionEditorPanel)
                }

                override fun invoke(): Boolean {
                    if (defaultInstructions == null) {
                        return false
                    }
                    return defaultInstructions != editor.document.text
                }
            })
            row {
                cell(nameField)
                    .label("Action name:")
                    .align(Align.FILL)
                    .onChanged { details.name = it.text }
            }
            row {
                cell(startInNewChatCheckBox)
                    .comment(
                        "If not checked, the previous chat history will be sent along with each action",
                        60
                    )
                    .onChanged {
                        startInNewWindow.set(it.isSelected)
                    }
            }
        }
    }
}