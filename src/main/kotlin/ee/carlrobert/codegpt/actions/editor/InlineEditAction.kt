// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.actions.editor

import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.application.runInEdt
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorKind
import com.intellij.openapi.project.Project
import ee.carlrobert.codegpt.Icons
import ee.carlrobert.codegpt.agent.tools.ModelFileAccess
import ee.carlrobert.codegpt.inlineedit.InlineEditInlay
import ee.carlrobert.codegpt.settings.configuration.ConfigurationSettings
import ee.carlrobert.codegpt.settings.configuration.InlineHelpTrigger
import javax.swing.Icon

open class InlineEditAction(icon: Icon) : BaseEditorAction(icon) {
    override fun actionPerformed(project: Project, editor: Editor, selectedText: String) {
        runInEdt {
            editor.getUserData(InlineEditInlay.INLAY_KEY)?.dispose()

            InlineEditInlay(editor).show()
        }
    }
}

class InlineEditFloatingMenuAction : InlineEditAction(Icons.DefaultSmall) {
    override fun update(event: AnActionEvent) {
        event.presentation.isEnabledAndVisible = event.project != null &&
            isAvailable(event.getData(CommonDataKeys.EDITOR))
    }

    override fun actionPerformed(project: Project, editor: Editor, selectedText: String) {
        if (isAvailable(editor) && selectedText.isNotBlank() && ModelFileAccess.isAllowed(editor.virtualFile)) {
            super.actionPerformed(project, editor, selectedText)
        }
    }

    private fun isAvailable(editor: Editor?): Boolean =
        editor != null && !editor.isDisposed && !editor.isViewer && editor.editorKind == EditorKind.MAIN_EDITOR &&
            editor.selectionModel.hasSelection() &&
            ConfigurationSettings.getState().codeCompletionSettings.inlineHelpTrigger == InlineHelpTrigger.SELECTION_TOOLBAR
}

class InlineEditContextMenuAction : InlineEditAction(Icons.Sparkle)
