// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.settings.agents

import com.intellij.openapi.options.Configurable
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.ui.components.JBLabel
import javax.swing.JButton
import java.awt.FlowLayout
import com.intellij.ui.TitledSeparator
import com.intellij.util.ui.FormBuilder
import ee.carlrobert.codegpt.CodeGPTBundle
import ee.carlrobert.codegpt.settings.SettingsNavigation
import ee.carlrobert.codegpt.settings.hooks.HooksConfigurable
import ee.carlrobert.codegpt.settings.skills.SkillsConfigurable
import javax.swing.JComponent
import javax.swing.JPanel

class AgentConfigurable(project: Project) : Configurable {
    private val preferences = AgentPreferences(project)
    private val inputs = AgentOperation.entries.associateWith { op ->
        ComboBox(AgentChoice.entries.filter { op.reusable || it != AgentChoice.ALLOW }.toTypedArray())
    }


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
        form.addComponent(TitledSeparator("Tool permissions for this project"))
        val presets = JPanel(FlowLayout(FlowLayout.LEFT, 5, 0))
        fun preset(title: String, select: (AgentOperation) -> AgentChoice) {
            presets.add(JButton(title).apply {
                addActionListener { inputs.forEach { (op, input) -> input.selectedItem = select(op) } }
            })
        }
        preset("Defaults") { it.default }
        preset("Ask all") { AgentChoice.ASK }
        preset("Allow all eligible") { if (it.reusable) AgentChoice.ALLOW else AgentChoice.ASK }
        preset("Deny all") { AgentChoice.DENY }
        form.addComponent(presets)
        inputs.forEach { (op, input) ->
            input.accessibleContext.accessibleName = op.label
            form.addLabeledComponent(op.label, input)
        }
        form.addComponent(JBLabel("<html>Applies to Agent and its subagents in this project. Automatic edits can replace file contents without another prompt.<br>Only trusted projects can reuse approvals. Project restrictions still apply. PRs and comments always require confirmation.</html>"))
        reset()
        return form.addComponentFillVertically(JPanel(), 0).panel
    }

    override fun isModified() = inputs.any { (op, input) -> input.selectedItem != preferences.choice(op) }

    override fun apply() {
        preferences.save(inputs.mapValues { it.value.selectedItem as AgentChoice })
    }

    override fun reset() {
        inputs.forEach { (op, input) -> input.selectedItem = preferences.choice(op) }
    }
}
