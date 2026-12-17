// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.toolwindow.agent.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.Presentation
import com.intellij.openapi.actionSystem.ex.ComboBoxAction
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.JBPopup
import ee.carlrobert.codegpt.Icons
import ee.carlrobert.codegpt.CodeGPTBundle
import ee.carlrobert.codegpt.settings.GeneralSettingsConfigurable
import ee.carlrobert.codegpt.settings.models.ModelCatalog
import ee.carlrobert.codegpt.settings.models.ModelSelection
import ee.carlrobert.codegpt.settings.models.ModelSettings
import ee.carlrobert.codegpt.settings.service.FeatureType
import ee.carlrobert.codegpt.settings.service.ModelChangeNotifier
import ee.carlrobert.codegpt.settings.service.ModelChangeNotifierAdapter
import ee.carlrobert.codegpt.settings.service.ServiceType
import ee.carlrobert.codegpt.settings.service.ServiceType.CUSTOM_OPENAI
import ee.carlrobert.codegpt.toolwindow.agent.AgentSession
import ee.carlrobert.codegpt.toolwindow.ui.CodeGPTModelsListPopupAction
import ee.carlrobert.codegpt.toolwindow.ui.ModelListPopups
import java.awt.Color
import javax.swing.Icon
import javax.swing.JComponent

class AgentModelComboBoxAction(
    private val project: Project,
    private val agentSession: AgentSession,
    private val onModelChange: (ServiceType) -> Unit,
    selectedProvider: ServiceType,
    private val availableProviders: List<ServiceType>,
    private val showConfigureModels: Boolean,
    owner: com.intellij.openapi.Disposable? = null
) : ComboBoxAction() {

    private data class TemplateState(
        val icon: Icon,
        val text: String
    )

    private val modelSettings = ModelSettings.getInstance()

    init {
        isSmallVariant = true
        updateTemplatePresentation(selectedProvider)

        if (owner != null) ApplicationManager.getApplication().messageBus.connect(owner).subscribe(
            ModelChangeNotifier.getTopic(),
            object : ModelChangeNotifierAdapter() {
                override fun modelChanged(
                    featureType: FeatureType,
                    newModel: String,
                    serviceType: ServiceType
                ) {
                    if (featureType == FeatureType.AGENT) {
                        updateTemplatePresentation(serviceType)
                    }
                }
            }
        )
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
        button.putClientProperty(
            "proxyai.refreshPresentation",
            Runnable {
                updateTemplatePresentation(ServiceType.CUSTOM_OPENAI)
            }
        )
        return button
    }

    override fun createActionPopup(
        group: DefaultActionGroup,
        context: DataContext,
        disposeCallback: Runnable?
    ): JBPopup {
        return ModelListPopups.createPopup(group, context, disposeCallback)
    }

    override fun createPopupActionGroup(
        button: JComponent,
        context: DataContext
    ): DefaultActionGroup {
        return DefaultActionGroup().apply {
            add(object : DumbAwareAction(CodeGPTBundle.get("ui.model.useDefault")) {
                override fun actionPerformed(event: AnActionEvent) {
                    agentSession.modelChoice.selectionId = null
                    handleModelChange(CUSTOM_OPENAI)
                }
            })
            if (CUSTOM_OPENAI in availableProviders) {
                val models = availableModelsForProvider(CUSTOM_OPENAI)
                models.forEach { model -> add(createModelAction(model)) }
                if (models.isNotEmpty()) addPresets(this, models)
            }
            if (showConfigureModels) {
                addSeparator()
                add(createGoToSettingsAction())
            }
        }
    }

    override fun shouldShowDisabledActions(): Boolean = true

    private fun updateTemplatePresentation(selectedService: ServiceType) {
        val state=templateState(selectedService)
        templatePresentation.icon=state.icon
        templatePresentation.text=state.text
    }

    private fun templateState(selectedService: ServiceType): TemplateState {
        val selection = currentSelection()
        return TemplateState(Icons.DefaultSmall,selection?.displayName ?: "Select model")
    }



    private fun providerTemplateState(
        serviceType: ServiceType,
        icon: Icon,
        modelCode: String?
    ): TemplateState {
        val state = AgentRuntimeSelectionSupport.compactNativePresentation(
            availableModels = availableModelsForProvider(serviceType),
            provider = serviceType,
            modelCode = modelCode
        )
        return TemplateState(state.icon ?: icon, state.text)
    }

    private fun addPresets(group: DefaultActionGroup, models: List<ModelSelection>) {
        val prefs = com.intellij.ide.util.PropertiesComponent.getInstance(project)
        val presets = DefaultActionGroup("Agent presets", true)
        for (label in listOf("Coding", "Analysis", "Fast")) {
            val key = "intrapilot.agent.preset.$label"
            val saved = prefs.getValue(key)
            val current = models.singleOrNull { it.selectionId == saved }
            if (current != null) presets.add(object : DumbAwareAction("$label - " + current.displayName) {
                override fun actionPerformed(event: AnActionEvent) {
                    if (availableModelsForFeature().none { it.selectionId == saved }) return
                    agentSession.modelChoice.selectionId = saved
                    handleModelChange(CUSTOM_OPENAI)
                }
            })
            val configure = DefaultActionGroup("Set $label", true)
            models.forEach { model ->
                configure.add(object : DumbAwareAction(model.displayName) {
                    override fun actionPerformed(event: AnActionEvent) {
                        prefs.setValue(key, model.selectionId)
                    }
                })
            }
            if (saved != null) configure.add(object : DumbAwareAction("Clear preset") {
                override fun actionPerformed(event: AnActionEvent) {
                    prefs.unsetValue(key)
                }
            })
            presets.add(configure)
        }
        group.add(presets)
    }

    private fun createModelAction(model: ModelSelection): AnAction {
        return object : DumbAwareAction(model.menuName(FeatureType.AGENT), "", Icons.DefaultSmall) {
            override fun update(event: AnActionEvent) {
                event.presentation.isEnabled =
                    agentSession.modelChoice.selectionId != model.selectionId
            }

            override fun actionPerformed(event: AnActionEvent) {
                agentSession.modelChoice.selectionId = model.selectionId
                handleModelChange(model.provider)
            }

            override fun getActionUpdateThread(): ActionUpdateThread {
                return ActionUpdateThread.BGT
            }
        }
    }

    private fun handleModelChange(serviceType: ServiceType) {
        updateTemplatePresentation(serviceType)
        onModelChange(serviceType)
    }


    private fun createGoToSettingsAction(): DumbAwareAction {
        return object : DumbAwareAction("Go to Settings", "", AllIcons.General.Settings) {
            override fun actionPerformed(event: AnActionEvent) {
                ShowSettingsUtil.getInstance()
                    .showSettingsDialog(project, GeneralSettingsConfigurable::class.java)
            }

            override fun getActionUpdateThread(): ActionUpdateThread {
                return ActionUpdateThread.BGT
            }
        }
    }


    private fun availableModelsForFeature(): List<ModelSelection> {
        return modelSettings.getApprovedTabModels(FeatureType.AGENT)
    }

    private fun availableModelsForProvider(provider: ServiceType): List<ModelSelection> {
        return availableModelsForFeature().filter { it.provider == provider }
    }


    private fun currentSelection(): ModelSelection? =
        modelSettings.getTabModelSelection(FeatureType.AGENT, agentSession.modelChoice.selectionId)

}
