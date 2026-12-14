package ee.carlrobert.codegpt.settings.prompts

import ai.koog.prompt.message.Message as KoogMessage
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.application.runWriteAction
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.util.io.FileUtil
import com.intellij.openapi.util.text.StringUtil
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.UIUtil
import ee.carlrobert.codegpt.actions.editor.EditorActionsUtil
import ee.carlrobert.codegpt.completions.ChatCompletionParameters
import ee.carlrobert.codegpt.completions.CompletionRequestFactory
import ee.carlrobert.codegpt.completions.ConversationType
import ee.carlrobert.codegpt.conversations.Conversation
import ee.carlrobert.codegpt.conversations.message.Message
import ee.carlrobert.codegpt.settings.prompts.form.PromptDetailsTreeNode
import ee.carlrobert.codegpt.settings.prompts.form.PromptsFileProvider
import ee.carlrobert.codegpt.settings.service.ServiceType
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import java.awt.Component
import javax.swing.AbstractButton
import javax.swing.JCheckBox
import javax.swing.JComponent
import javax.swing.JTree
import javax.swing.SwingUtilities
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.TreePath

class PromptsConfigurableTest : BasePlatformTestCase() {

    private val defaultLanguageInstruction =
        "Reply in English unless the user explicitly asks for another language. Preserve code identifiers verbatim."

    private val settings: PromptsSettings
        get() = service()

    fun testCorePromptEditsSurviveNavigationAndReachReviewRequest() = withSettings { form, panel ->
        select(panel, "Review Changes")
        val saved = visibleEditor(panel).document.text
        val draft = "Review the synthetic diff and report its boundary."
        edit(panel, draft)
        select(panel, "Auto Apply")
        select(panel, "Review Changes")
        assertThat(visibleEditor(panel).document.text).isEqualTo(draft)
        assertThat(form.isModified).isTrue()
        assertThat(settings.state.coreActions.reviewChanges.instructions).isNotEqualTo(draft)

        form.apply()
        assertThat(form.isModified).isFalse()
        assertThat(requestSystemPrompt(ConversationType.REVIEW_CHANGES)).isEqualTo("$defaultLanguageInstruction\n\n$draft")

        edit(panel, "Discard this prompt draft.")
        val discardedEditor = visibleEditor(panel)
        form.reset()
        assertThat(discardedEditor.isDisposed).isTrue()
        select(panel, "Review Changes")
        assertThat(visibleEditor(panel).document.text).isEqualTo(draft)
        assertThat(form.isModified).isFalse()

        UIUtil.uiTraverser(panel).filter(ActionLink::class.java)
            .single { it.text == "Revert to default" && isVisibleWithin(it, panel) }.doClick(0)
        assertThat(visibleEditor(panel).document.text).isEqualTo(saved)
        form.apply()
        assertThat(form.isModified).isFalse()
    }

    fun testChatActionEditsRefreshTheRegisteredEditorAction() = withSettings { form, panel ->
        select(panel, "Explain")
        val template = "Use the synthetic review rubric for {SELECTION}."
        edit(panel, template)
        UIUtil.uiTraverser(panel).filter(JBTextField::class.java)
            .single { isVisibleWithin(it, panel) }.text = "Fixture Explain"
        assertThat(form.isModified).isTrue()
        form.apply()
        assertThat(settings.state.chatActions.prompts.single { it.code == "EXPLAIN" }.instructions).isEqualTo(template)
        val group = ActionManager.getInstance().getAction("CodeGPT.MyEditorActionsGroup") as DefaultActionGroup
        assertThat(group.getChildren(null).map { it.templateText }).contains("Fixture Explain")
        assertThat(form.isModified).isFalse()
    }

    fun testNewChatChoiceIsSharedAndOnlySavedOnApply() = withSettings { form, panel ->
        select(panel, "Refactor")
        select(panel, "Explain")
        newChatCheckBox(panel).doClick(0)
        assertThat(form.isModified).isTrue()
        assertThat(settings.state.chatActions.startInNewWindow).isFalse()
        select(panel, "Refactor")
        assertThat(newChatCheckBox(panel).isSelected).isTrue()

        form.reset()
        select(panel, "Explain")
        assertThat(newChatCheckBox(panel).isSelected).isFalse()
        assertThat(form.isModified).isFalse()

        newChatCheckBox(panel).doClick(0)
        form.apply()
        assertThat(settings.state.chatActions.startInNewWindow).isTrue()
        assertThat(form.isModified).isFalse()
    }

