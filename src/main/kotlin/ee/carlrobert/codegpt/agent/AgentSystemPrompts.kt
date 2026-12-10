// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.agent

import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import ee.carlrobert.codegpt.settings.GeneralSettings
import ee.carlrobert.codegpt.settings.models.ModelSelection
import ee.carlrobert.codegpt.settings.service.ServiceType
import ee.carlrobert.codegpt.settings.skills.SkillDiscoveryService
import ee.carlrobert.codegpt.settings.skills.SkillPromptFormatter
import ee.carlrobert.codegpt.util.file.FileUtil
import java.time.LocalDate
import java.time.format.DateTimeFormatter

internal object AgentSystemPrompts {
    private const val WORKING_DIRECTORY_TOKEN = "{{WORKING_DIRECTORY}}"
    private const val CURRENT_DATE_TOKEN = "{{CURRENT_DATE}}"

    private const val OPENAI_KEY = "openai"

    private val openAiPrompt: String by lazy { loadPrompt("/prompts/agent/openai.txt") }

    fun createSystemPrompt(
        project: Project,
        provider: ServiceType,
        modelSelection: ModelSelection?,
    ): String {
        val projectPath = project.basePath
        val language = GeneralSettings.getCurrentState().responseLanguage.instruction()
        val base = "$language\n\n" + createOpenAiSystemPrompt(projectPath)
        val skillsSection = buildSkillsSection(project)
        return if (skillsSection.isBlank()) base else "$base\n\n$skillsSection"
    }


    private fun createOpenAiSystemPrompt(projectPath: String? = null): String {
        return renderPrompt(OPENAI_KEY, projectPath)
    }


    private fun renderPrompt(key: String, projectPath: String?): String {
        val workingDirectory = projectPath ?: "unknown"
        val currentDate = LocalDate.now().format(DateTimeFormatter.ISO_LOCAL_DATE)
        return getPrompt(key)
            .replace(WORKING_DIRECTORY_TOKEN, workingDirectory)
            .replace(CURRENT_DATE_TOKEN, currentDate)
    }

    private fun getPrompt(key: String): String {
        return when (key) {
            OPENAI_KEY -> openAiPrompt
            else -> error("Unknown system prompt key: $key")
        }
    }

    private fun loadPrompt(path: String): String {
        return FileUtil.getResourceContent(path).trimEnd()
    }

    private fun buildSkillsSection(project: Project): String {
        val skills = project.service<SkillDiscoveryService>().listAvailableSkills()
        if (skills.isEmpty()) return ""
        return SkillPromptFormatter.formatForSystemPrompt(skills)
    }
}
