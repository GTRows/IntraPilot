// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.settings.agents

import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import ee.carlrobert.codegpt.agent.AgentType
import ee.carlrobert.codegpt.settings.ProxyAISubagent
import ee.carlrobert.codegpt.settings.ProxyAISettingsService
import ee.carlrobert.codegpt.settings.models.ModelSelection
import ee.carlrobert.codegpt.settings.models.ModelSettings
import ee.carlrobert.codegpt.settings.service.FeatureType
import ee.carlrobert.codegpt.settings.service.ServiceType

sealed interface ResolvedSubagentRuntime {
    val displayLabel: String

    data class Native(
        val provider: ServiceType,
        val selection: ModelSelection,
        override val displayLabel: String,
    ) : ResolvedSubagentRuntime


}

object SubagentRuntimeResolver {


    fun resolve(
        configuredSubagent: ProxyAISubagent?,
        parentSelection: ModelSelection,
        taskModelOverride: String? = null,
        modelSettings: ModelSettings = ModelSettings.getInstance(),
    ): ResolvedSubagentRuntime {
        configuredSubagent?.runtimeConfigurationError()?.let { throw IllegalArgumentException(it) }

        val provider = configuredSubagent?.provider ?: parentSelection.provider
        val configuredProvider = configuredSubagent?.provider
        val configuredModel = configuredSubagent?.model
        val baseSelection = when {
            configuredProvider != null && !configuredModel.isNullOrBlank() ->
                resolveNativeSelection(
                    modelSettings = modelSettings,
                    provider = configuredProvider,
                    modelCode = configuredModel,
                )

            else -> parentSelection
        }

        require(taskModelOverride.isNullOrBlank() ||
            taskModelOverride == baseSelection.modelId || taskModelOverride == baseSelection.selectionId
        ) { "The task must use its configured internal model" }

        return ResolvedSubagentRuntime.Native(
            provider = provider,
            selection = baseSelection,
            displayLabel = runtimeLabel(provider, baseSelection)
        )
    }

    fun resolveForSession(
        project: Project,
        subagentType: String,
        parentProvider: ServiceType?,
        parentModelCode: String?,
        taskModelOverride: String? = null,
        modelSettings: ModelSettings = ModelSettings.getInstance(),
    ): ResolvedSubagentRuntime? {
        val provider = parentProvider ?: return null
        val parentSelection = resolveParentSelection(modelSettings, provider, parentModelCode)
            ?: return null
        val configuredSubagent = findConfiguredSubagent(project, subagentType)
        return runCatching {
            resolve(
                configuredSubagent = configuredSubagent,
                parentSelection = parentSelection,
                taskModelOverride = taskModelOverride,
                modelSettings = modelSettings
            )
        }.getOrNull()
    }

    fun findConfiguredSubagent(project: Project, subagentType: String): ProxyAISubagent? {
        val settingsService = project.service<ProxyAISettingsService>()
        val builtInAgentType = runCatching { AgentType.fromString(subagentType) }.getOrNull()
        if (builtInAgentType != null) {
            val builtInId = SubagentDefaults.builtInIdFor(builtInAgentType) ?: return null
            return settingsService.getSubagents().firstOrNull { it.id == builtInId }
        }

        return settingsService.getSubagents().firstOrNull { subagent ->
            !SubagentDefaults.isBuiltInId(subagent.id) &&
                    subagent.title.equals(subagentType, ignoreCase = true)
        }
    }

    fun runtimeLabel(provider: ServiceType, selection: ModelSelection): String {
        return "${provider.label} · ${selection.displayName}"
    }


    fun resolveParentSelection(
        modelSettings: ModelSettings,
        provider: ServiceType,
        modelCode: String?
    ): ModelSelection? {
        val storedCode = modelCode?.takeIf { it.isNotBlank() }
        return when {
            storedCode != null -> modelSettings.findModel(provider, storedCode)
            else -> modelSettings.getModelSelection(FeatureType.AGENT)
                ?.takeIf { it.provider == provider }

        }
    }

    private fun resolveNativeSelection(
        modelSettings: ModelSettings,
        provider: ServiceType,
        modelCode: String
    ): ModelSelection {
        return modelSettings.findModel(provider, modelCode)
            ?: throw IllegalArgumentException(
                "Unknown model '$modelCode' for provider ${provider.label}."
            )
    }
}
