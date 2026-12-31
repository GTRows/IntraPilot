// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.settings.configuration

import com.intellij.openapi.components.service
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogPanel
import com.intellij.ui.PortField
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.dsl.builder.panel
import com.intellij.util.ui.JBUI
import ee.carlrobert.codegpt.CodeGPTBundle

class CodeCompletionConfigurationForm {

    private val inlineHelpMode = ComboBox(InlineHelpTrigger.entries.toTypedArray()).apply {
        selectedItem = service<ConfigurationSettings>().state.codeCompletionSettings.inlineHelpMode
        val standard = javax.swing.DefaultListCellRenderer()
        renderer = javax.swing.ListCellRenderer<InlineHelpTrigger> { list, trigger, index, selected, focused ->
            val title = if (trigger == null) "" else CodeGPTBundle.get(
                when (trigger) {
                    InlineHelpTrigger.OFF -> "configurationConfigurable.inlineHelp.off"
                    InlineHelpTrigger.SELECTION_TOOLBAR -> "configurationConfigurable.inlineHelp.toolbar"
                    InlineHelpTrigger.LINE_COMMENTS -> "configurationConfigurable.inlineHelp.comments"
                }
            )
            standard.getListCellRendererComponent(list, title, index, selected, focused)
        }
    }

    private val streamComments = JBCheckBox("Stream standalone comment completions",
        ConfigurationSettings.getState().codeCompletionSettings.streamCommentCompletions)

    private val treeSitterProcessingCheckBox = JBCheckBox(
        CodeGPTBundle.get("configurationConfigurable.section.codeCompletion.postProcess.title"),
        service<ConfigurationSettings>().state.codeCompletionSettings.treeSitterProcessingEnabled
    )
    private val gitDiffCheckBox = JBCheckBox(
        CodeGPTBundle.get("configurationConfigurable.section.codeCompletion.gitDiff.title"),
        service<ConfigurationSettings>().state.codeCompletionSettings.gitDiffEnabled
    )
    private val collectDependencyStructureBox = JBCheckBox(
        CodeGPTBundle.get("configurationConfigurable.section.codeCompletion.collectDependencyStructure.title"),
        service<ConfigurationSettings>().state.codeCompletionSettings.collectDependencyStructure
    )
    private val psiStructureAnalyzeDepthField = PortField().apply {
        number = service<ConfigurationSettings>().state.codeCompletionSettings.psiStructureAnalyzeDepth
    }

    fun createPanel(): DialogPanel {
        return panel {
            row(CodeGPTBundle.get("configurationConfigurable.inlineHelp.trigger")) {
                cell(inlineHelpMode)
                    .comment(CodeGPTBundle.get("configurationConfigurable.inlineHelp.description"))
            }
            row {
                cell(streamComments).comment("Use only with a streaming endpoint. Repetition stops the request early.")
            }
            row {
                val completion = service<ee.carlrobert.codegpt.codecompletions.CodeCompletionService>()
                val status = com.intellij.ui.components.JBLabel()
                fun updateStatus() {
                    status.text = if (completion.isPaused()) "Paused temporarily" else "Using saved settings"
                }
                updateStatus()
                button("Pause for 15 minutes") { completion.pauseEditorCompletions(); updateStatus() }
                button("End pause") { completion.endPause(); updateStatus() }
                cell(status)
            }
            row {
                cell(treeSitterProcessingCheckBox)
                    .comment(CodeGPTBundle.get("configurationConfigurable.section.codeCompletion.postProcess.description"))
            }
            row {
                cell(gitDiffCheckBox)
                    .comment(CodeGPTBundle.get("configurationConfigurable.section.codeCompletion.gitDiff.description"))
            }
            row {
                cell(collectDependencyStructureBox)
                    .comment(CodeGPTBundle.get("configurationConfigurable.section.codeCompletion.collectDependencyStructure.description"))
            }
            row {
                label(
                    CodeGPTBundle.get("configurationConfigurable.section.codeCompletion.analyzeDepth.title"),
                )
                cell(psiStructureAnalyzeDepthField)
                    .comment(CodeGPTBundle.get("configurationConfigurable.section.codeCompletion.analyzeDepth.comment"))
            }
        }.withBorder(JBUI.Borders.emptyLeft(16))
    }

    fun resetForm(prevState: CodeCompletionSettingsState) {
        inlineHelpMode.selectedItem = prevState.inlineHelpMode
        streamComments.isSelected = prevState.streamCommentCompletions
        treeSitterProcessingCheckBox.isSelected = prevState.treeSitterProcessingEnabled
        gitDiffCheckBox.isSelected = prevState.gitDiffEnabled
        collectDependencyStructureBox.isSelected = prevState.collectDependencyStructure
        psiStructureAnalyzeDepthField.number = prevState.psiStructureAnalyzeDepth
    }

    fun getFormState(): CodeCompletionSettingsState {
        return CodeCompletionSettingsState().apply {
            this.inlineHelpMode = this@CodeCompletionConfigurationForm.inlineHelpMode.item
            streamCommentCompletions = streamComments.isSelected
            this.treeSitterProcessingEnabled = treeSitterProcessingCheckBox.isSelected
            this.gitDiffEnabled = gitDiffCheckBox.isSelected
            this.collectDependencyStructure = collectDependencyStructureBox.isSelected
            this.psiStructureAnalyzeDepth = psiStructureAnalyzeDepthField.number
        }
    }
}
