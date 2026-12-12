package ee.carlrobert.codegpt.agent

import org.junit.Assert.assertEquals
import org.junit.Test

class AgentProjectRuleSourceTest {
    @Test
    fun `only the explicit known source can select AGENTS rules`() {
        assertEquals(AgentProjectRuleSource.PROXYAI, AgentProjectRuleSource.fromFileName(null))
        assertEquals(AgentProjectRuleSource.PROXYAI, AgentProjectRuleSource.fromFileName("../AGENTS.md"))
        assertEquals(AgentProjectRuleSource.AGENTS, AgentProjectRuleSource.fromFileName("AGENTS.md"))
    }
}
