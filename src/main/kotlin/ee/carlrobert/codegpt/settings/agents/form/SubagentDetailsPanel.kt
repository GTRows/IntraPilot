// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.settings.agents.form

import ee.carlrobert.codegpt.CodeGPTBundle
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.application.runInEdt
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.ui.AnimatedIcon
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.ScrollPaneFactory
import com.intellij.ui.IdeBorderFactory
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.FormBuilder
import com.intellij.util.ui.JBUI
import ee.carlrobert.codegpt.agent.SubagentTool
import ee.carlrobert.codegpt.settings.agents.SubagentDefaults
import ee.carlrobert.codegpt.settings.service.ServiceType
import java.awt.BorderLayout
import java.awt.CardLayout
import java.awt.Component
import java.awt.Dimension
import javax.swing.JComponent
import javax.swing.JComboBox
import javax.swing.JPanel
import javax.swing.SwingConstants

data class SubagentDetails(
    val id: Int,
    var title: String,
    var description: String,
    var tools: MutableSet<SubagentTool>,
    var provider: ServiceType? = null,
    var model: String? = null,
)

class SubagentDetailsPanel(
    private val project: Project,
    private val readOnlyTools: List<SubagentTool>,
    private val writeTools: List<SubagentTool>
) {
    private companion object {
        const val TOOLS_CARD = "tools"
    }

    private val titleField = JBTextField()
    private val descriptionArea = JBTextArea()
    private val allTools = (readOnlyTools + writeTools).distinct()
    private val toolBoxes = allTools.associateWith { JBCheckBox(it.displayName) }
    private val bodyLayout = CardLayout()
    private val bodyPanel = JPanel(bodyLayout)
    private val toolsSection = JPanel(BorderLayout())
    private val runtimeAction = SubagentRuntimeComboBoxAction(
        project = project,
        currentProvider = { current?.provider },
        currentModel = { current?.model },
        onInheritSelected = {
            current?.apply {
                provider = null
                model = null
            }
            refreshState()
        },
        onNativeSelected = { selection ->
            current?.apply {
                provider = selection.provider
                model = selection.selectionId
            }
            refreshState()
        }
    )
    private val runtimeComponent = runtimeAction.createCustomComponent(ActionPlaces.UNKNOWN).apply {
        border = JBUI.Borders.customLine(
            JBUI.CurrentTheme.CustomFrameDecorations.separatorForeground(),
            1
        )
    }

    private var current: SubagentDetails? = null
    private var controlsEnabled = true



    private fun wrapWithMargin(component: JComponent, top: Int, left: Int, bottom: Int, right: Int): JPanel {
        val panel = JPanel(BorderLayout())
        panel.border = JBUI.Borders.empty(top, left, bottom, right)
        panel.add(component, BorderLayout.CENTER)
        return panel
    }

    fun updateData(details: SubagentDetails) {
        current = details
        titleField.text = details.title
        descriptionArea.text = details.description
        toolBoxes.values.forEach { it.isSelected = false }
        details.tools.filter { !it.isWrite || details.id != SubagentDefaults.EXPLORER_ID }
            .forEach { tool -> toolBoxes[tool]?.isSelected = true }
        runtimeAction.refreshPresentation()
        refreshState()
    }

    fun collect(): SubagentDetails? {
        val d = current ?: return null
        d.title = titleField.text.trim()
        d.description = descriptionArea.text.trim()
        d.tools = toolBoxes.filter { it.value.isSelected }.keys.toMutableSet()
        return d
    }

    fun setControlsEnabled(enabled: Boolean) {
        controlsEnabled = enabled
        refreshState()
    }


    fun dispose() {}

    private fun refreshState() {
        val editable = controlsEnabled
        titleField.isEnabled = controlsEnabled
        titleField.isEditable = editable
        descriptionArea.isEnabled = controlsEnabled
        descriptionArea.isEditable = editable
        runtimeComponent.isEnabled = editable
        toolBoxes.forEach { (tool, box) ->
            box.isEnabled = editable && (!tool.isWrite || current?.id != SubagentDefaults.EXPLORER_ID)
        }
        bodyLayout.show(bodyPanel, TOOLS_CARD)
    }

    fun getPanel(): JPanel {
        descriptionArea.lineWrap = true
        descriptionArea.wrapStyleWord = true
        descriptionArea.margin = JBUI.insets(6, 8)
        val descriptionScroll = ScrollPaneFactory.createScrollPane(descriptionArea, true)
        descriptionScroll.border = IdeBorderFactory.createRoundedBorder()
        descriptionScroll.preferredSize = Dimension(0, JBUI.scale(188))

        val titleLabel = JBLabel(CodeGPTBundle.get("ui.subagent.title"))
        val descriptionLabel = JBLabel(CodeGPTBundle.get("ui.subagent.description"))
        val descriptionHelp = JBLabel(CodeGPTBundle.get("ui.subagent.describeTheSubagentSGoalsAndBehaviorConcisely"))
        val runtimeLabel = JBLabel(CodeGPTBundle.get("ui.subagent.agentModel"))
        val runtimeHelp = JBLabel(CodeGPTBundle.get("ui.subagent.inheritTheParentAgentOrChooseAConfiguredInternalModel"))
        descriptionHelp.foreground = JBUI.CurrentTheme.ContextHelp.FOREGROUND
        descriptionHelp.font = JBUI.Fonts.smallFont()
        runtimeHelp.foreground = JBUI.CurrentTheme.ContextHelp.FOREGROUND
        runtimeHelp.font = JBUI.Fonts.smallFont()

        initializeToolsSection()
        bodyPanel.border = JBUI.Borders.emptyTop(16)

        val headerForm = FormBuilder.createFormBuilder()
            .addComponent(titleLabel)
            .addComponent(wrapWithMargin(titleField, 4, 0, 4, 0), 1)
            .addComponent(descriptionLabel)
            .addComponent(wrapWithMargin(descriptionScroll, 4, 0, 8, 0), 1)
            .addComponent(descriptionHelp)
            .addComponent(runtimeLabel)
            .addComponent(wrapWithMargin(runtimeComponent, 4, 0, 4, 0), 1)
            .addComponent(runtimeHelp)
            .panel

        bodyPanel.add(toolsSection, TOOLS_CARD)

        val container = com.intellij.util.ui.components.BorderLayoutPanel(0, 0)
        container.border = JBUI.Borders.empty(8)
        container.addToTop(headerForm)
        container.addToCenter(bodyPanel)
        return container
    }

    private fun initializeToolsSection() {
        val toolsPanel = JPanel()
        toolsPanel.layout = javax.swing.BoxLayout(toolsPanel, javax.swing.BoxLayout.Y_AXIS)
        allTools.forEach { tool -> toolsPanel.add(toolBoxes.getValue(tool)) }
        val toolsScroll = JBScrollPane(toolsPanel)
        toolsScroll.border = JBUI.Borders.emptyTop(4)
        toolsScroll.preferredSize = Dimension(0, 0)

        toolsSection.removeAll()
        toolsSection.add(JBLabel(CodeGPTBundle.get("ui.subagent.tools")), BorderLayout.NORTH)
        toolsSection.add(toolsScroll, BorderLayout.CENTER)
    }

}
