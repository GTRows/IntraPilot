// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.settings.agents

import ee.carlrobert.codegpt.agent.AgentType
import ee.carlrobert.codegpt.agent.SubagentTool
import ee.carlrobert.codegpt.settings.ProxyAISubagent

object SubagentDefaults {
    const val EXPLORER_ID = 1
    const val GENERAL_ID = 2

    internal fun specialists(): List<ProxyAISubagent> {
        val tools = SubagentTool.toStoredValues(listOf(SubagentTool.READ, SubagentTool.INTELLIJ_SEARCH,
            SubagentTool.DIAGNOSTICS, SubagentTool.EXIT))
        return listOf(
            ProxyAISubagent(-11, "Planner", "Plan a change without editing. Trace dependencies, list affected paths, " +
                "order implementation steps and specify tests. Separate evidence from assumptions.", tools),
            ProxyAISubagent(-12, "Reviewer", "Review the specified changes independently. Rank actionable regressions " +
                "by impact. Cite paths and lines, explain the failure case and suggest a regression test.", tools),
            ProxyAISubagent(-13, "Debug investigator", "Trace the reported failure using source, callers and diagnostics. " +
                "Return ranked hypotheses, exact breakpoint lines and side-effect-free expressions for the parent to propose.", tools)
        )
    }

    fun defaults(): List<ProxyAISubagent> {
        val explorerTools = SubagentTool.toStoredValues(SubagentTool.readOnly)
        val generalTools = SubagentTool.toStoredValues(SubagentTool.entries)
        return listOf(
            ProxyAISubagent(
                id = EXPLORER_ID,
                title = "Explorer",
                objective = "Read-only subagent for codebase exploration and insight gathering.",
                tools = explorerTools
            ),
            ProxyAISubagent(
                id = GENERAL_ID,
                title = "General Task",
                objective = "General-purpose subagent for executing concrete coding tasks.",
                tools = generalTools
            )
        ) + specialists()
    }

    fun ensureBuiltIns(subagents: List<ProxyAISubagent>): List<ProxyAISubagent> {
        val defaults = defaults()
        val byId = subagents.associateBy { it.id }
        val explorer = byId[EXPLORER_ID] ?: defaults.first { it.id == EXPLORER_ID }
        val general = byId[GENERAL_ID] ?: defaults.first { it.id == GENERAL_ID }
        val custom = subagents.filterNot { isBuiltInId(it.id) }
        return if (subagents.isEmpty()) defaults else listOf(explorer, general) + custom
    }

    fun isBuiltInId(id: Int): Boolean = id == EXPLORER_ID || id == GENERAL_ID

    fun builtInIdFor(agentType: AgentType): Int? {
        return when (agentType) {
            AgentType.GENERAL_PURPOSE -> GENERAL_ID
            AgentType.EXPLORE -> EXPLORER_ID
        }
    }
}
