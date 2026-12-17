// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.settings.skills

object SkillPromptFormatter {

    fun formatForSystemPrompt(skills: List<SkillDescriptor>): String {
        val automatic = skills.filterNot { it.manualOnly }
        if (automatic.isEmpty()) return ""
        val items = automatic.joinToString("\n") { skill ->
            val normalizedDescription = normalizeDescription(skill.description)
            "- ${skill.name}: $normalizedDescription"
        }
        return """
            The following skills are available for use with LoadSkill.
            Built-in commands are shortcuts for explicit user selection. Use the normal project tools for ordinary questions.

            Available skills:
            
            $items
        """.trimIndent()
    }

    private fun normalizeDescription(description: String): String {
        val lines = description
            .trim()
            .lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        if (lines.isEmpty()) return ""
        if (lines.size == 1) return lines.first()
        return buildString {
            append(lines.first())
            lines.drop(1).forEach { line ->
                append("\n  ")
                append(line)
            }
        }
    }
}
