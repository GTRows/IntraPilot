// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.settings.models

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.*
import com.intellij.openapi.actionSystem.ex.ComboBoxAction
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.ui.popup.JBPopup
import ee.carlrobert.codegpt.CodeGPTBundle
import ee.carlrobert.codegpt.Icons
import ee.carlrobert.codegpt.settings.service.FeatureType
import ee.carlrobert.codegpt.settings.service.ServiceType
import ee.carlrobert.codegpt.toolwindow.ui.ModelListPopups
import java.awt.Color
import javax.swing.Icon
import javax.swing.JComponent

class SettingsModelComboBoxAction(
    private val featureType: FeatureType,
    currentModel: ModelSelection?,
    private val onModelSelected: (ModelSelection) -> Unit,
    private val serviceType: ServiceType? = null,
    private val showConfigureModels: Boolean = true
) : ComboBoxAction() {

    private var selectedModel = currentModel

    init {
        updateTemplatePresentation(currentModel)
    }

    fun updateTemplatePresentation(model: ModelSelection?) {
        selectedModel = model
        templatePresentation.text =
            model?.displayName ?: CodeGPTBundle.get("settings.models.selectModel")
        templatePresentation.icon = model?.let(::getIconForModel)
    }

    fun createCustomComponent(place: String): JComponent {
        return createCustomComponent(templatePresentation, place)
    }

    override fun createCustomComponent(
        presentation: Presentation,
        place: String
    ): JComponent {
        val button = createComboBoxButton(presentation)
        button.foreground = EditorColorsManager.getInstance().globalScheme.defaultForeground
        button.border = null
        button.putClientProperty("JButton.backgroundColor", Color(0, 0, 0, 0))
        return button
    }

    public override fun createPopupActionGroup(
        button: JComponent,
        dataContext: DataContext
    ): DefaultActionGroup {
        val actionGroup = DefaultActionGroup()
        getModelsForFeature(featureType).forEach { actionGroup.add(createModelAction(it)) }

        if (showConfigureModels) {
            actionGroup.addSeparator()
            actionGroup.add(object :
                DumbAwareAction("Configure Models", "", AllIcons.General.Settings) {
                override fun actionPerformed(e: AnActionEvent) {
                    ShowSettingsUtil.getInstance().showSettingsDialog(
                        e.project,
                        ModelSettingsConfigurable::class.java
                    )
                }

                override fun getActionUpdateThread(): ActionUpdateThread {
                    return ActionUpdateThread.BGT
                }
            })
        }

        return actionGroup
    }

    public override fun createActionPopup(
        group: DefaultActionGroup,
        context: DataContext,
        disposeCallback: Runnable?
    ): JBPopup = ModelListPopups.createPopup(group, context, disposeCallback)

    private fun getModelsForFeature(featureType: FeatureType): List<ModelSelection> {
        val allModels = service<ModelSettings>().getAvailableModels(featureType)

        return if (serviceType != null) {
            allModels.filter { it.provider == serviceType }
        } else {
            allModels
        }
    }

    private fun createModelAction(model: ModelSelection): AnAction {
        return object : DumbAwareAction(model.menuName(featureType), "", getIconForModel(model)) {
            override fun update(e: AnActionEvent) {
                e.presentation.isEnabled =
                    !(model.provider == selectedModel?.provider && model.selectionId == selectedModel?.selectionId)
            }

            override fun actionPerformed(e: AnActionEvent) {
                updateTemplatePresentation(model)
                onModelSelected(model)
            }

            override fun getActionUpdateThread(): ActionUpdateThread {
                return ActionUpdateThread.BGT
            }
        }
    }

    private fun getIconForModel(model: ModelSelection): Icon? {
        return model.icon ?: getIconForProvider(model.provider)
    }

    private fun getIconForProvider(provider: ServiceType): Icon? {
        return Icons.DefaultSmall
    }

}
