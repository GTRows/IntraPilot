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
