package ee.carlrobert.codegpt.agent

enum class AgentProjectRuleSource(val fileName: String) {
    AGENTS("AGENTS.md");

    internal companion object {
        const val METADATA_KEY = "intrapilot_project_rule_file"

        fun initialize(path: java.nio.file.Path, template: String): Boolean {
            require(path.fileName.toString() == AGENTS.fileName)
            ee.carlrobert.codegpt.agent.tools.ModelFileAccess.requireAllowed(path.toString())
            return try {
                java.nio.file.Files.writeString(path, template, java.nio.file.StandardOpenOption.CREATE_NEW)
                true
            } catch (_: java.nio.file.FileAlreadyExistsException) {
                false
            }
        }

        fun fromFileName(fileName: String?): AgentProjectRuleSource =
            entries.firstOrNull { it.fileName == fileName } ?: AGENTS
    }
}
