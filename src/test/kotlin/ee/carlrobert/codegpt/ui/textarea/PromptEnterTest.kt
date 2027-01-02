package ee.carlrobert.codegpt.ui.textarea

import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUiKind
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.actionSystem.KeyboardShortcut
import com.intellij.openapi.actionSystem.ex.ActionUtil
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import ee.carlrobert.codegpt.settings.configuration.ConfigurationSettings
import ee.carlrobert.codegpt.settings.service.FeatureType
import ee.carlrobert.codegpt.ui.textarea.header.tag.TagManager
import java.awt.datatransfer.StringSelection
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import javax.swing.KeyStroke
import javax.swing.TransferHandler

class PromptEnterTest : BasePlatformTestCase() {
    fun testUnsupportedNextEditDoesNotClaimCtrlEnter() {
        val actions = ActionManager.getInstance()
        assertNull(actions.getAction("codegpt.triggerCompletion"))
        assertNotNull(actions.getAction("codegpt.acceptInlineEdit"))
        assertNotNull(actions.getAction("codegpt.acceptNextEdit"))
    }

    fun testBothComposersAcceptAndSerializeImagesOnlyInRequest() {
        for (feature in listOf(FeatureType.AGENT,FeatureType.CHAT)) {
            val field = PromptTextField(project,TagManager(),{},{},{},onSubmit = {},featureType = feature)
            field.setDisposedWith(field)
            try {
                val image = java.awt.image.BufferedImage(14,12,java.awt.image.BufferedImage.TYPE_INT_RGB)
                val flavor = java.awt.datatransfer.DataFlavor.imageFlavor
                val data = object : java.awt.datatransfer.Transferable {
                    override fun getTransferDataFlavors() = arrayOf(flavor)
                    override fun isDataFlavorSupported(f: java.awt.datatransfer.DataFlavor) = f == flavor
                    override fun getTransferData(f: java.awt.datatransfer.DataFlavor) = image
                }
                var count = 0
                field.onImage = {
                    val details = ComposerImage.clipboard(it)
                    val parts = ComposerImage.parts("inspect",details)
                    assertTrue(parts.last() is ai.koog.prompt.message.ContentPart.Image)
                    val encoded = java.util.Base64.getEncoder().encodeToString(details.data)
                    val message = ee.carlrobert.codegpt.agent.MessageWithContext("inspect").apply { this.image = details }
                    val json = kotlinx.serialization.json.Json.encodeToString(ee.carlrobert.codegpt.agent.MessageWithContext.serializer(),message)
                    assertFalse(json.contains(encoded))
                    assertFalse(json.contains("image"))
                    count++
                }
                val component = requireNotNull(field.getEditor(true)).contentComponent
                assertTrue(component.transferHandler.importData(TransferHandler.TransferSupport(component,data)))
                assertEquals(1,count)
                assertEquals("",field.getExpandedText())
            } finally { com.intellij.openapi.util.Disposer.dispose(field) }
        }
        assertTrue(runCatching {
            ComposerImage.clipboard(java.awt.image.BufferedImage(4097,1,java.awt.image.BufferedImage.TYPE_INT_RGB))
        }.isFailure)
        assertTrue(runCatching { ComposerImage.file(java.nio.file.Path.of("relative.png")) }.isFailure)
    }

