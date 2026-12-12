package ee.carlrobert.codegpt.agent

enum class AgentRunMode {
    BUILD,
    PLAN;

    internal fun allowsTool(name: String): Boolean = this == BUILD || name in planTools

    private companion object {
        val planTools = setOf("Read", "IntelliJSearch", "Diagnostics", "AskUserQuestion", "__exit__")
    }
}
