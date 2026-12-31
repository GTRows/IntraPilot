// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.inlineedit

import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.KeyboardShortcut
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.keymap.KeymapManager
import com.intellij.openapi.project.Project
import java.awt.event.KeyEvent
import javax.swing.KeyStroke

class InlineEditKeyEventDispatcher(
    private val project: Project,
    private val editor: EditorEx,
    private val onAccept: () -> Unit,
    private val onReject: () -> Unit,
) : java.awt.KeyEventDispatcher, Disposable {

    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        if (e.isConsumed || editor.isDisposed || !editor.contentComponent.isFocusOwner) return false
        if (e.id != KeyEvent.KEY_PRESSED) return false

        val selected = FileEditorManager.getInstance(project).selectedTextEditor
        if (selected !== editor) return false

        val ks = KeyStroke.getKeyStrokeForEvent(e)
        val (acceptKeys, rejectKeys) = currentInlineEditKeystrokes()
        if (rejectKeys.contains(ks)) { onReject(); e.consume(); return true }
        if (acceptKeys.contains(ks)) { onAccept(); e.consume(); return true }
        return false
    }

    fun register(parent: Disposable) {
        val manager = java.awt.KeyboardFocusManager.getCurrentKeyboardFocusManager()
        manager.addKeyEventDispatcher(this)
        com.intellij.openapi.util.Disposer.register(parent) { manager.removeKeyEventDispatcher(this) }
    }

    override fun dispose() {
    }

    private fun currentInlineEditKeystrokes(): Pair<Set<KeyStroke>, Set<KeyStroke>> {
        val km = KeymapManager.getInstance().activeKeymap
        fun firstKeyStrokes(actionId: String): Set<KeyStroke> =
            km.getShortcuts(actionId)
                .filterIsInstance<KeyboardShortcut>()
                .filter { it.secondKeyStroke == null }
                .map { it.firstKeyStroke }
                .toSet()

        val accept = firstKeyStrokes("CodeGPT.AcceptCurrentInlineEdit")
        val reject = firstKeyStrokes("CodeGPT.RejectCurrentInlineEdit")
        return Pair(accept, reject)
    }
}
