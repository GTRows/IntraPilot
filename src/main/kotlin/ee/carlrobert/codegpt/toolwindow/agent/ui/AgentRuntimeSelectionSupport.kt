// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.toolwindow.agent.ui

import ee.carlrobert.codegpt.Icons
import ee.carlrobert.codegpt.settings.models.ModelSelection
import ee.carlrobert.codegpt.settings.service.ServiceType
import javax.swing.Icon

object AgentRuntimeSelectionSupport {

    data class PresentationState(
        val icon: Icon?,
        val text: String,
    )

    val cloudProviders = listOf(ServiceType.CUSTOM_OPENAI)

    fun compactNativePresentation(
        availableModels: List<ModelSelection>,
        provider: ServiceType,
        modelCode: String?,
    ): PresentationState {
        val selection = findSelection(availableModels, provider, modelCode)
        return PresentationState(
            icon = selection?.icon ?: iconForProvider(provider),
            text = selection?.displayName ?: modelCode?.takeIf { it.isNotBlank() } ?: provider.label
        )
    }

    fun iconForProvider(provider: ServiceType): Icon {
        return Icons.DefaultSmall
    }

    fun groupLabel(provider: ServiceType): String {
        return "Internal AI"
    }


    fun findSelection(
        availableModels: List<ModelSelection>,
        provider: ServiceType,
        modelCode: String?,
    ): ModelSelection? {
        val code = modelCode?.takeIf { it.isNotBlank() } ?: return null
        return availableModels.firstOrNull { selection ->
            selection.provider == provider &&
                    (selection.selectionId == code || selection.modelId == code)
        }
    }
}
