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
        val ide = setOf(AgentOperation.IDE_INSPECT, AgentOperation.IDE_NAVIGATE, AgentOperation.BREAKPOINT,
            AgentOperation.REFACTOR, AgentOperation.LAUNCH, AgentOperation.DEBUG, AgentOperation.EVALUATE,
            AgentOperation.VCS_INSPECT, AgentOperation.VCS_SHARE, AgentOperation.VCS_CHANGE)
        fun permissions(operations: Collection<AgentOperation>, note: String): JComponent {
            val rows = FormBuilder.createFormBuilder().setVerticalGap(5)
            operations.forEach { op ->
                val input = inputs.getValue(op)
                input.accessibleContext.accessibleName = op.label
                rows.addLabeledComponent(op.label, input)
            }
            rows.addComponent(JBLabel("<html>$note</html>").apply {
                foreground = com.intellij.util.ui.UIUtil.getContextHelpForeground()
            })
            return rows.addComponentFillVertically(JPanel(), 0).panel.apply {
                border = com.intellij.util.ui.JBUI.Borders.empty(8)
            }
        }
        val tabs = com.intellij.ui.components.JBTabbedPane().apply {
            addTab("IntelliJ", com.intellij.icons.AllIcons.Actions.StartDebugger,
                permissions(ide, "Enable IDE tools in Workflows for this trusted project.<br>" +
                    "Review VCS changes, diff sharing and debugger actions individually."))
            addTab("Agent and subagents", ee.carlrobert.codegpt.ui.PilotIcon.AGENT,
                permissions(inputs.keys - ide, "Automatic edits can replace files without asking again.<br>" +
                    "Project restrictions apply. PRs and comments always require approval."))
        }
        form.addComponent(tabs)
        reset()
        return form.addComponentFillVertically(JPanel(), 0).panel.apply {
            border = com.intellij.util.ui.JBUI.Borders.empty(8)
        }
    }

    override fun isModified() = inputs.any { (op, input) -> input.selectedItem != preferences.choice(op) }

    override fun apply() {
        preferences.save(inputs.mapValues { it.value.selectedItem as AgentChoice })
    }

    override fun reset() {
        inputs.forEach { (op, input) -> input.selectedItem = preferences.choice(op) }
    }
}
