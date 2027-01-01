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
