package ee.carlrobert.codegpt.agent.clients

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ModelProbeBoundaryTest {
    @Test
    fun rejectAmbiguousAndNonzeroToolChoices() {
        val sample = ModelCapabilityProbe.Sample.READ
        val choice = """{"index":0,"message":{"role":"assistant","tool_calls":[{"id":"one","type":"function",
            "function":{"name":"Read","arguments":"{\"file_path\":\"fixture.txt\",\"offset\":1,\"limit\":3}"}}]}}"""
        fun valid(choices: String) = ModelCapabilityProbe.validTool(sample, """{"choices":[$choices]}""".toByteArray())
        assertTrue(valid(choice))
        assertFalse(valid("$choice,$choice"))
        assertFalse(valid(choice.replace("\"index\":0", "\"index\":2")))
        assertFalse(valid(choice.replace("\"index\":0", "\"index\":\"0\"")))
    }

    @Test
    fun rejectMixedChoicesAndBoundUtf8BytesBeforeConcatenation() = runBlocking {
        suspend fun score(vararg frames: String): Pair<Boolean, Boolean> {
            val lines = (frames.toList() + "data: [DONE]").iterator()
            return ModelCapabilityProbe.streamResult { lines.next() }
        }
        val choice = """{"index":0,"delta":{"content":"{\"answer\":42}"}}"""
        val line = """data: {"choices":[$choice]}"""
        assertEquals(true to true, score(line, """data: {"choices":[],"usage":{"total_tokens":1}}"""))
        assertEquals(false to false, score("""data: {"choices":[$choice,$choice]}"""))
        assertEquals(false to false, score(line.replace("\"index\":0", "\"index\":1")))
        val chunk = ":" + "\u20ac".repeat(3800)
        assertEquals(false to false, score(chunk, chunk, chunk, line))
    }
}
