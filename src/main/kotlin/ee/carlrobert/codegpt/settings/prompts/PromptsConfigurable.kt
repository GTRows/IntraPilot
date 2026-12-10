// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.settings.prompts

import com.intellij.openapi.options.Configurable
import com.intellij.openapi.util.Disposer
import ee.carlrobert.codegpt.actions.editor.EditorActionsUtil
import ee.carlrobert.codegpt.settings.prompts.form.PromptsForm
import javax.swing.JComponent

class PromptsConfigurable : Configurable {

    private var component: PromptsForm? = null

    override fun getDisplayName(): String {
        return "IntraPilot: Prompts"
    }

    override fun createComponent(): JComponent {
        return PromptsForm().also { component = it }.createPanel()
    }

    override fun isModified(): Boolean {
        return component?.isModified() == true
    }

    override fun apply() {
        component?.applyChanges() ?: return
        EditorActionsUtil.refreshActions()
    }

    override fun reset() {
        component?.resetChanges()
    }

    override fun disposeUIResources() {
        component?.let(Disposer::dispose)
        component = null
    }
}