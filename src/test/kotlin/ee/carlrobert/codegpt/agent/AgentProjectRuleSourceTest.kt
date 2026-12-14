package ee.carlrobert.codegpt.agent

import org.junit.Assert.assertEquals
import org.junit.Test

class AgentProjectRuleSourceTest {
    @Test
    fun rootRulesAreUsedForNewAndRestoredSessions() {
        for (source in listOf(null, "AGENTS.md", "PROXYAI.md", "../AGENTS.md")) {
            assertEquals(AgentProjectRuleSource.AGENTS, AgentProjectRuleSource.fromFileName(source))
        }
    }
}
