package ee.carlrobert.codegpt.agent

enum class AgentProjectRuleSource(val fileName: String) {
    PROXYAI("PROXYAI.md"),
    AGENTS("AGENTS.md");

    internal companion object {
        const val METADATA_KEY = "intrapilot_project_rule_file"

        fun fromFileName(fileName: String?): AgentProjectRuleSource =
            entries.firstOrNull { it.fileName == fileName } ?: PROXYAI
    }
}
