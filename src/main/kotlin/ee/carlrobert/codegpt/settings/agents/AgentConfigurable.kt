// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.settings.agents

import com.intellij.openapi.options.Configurable
import com.intellij.ui.TitledSeparator
import com.intellij.util.ui.FormBuilder
import ee.carlrobert.codegpt.CodeGPTBundle
import ee.carlrobert.codegpt.settings.SettingsNavigation
import ee.carlrobert.codegpt.settings.hooks.HooksConfigurable
import ee.carlrobert.codegpt.settings.skills.SkillsConfigurable
import javax.swing.JComponent
import javax.swing.JPanel

class AgentConfigurable : Configurable {

    override fun getDisplayName(): String = CodeGPTBundle.get("settings.navigation.agent")

    override fun createComponent(): JComponent {
        val form = FormBuilder.createFormBuilder()
            .setVerticalGap(6)
            .addComponent(TitledSeparator(CodeGPTBundle.get("settings.agent.projectOptions")))
        SettingsNavigation.addPage(
            form, CodeGPTBundle.get("settings.navigation.subagents"),
            CodeGPTBundle.get("settings.agent.subagentsHelp"), SubagentsConfigurable::class.java
        )
        SettingsNavigation.addPage(
            form, CodeGPTBundle.get("settings.navigation.skills"),
            CodeGPTBundle.get("settings.agent.skillsHelp"), SkillsConfigurable::class.java
        )
        SettingsNavigation.addPage(
            form, CodeGPTBundle.get("settings.navigation.hooks"),
            CodeGPTBundle.get("settings.agent.hooksHelp"), HooksConfigurable::class.java
        )
        return form.addComponentFillVertically(JPanel(), 0).panel
    }

    override fun isModified(): Boolean = false

    override fun apply() {
    }

    override fun reset() {
    }
}