    fun testChatImageSurvivesInternalRequestSerializationWithoutTransport() {
        val service = ee.carlrobert.codegpt.settings.service.custom.CustomServiceSettingsState()
        val endpoint = "https://fixture.invalid/v1/chat/completions"
        val id = requireNotNull(service.id)
        service.chatCompletionSettings.url = endpoint
        service.chatCompletionSettings.body["model"] = "fixture"
        service.imageInput = true
        val services = com.intellij.openapi.application.ApplicationManager.getApplication()
            .getService(ee.carlrobert.codegpt.settings.service.custom.CustomServicesSettings::class.java).state.services
        val approvals = com.intellij.openapi.application.ApplicationManager.getApplication()
            .getService(ee.carlrobert.codegpt.agent.clients.LocalModelConnections::class.java)
        val old = approvals.state.policies.toMutableMap()
        services.add(service)
        try {
            val bytes = ee.carlrobert.codegpt.agent.clients.ConnectionPolicy.localModelPolicy(
                id,endpoint,"fixture",{ null },{ listOf("10.20.30.40") })
            approvals.remember(id,bytes) {}
            val model = requireNotNull(ee.carlrobert.codegpt.settings.models.ModelSettings.getInstance()
                .getTabModelSelection(FeatureType.CHAT,id)).llmModel
            val image = ComposerImage.clipboard(java.awt.image.BufferedImage(3,5,java.awt.image.BufferedImage.TYPE_INT_RGB))
            val params = ee.carlrobert.codegpt.completions.ChatCompletionParameters
                .builder(project,ee.carlrobert.codegpt.conversations.Conversation(),
                    ee.carlrobert.codegpt.conversations.message.Message("Inspect image"))
                .tabModelSelectionId(id).imageDetails(image).build()
            val factory = ee.carlrobert.codegpt.completions.factory.CustomOpenAIRequestFactory()
            val request = factory.createChatCompletionPrompt(params)
            val client = ee.carlrobert.codegpt.agent.clients.CustomOpenAILLMClient.fromSettingsState(id,service.chatCompletionSettings)
            try {
                val convert = client.javaClass.superclass.declaredMethods.single { it.name == "convertPromptToMessages" }
                convert.isAccessible = true
                val messages = convert.invoke(client,request,model)
                val serialize = client.javaClass.declaredMethods.single { it.name == "serializeProviderChatRequest" }
                serialize.isAccessible = true
                val body = serialize.invoke(client,messages,model,null,null,request.params,false) as String
                val json = com.fasterxml.jackson.databind.ObjectMapper().readTree(body)
                val parts = json.path("messages").last().path("content")
                assertTrue(parts.any { it.path("text").asText().contains("Inspect image") })
                val data = parts.single { it.path("type").asText() == "image_url" }.path("image_url").path("url").asText()
                assertEquals("data:image/png;base64," + java.util.Base64.getEncoder().encodeToString(image.data),data)
            } finally { client.close() }
        } finally {
            services.remove(service)
            approvals.state.policies = old
        }
    }

    fun testChatSubmissionRemembersOnlyAcceptedTextInItsOwnPanel() {
        val owner = testRootDisposable
        val sent = mutableListOf<String>()
        fun panel(): UserInputPanel {
            val tags = TagManager()
            val repository = ee.carlrobert.codegpt.toolwindow.chat.structure.data.PsiStructureRepository(
                owner, project, tags, ee.carlrobert.codegpt.psistructure.PsiStructureProvider(),
                ee.carlrobert.codegpt.util.coroutines.CoroutineDispatchers())
            val tokens = ee.carlrobert.codegpt.toolwindow.chat.ui.textarea.TotalTokensPanel(
                ee.carlrobert.codegpt.conversations.Conversation(), null, owner, repository)
            return UserInputPanel(project, tokens, owner, FeatureType.CHAT, tags, { sent.add(it) }, {})
        }
        fun field(panel: UserInputPanel): PromptTextField {
            val field = panel.getPreferredFocusedComponent() as PromptTextField
            field.setDisposedWith(owner)
            requireNotNull(field.getEditor(true))
            return field
        }
        fun recall(field: PromptTextField): Boolean {
            val key = KeyEvent(requireNotNull(field.editor).contentComponent, KeyEvent.KEY_PRESSED, 1L,
                0, KeyEvent.VK_UP, KeyEvent.CHAR_UNDEFINED)
            field.handleHistoryKey(key)
            return key.isConsumed
        }
        val input = panel()
        val first = field(input)
        input.setSubmitEnabled(true)
        input.submitEditedPrompt("first message")
        assertEquals("", first.text)
        assertFalse(recall(field(panel())))
        input.setSubmitEnabled(false)
        input.submitEditedPrompt("unsent")
        assertFalse(recall(first))
        assertEquals("unsent", first.text)
        input.clearText()
        assertTrue(recall(first))
        assertEquals("first message", first.text)
        assertEquals(listOf("first message"), sent)
    }

