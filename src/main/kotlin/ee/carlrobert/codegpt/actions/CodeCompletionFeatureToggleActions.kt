// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.actions

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.components.service
import com.intellij.openapi.project.DumbAwareAction
import ee.carlrobert.codegpt.codecompletions.CodeCompletionService
import ee.carlrobert.codegpt.settings.service.FeatureType
import ee.carlrobert.codegpt.settings.models.ModelSettings
import ee.carlrobert.codegpt.settings.service.ServiceType.*
import ee.carlrobert.codegpt.settings.service.custom.CustomServicesSettings

abstract class CodeCompletionFeatureToggleActions(
    private val enableFeatureAction: Boolean
) : DumbAwareAction() {

    override fun actionPerformed(e: AnActionEvent) {
        service<CustomServicesSettings>()
            .customServiceStateForFeatureType(FeatureType.CODE_COMPLETION)
            .codeCompletionSettings.codeCompletionsEnabled = enableFeatureAction
        if (!enableFeatureAction) service<CodeCompletionService>().cancelEditorCompletions()
    }

    override fun update(e: AnActionEvent) {
        val selectedService =
            service<ModelSettings>().getModelSelection(FeatureType.CODE_COMPLETION)?.provider
        val codeCompletionEnabled =
            selectedService != null && service<CodeCompletionService>().isCodeCompletionsEnabled(selectedService) == true
        e.presentation.isVisible = codeCompletionEnabled != enableFeatureAction
        e.presentation.isEnabled = (selectedService == CUSTOM_OPENAI)
    }

    override fun getActionUpdateThread(): ActionUpdateThread {
        return ActionUpdateThread.BGT
    }
}

class EnableCompletionsAction : CodeCompletionFeatureToggleActions(true)

class DisableCompletionsAction : CodeCompletionFeatureToggleActions(false)
