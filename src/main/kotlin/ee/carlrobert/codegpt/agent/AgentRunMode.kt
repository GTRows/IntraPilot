package ee.carlrobert.codegpt.agent

enum class AgentRunMode {
    BUILD,
    PLAN;

    internal fun allowsTool(name: String): Boolean = this == BUILD || name in planTools

    private companion object {
        val planTools = setOf("Read", "ReadInternalLinks", "SearchInternal", "ConfluenceResearch", "IntelliJSearch", "Diagnostics", "AskUserQuestion", "__exit__")
    }
}