    fun testSelectedPersonaAndDisableChoiceReachChatRequest() = withSettings { form, panel ->
        select(panel, "Rubber Duck")
        val instructions = "Use the synthetic persona guidance."
        edit(panel, instructions)
        click(panel, "Set as Default")
        assertThat(form.isModified).isTrue()
        form.apply()
        assertThat(settings.state.personas.selectedPersona.name).isEqualTo("Rubber Duck")
        assertThat(requestSystemPrompt(ConversationType.DEFAULT)).contains(instructions)

        select(panel, "Rubber Duck")
        click(panel, "Disable persona")
        form.apply()
        assertThat(settings.state.personas.selectedPersona.disabled).isTrue()
        assertThat(requestSystemPrompt(ConversationType.DEFAULT)).isEqualTo(defaultLanguageInstruction)
    }

    fun testPromptJsonRoundTripPreservesInstructionsAndPreferences() {
        val state = PromptsSettingsState().apply {
            coreActions.reviewChanges.instructions = "First line\r\nSecond line"
            chatActions.prompts.first().instructions = "Check {SELECTION} exactly."
            chatActions.startInNewWindow = true
            personas.selectedPersona = personas.prompts.last().apply {
                disabled = true
                instructions = "Synthetic persona."
            }
        }
        val file = FileUtil.createTempFile("intrapilot-prompts", ".json", true)
        val provider = PromptsFileProvider()
        runBlocking { provider.writePrompts(file.path, state) }
        val restored = provider.readFromFile(file.path)
        assertThat(restored.coreActions.reviewChanges.instructions).isEqualTo(state.coreActions.reviewChanges.instructions)
        assertThat(restored.chatActions.prompts.first().instructions).isEqualTo("Check {SELECTION} exactly.")
        assertThat(restored.chatActions.startInNewWindow).isTrue()
        assertThat(restored.personas.selectedPersona.instructions).isEqualTo("Synthetic persona.")
        assertThat(restored.personas.selectedPersona.disabled).isTrue()
    }

    fun testSettingsReleasesPromptEditorsWhenClosed() = withSettings { form, panel ->
        select(panel, "Explain")
        val editor = visibleEditor(panel)
        form.disposeUIResources()
        assertThat(editor.isDisposed).isTrue()
    }

    private fun requestSystemPrompt(type: ConversationType): String? {
        val params = ChatCompletionParameters.builder(project, Conversation(), Message("Synthetic request"))
            .conversationType(type).build()
        return CompletionRequestFactory.getFactory(ServiceType.CUSTOM_OPENAI)
            .createChatCompletionPrompt(params).messages.filterIsInstance<KoogMessage.System>()
            .singleOrNull()?.content
    }

    private fun select(panel: JComponent, name: String) {
        val tree = checkNotNull(UIUtil.uiTraverser(panel).filter(JTree::class.java).single())
        val root = tree.model.root as DefaultMutableTreeNode
        val node = root.depthFirstEnumeration().asSequence().filterIsInstance<PromptDetailsTreeNode>()
            .single { it.details.name == name }
        tree.selectionPath = TreePath(node.path)
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
    }

    private fun edit(panel: JComponent, text: String) {
        runWriteAction { visibleEditor(panel).document.setText(StringUtil.convertLineSeparators(text)) }
    }

    private fun newChatCheckBox(panel: JComponent): JCheckBox =
        UIUtil.uiTraverser(panel).filter(JCheckBox::class.java)
            .single { it.text == "Start in a new chat window" && isVisibleWithin(it, panel) }

    private fun click(panel: JComponent, label: String) {
        UIUtil.uiTraverser(panel).filter(AbstractButton::class.java)
            .single { it.text == label && isVisibleWithin(it, panel) }.doClick(0)
    }

    private fun visibleEditor(panel: JComponent): Editor = EditorFactory.getInstance().allEditors
        .single { isVisibleWithin(it.component, panel) }

    private fun isVisibleWithin(component: Component, panel: JComponent): Boolean =
        SwingUtilities.isDescendingFrom(component, panel) &&
            generateSequence(component) { it.parent }.takeWhile { it !== panel }.all { it.isVisible }

    private fun withSettings(test: (PromptsConfigurable, JComponent) -> Unit) {
        val original = settings.state
        val editorFactory = EditorFactory.getInstance()
        val existingEditors = editorFactory.allEditors.toSet()
        val form = PromptsConfigurable()
        settings.loadState(PromptsSettingsState())
        try {
            val panel = form.createComponent()
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            test(form, panel)
        } finally {
            form.disposeUIResources()
            editorFactory.allEditors.filterNot { it in existingEditors }.forEach(editorFactory::releaseEditor)
            settings.loadState(original)
            EditorActionsUtil.refreshActions()
        }
    }
}