    fun testFirstChatPromptMovesToNewTabOnly() {
        var initial: ee.carlrobert.codegpt.toolwindow.ToolWindowInitialState? = null
        val landing = ee.carlrobert.codegpt.toolwindow.chat.ChatLandingPanel(project) { _, _, state, _ ->
            initial = state
        }
        fun input(component: javax.swing.JComponent) = com.intellij.util.ui.UIUtil.uiTraverser(component)
            .filter(UserInputPanel::class.java).toList().single()
        fun recall(panel: UserInputPanel): String {
            val field = panel.getPreferredFocusedComponent() as PromptTextField
            if (field.editor == null) field.setDisposedWith(testRootDisposable)
            val editor = requireNotNull(field.getEditor(true))
            field.handleHistoryKey(KeyEvent(editor.contentComponent, KeyEvent.KEY_PRESSED, 1L,
                0, KeyEvent.VK_UP, KeyEvent.CHAR_UNDEFINED))
            return field.getExpandedText()
        }
        try {
            val composer = input(landing)
            assertEquals("", recall(composer))
            composer.setSubmitEnabled(true)
            composer.submitEditedPrompt("initial request")
            val deadline = System.nanoTime() + 5_000_000_000L
            while (initial == null && System.nanoTime() < deadline) {
                com.intellij.testFramework.PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
                if (initial == null) Thread.sleep(10)
            }
            val state = requireNotNull(initial)
            assertEquals("", recall(composer))
            val tab = ee.carlrobert.codegpt.toolwindow.chat.ChatToolWindowTabPanel(project, state)
            try {
                tab.restoreDraftState(state)
                assertEquals("initial request", recall(input(tab.content)))
            } finally {
                Disposer.dispose(tab)
            }
        } finally {
            Disposer.dispose(landing)
            initial?.let {
                ee.carlrobert.codegpt.conversations.ConversationService.getInstance().deleteConversation(it.conversation)
            }
        }
    }

    fun testAgentPromptHistory() = checkHistory(FeatureType.AGENT)

    fun testChatPromptHistory() = checkHistory(FeatureType.CHAT)

    private fun checkHistory(feature: FeatureType) {
        val field = PromptTextField(project, TagManager(), {}, {}, {}, onSubmit = { fail("Unexpected send") },
            featureType = feature)
        field.setDisposedWith(field)
        try {
            val editor = requireNotNull(field.getEditor(true))
            fun arrow(code: Int, expected: Boolean = true) {
                val key = KeyEvent(editor.contentComponent, KeyEvent.KEY_PRESSED, 1L, 0, code, KeyEvent.CHAR_UNDEFINED)
                val shortcut = KeyboardShortcut(KeyStroke.getKeyStrokeForEvent(key), null)
                val action = ActionUtil.getActions(field).single { shortcut in it.shortcutSet.shortcuts }
                val event = AnActionEvent.createEvent(action, DataContext.EMPTY_CONTEXT,
                    action.templatePresentation.clone(), "Test", ActionUiKind.NONE, key)
                action.update(event)
                assertEquals(expected, event.presentation.isEnabled)
                if (expected) action.actionPerformed(event)
                assertEquals(expected, key.isConsumed)
            }

            val up = KeyEvent.VK_UP
            val down = KeyEvent.VK_DOWN
            arrow(up, false)
            field.rememberPrompt("/help")
            val pasted = "sample line\r\n".repeat(40) + "end"
            field.insertPlaceholderFor(pasted)
            field.rememberPrompt(field.getExpandedText())
            field.clear()
            field.rememberPrompt(pasted)
            field.rememberPrompt(" ")
            arrow(down, false)
            arrow(up)
            assertEquals(pasted.replace("\r\n", "\n"), field.getExpandedText())
            assertEquals(field.document.textLength, editor.caretModel.offset)
            arrow(up)
            assertEquals("/help", field.text)
            assertFalse(requireNotNull(field.slashMenu).isVisible)
            arrow(up)
            assertEquals("/help", field.text)
            arrow(down)
            assertTrue(field.text.endsWith("end"))
            arrow(down)
            assertEquals("", field.text)
            arrow(down, false)
            val key = KeyEvent(editor.contentComponent, KeyEvent.KEY_PRESSED, 1L, InputEvent.SHIFT_DOWN_MASK,
                up, KeyEvent.CHAR_UNDEFINED)
            field.handleHistoryKey(key)
            assertFalse(key.isConsumed)
            assertEquals("", field.text)
            arrow(up)
            editor.caretModel.moveToOffset(2)
            arrow(up, false)
            editor.caretModel.moveToOffset(field.document.textLength)
            editor.selectionModel.setSelection(0, 2)
            arrow(down, false)
            editor.selectionModel.removeSelection()
            field.insertPlaceholderFor(" changed")
            arrow(up, false)
            arrow(down, false)
            assertTrue(field.getExpandedText().endsWith(" changed"))
            field.clear()
            field.text = " "
            arrow(up, false)
            field.clear()
            repeat(55) { field.rememberPrompt("prompt $it") }
            repeat(51) { arrow(up) }
            assertEquals("prompt 5", field.text)
        } finally {
            Disposer.dispose(field)
        }
    }

