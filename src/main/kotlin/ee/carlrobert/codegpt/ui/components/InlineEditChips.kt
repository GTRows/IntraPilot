// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.ui.components

import com.intellij.openapi.actionSystem.KeyboardShortcut
import com.intellij.openapi.keymap.KeymapManager
import com.intellij.openapi.keymap.KeymapUtil
import com.intellij.ui.JBColor
import ee.carlrobert.codegpt.CodeGPTBundle
import java.awt.Color

object InlineEditChips {

    val GREEN = JBColor(Color(0x00, 0x99, 0x00), Color(0x00, 0x99, 0x00))
    val RED = JBColor(Color(0xD0, 0x36, 0x36), Color(0xD0, 0x36, 0x36))
    val TEXT = JBColor(Color(0xDF, 0xE1, 0xE5), Color(0xDF, 0xE1, 0xE5))

    fun keyY(onClick: () -> Unit) = BadgeChip(
        currentShortcutLabel("CodeGPT.AcceptCurrentInlineEdit", CodeGPTBundle.get("ui.approval.accept")),
        GREEN, onClick, textColor = TEXT
    )

    fun keyN(onClick: () -> Unit) = BadgeChip(
        currentShortcutLabel("CodeGPT.RejectCurrentInlineEdit", CodeGPTBundle.get("ui.approval.reject")),
        RED, onClick, textColor = TEXT
    )

    private fun currentShortcutLabel(actionId: String, fallback: String): String {
        val shortcut = KeymapManager.getInstance().activeKeymap.getShortcuts(actionId)
            .filterIsInstance<KeyboardShortcut>().firstOrNull { it.secondKeyStroke == null }
        return if (shortcut == null) fallback else KeymapUtil.getShortcutText(shortcut)
    }

    fun acceptAll(onClick: () -> Unit) =
        BadgeChip(CodeGPTBundle.get("shared.acceptAll"), GREEN, onClick, textColor = TEXT)

    fun rejectAll(onClick: () -> Unit) =
        BadgeChip(CodeGPTBundle.get("shared.rejectAll"), RED, onClick, textColor = TEXT)
}
