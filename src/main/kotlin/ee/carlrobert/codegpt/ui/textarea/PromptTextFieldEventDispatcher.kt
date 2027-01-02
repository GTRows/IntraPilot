// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.ui.textarea

import com.intellij.ide.IdeEventQueue
import com.intellij.openapi.application.runUndoTransparentWriteAction
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.ui.ComponentUtil.findParentByCondition
import java.awt.AWTEvent
import java.awt.Component
import java.awt.KeyboardFocusManager
import java.awt.datatransfer.DataFlavor
import java.awt.event.KeyEvent
import java.awt.event.MouseEvent
import java.util.*

internal class PromptTextFieldEventDispatcher(
    private val dispatcherId: UUID,
    private val onBackSpace: () -> Unit,
    private val slashMenu: SlashCommandMenu?,
    private val onEnter: (KeyEvent) -> Unit
) : IdeEventQueue.EventDispatcher {

    override fun dispatch(e: AWTEvent): Boolean {
        if (e !is KeyEvent && e !is MouseEvent) return false
        val field = findParent()
        if (field is PromptTextField) {
            if (e is KeyEvent) {
                if (e.id == KeyEvent.KEY_PRESSED) {
                    if (slashMenu?.handleKey(e) == true) return true
                    when (e.keyCode) {
                        KeyEvent.VK_BACK_SPACE -> {
                            if (!handleBackspace(e)) {
                                onBackSpace()
                            }
                        }

                        KeyEvent.VK_DELETE -> handleDelete(e)
                        KeyEvent.VK_A -> if (e.isControlDown || e.isMetaDown) handleSelectAll(e)
                        KeyEvent.VK_V -> {
                            if (e.isControlDown || e.isMetaDown) {
                                if (handlePaste(e)) {
                                    return true
                                }
                            }
                        }

                        KeyEvent.VK_UP, KeyEvent.VK_DOWN -> field.handleHistoryKey(e)
                        KeyEvent.VK_ENTER -> onEnter(e)
                    }
                }

                return e.isConsumed
            }
        }
        return false
    }

    private fun findParent(): Component? {
        return findParentByCondition(KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner) { component ->
            component is PromptTextField && component.dispatcherId == dispatcherId
        }
    }

    private fun handleSelectAll(e: KeyEvent) {
        val parent = findParent()
        if (parent is PromptTextField) {
            parent.editor?.let { editor ->
                editor.selectionModel.setSelection(0, editor.document.textLength)
                e.consume()
            }
        }
    }

    private fun handleDelete(e: KeyEvent) {
        val parent = findParent()
        if (parent is PromptTextField) {
            parent.editor?.let { editor ->
                if (parent.handlePlaceholderDelete(isBackspace = false)) {
                    e.consume()
                    return
                }
                runUndoTransparentWriteAction {
                    val document = editor.document
                    val caretModel = editor.caretModel
                    val selectionModel = editor.selectionModel

                    if (selectionModel.hasSelection()) {
                        document.deleteString(
                            selectionModel.selectionStart,
                            selectionModel.selectionEnd
                        )
                    } else {
                        val offset = caretModel.offset
                        if (offset < document.textLength) {
                            document.deleteString(offset, offset + 1)
                        }
                    }
                }
                e.consume()
            }
        }
    }

    private fun handlePaste(e: KeyEvent): Boolean {
        val parent = findParent()
        if (parent is PromptTextField) {
            val clipText: String? = try {
                CopyPasteManager.getInstance().getContents(DataFlavor.stringFlavor) as? String
            } catch (_: Exception) {
                null
            }
            if (clipText.isNullOrEmpty()) return false
            parent.insertPlaceholderFor(clipText)
            e.consume()
            return true
        }
        return false
    }

    private fun handleBackspace(e: KeyEvent): Boolean {
        val parent = findParent()
        if (parent is PromptTextField) {
            parent.editor?.let { editor ->
                if (parent.handlePlaceholderDelete(isBackspace = true)) {
                    e.consume()
                    return true
                }
                val selectionModel = editor.selectionModel
                if (selectionModel.hasSelection()) {
                    runUndoTransparentWriteAction {
                        editor.document.deleteString(
                            selectionModel.selectionStart,
                            selectionModel.selectionEnd
                        )
                    }
                    e.consume()
                    return true
                } else if (e.isControlDown || e.isMetaDown) {
                    runUndoTransparentWriteAction {
                        val document = editor.document
                        val caretModel = editor.caretModel
                        val offset = caretModel.offset
                        if (offset > 0) {
                            val text = document.text
                            var wordStart = offset - 1

                            while (wordStart > 0 && Character.isWhitespace(text[wordStart])) {
                                wordStart--
                            }

                            while (wordStart > 0 && !Character.isWhitespace(text[wordStart - 1])) {
                                wordStart--
                            }

                            document.deleteString(wordStart, offset)
                        }
                    }
                    e.consume()
                    return true
                }
            }
        }
        return false
    }
}