    fun testAgentEnterAfterPaste() = checkEnter(FeatureType.AGENT)

    fun testChatEnterAfterPaste() = checkEnter(FeatureType.CHAT)

    private fun checkEnter(feature: FeatureType) {
        val settings = ConfigurationSettings.getState().chatCompletionSettings
        val ctrl = settings.sendWithCtrlEnter
        val alt = settings.sendWithAltEnter
        val shift = settings.sendWithShiftEnter
        val sent = mutableListOf<String>()
        val field = PromptTextField(project, TagManager(), {}, {}, {}, onSubmit = { sent.add(it) },
            featureType = feature)
        field.setDisposedWith(field)
        try {
            fun paste(text: String) {
                val component = requireNotNull(field.getEditor(true)).contentComponent
                val transfer = TransferHandler.TransferSupport(component, StringSelection(text))
                assertTrue(component.transferHandler.importData(transfer))
                assertEquals(text, field.getExpandedText())
            }

            fun enter(modifiers: Int = 0) {
                val component = requireNotNull(field.editor).contentComponent
                val key = KeyEvent(component, KeyEvent.KEY_PRESSED, 1L, modifiers, KeyEvent.VK_ENTER, '\n')
                val shortcut = KeyboardShortcut(KeyStroke.getKeyStrokeForEvent(key), null)
                val action = ActionUtil.getActions(field).single { shortcut in it.shortcutSet.shortcuts }
                val event = AnActionEvent.createEvent(action, DataContext.EMPTY_CONTEXT,
                    action.templatePresentation.clone(), "Test", ActionUiKind.NONE, key)
                action.update(event)
                assertTrue(event.presentation.isEnabled)
                action.actionPerformed(event)
                assertTrue(key.isConsumed)
            }

            settings.sendWithCtrlEnter = false
            settings.sendWithAltEnter = false
            settings.sendWithShiftEnter = false
            paste("short")
            enter()
            assertEquals(listOf("short"), sent)
            assertEquals("short", field.getExpandedText())
            field.clear()
            val long = "sample line\n".repeat(40) + "end"
            paste(long)
            assertTrue(field.text.length < long.length)
            enter()
            assertEquals(listOf("short", long), sent)
            enter(InputEvent.CTRL_DOWN_MASK)
            assertEquals(long + "\n", field.getExpandedText())
            assertEquals(2, sent.size)
            field.clear()
            paste(long)
            enter(InputEvent.SHIFT_DOWN_MASK)
            assertEquals(long + "\n", field.getExpandedText())
            assertEquals(2, sent.size)

            for (mask in 1..7) {
                field.clear()
                sent.clear()
                settings.sendWithCtrlEnter = mask and 1 != 0
                settings.sendWithAltEnter = mask and 2 != 0
                settings.sendWithShiftEnter = mask and 4 != 0
                paste("combined")
                enter()
                assertTrue(sent.isEmpty())
                assertEquals("combined\n", field.getExpandedText())
                var modifiers = 0
                if (settings.sendWithCtrlEnter) modifiers = modifiers or InputEvent.CTRL_DOWN_MASK
                if (settings.sendWithAltEnter) modifiers = modifiers or InputEvent.ALT_DOWN_MASK
                if (settings.sendWithShiftEnter) modifiers = modifiers or InputEvent.SHIFT_DOWN_MASK
                enter(modifiers)
                assertEquals(listOf("combined\n"), sent)
            }
            field.setDocument(field.document)
            field.clear()
            sent.clear()
            paste(long)
            enter(InputEvent.CTRL_DOWN_MASK or InputEvent.ALT_DOWN_MASK or InputEvent.SHIFT_DOWN_MASK)
            assertEquals(listOf(long), sent)
        } finally {
            settings.sendWithCtrlEnter = ctrl
            settings.sendWithAltEnter = alt
            settings.sendWithShiftEnter = shift
            Disposer.dispose(field)
        }
    }
}
