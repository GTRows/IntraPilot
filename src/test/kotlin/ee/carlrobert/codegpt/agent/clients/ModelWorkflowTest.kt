package ee.carlrobert.codegpt.agent.clients

import ee.carlrobert.codegpt.codecompletions.EditorCompletionPause
import ee.carlrobert.codegpt.util.JsonMapper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ModelWorkflowTest {
    private val mapper = JsonMapper.mapper

    @Test fun syntheticCapabilityChecksRequireExactToolCallsAndValidArguments() {
        for (sample in ModelCapabilityProbe.Sample.entries) {
            val body = ModelCapabilityProbe.body("fixture-model", sample)
            assertEquals("fixture-model", ConnectionPolicy.requestModel(body.toByteArray()))
            val request = mapper.readTree(body)
            assertEquals(sample == ModelCapabilityProbe.Sample.STREAM, request.path("stream").asBoolean())
            if (sample == ModelCapabilityProbe.Sample.STREAM) continue
            val root = mapper.createObjectNode()
            val msg = root.putArray("choices").addObject().putObject("message").put("role", "assistant")
            val function = msg.putArray("tool_calls").addObject().put("type", "function")
                .put("id", "id").putObject("function").put("name", sample.tool)
            fun valid(args: String): Boolean {
                function.put("arguments", args)
                return ModelCapabilityProbe.validTool(sample, mapper.writeValueAsBytes(root))
            }
            assertTrue(valid(sample.expected))
            assertFalse(valid(sample.expected.replace("fixture.txt", "../unexpected")))
            assertFalse(valid("{}"))
            assertFalse(valid(sample.expected + "{}"))
            function.put("name", "Other")
            assertFalse(valid(sample.expected))
        }
    }

    private fun chunk(text: String) = "data: " + mapper.writeValueAsString(
        mapOf("choices" to listOf(mapOf("index" to 0, "delta" to mapOf("content" to text)))))

    @Test fun syntheticStreamAndJsonAreIndependentAndCannotExecuteTools() = runBlocking {
        suspend fun score(vararg frames: String): Pair<Boolean, Boolean> {
            val lines = frames.iterator()
            return ModelCapabilityProbe.streamResult { if (lines.hasNext()) lines.next() else null }
        }
        assertEquals(true to true, score(chunk("{\"answer\":"), chunk("42}"), "data: [DONE]"))
        assertEquals(true to false, score(chunk("answer 42"), "data: [DONE]"))
        assertEquals(false to false, score(chunk("partial")))
        assertEquals(false to false, score("data: invalid", "data: [DONE]"))
        assertEquals("Try Build", ModelChecks(true, true, true, true).recommendation)
        assertEquals("Try Plan", ModelChecks(true, false, true, true).recommendation)
    }

    @Test fun optInStreamPreservesRoutingStopsAtRepetitionAndRetainsActualUsage() = runBlocking {
        val request = EditorCompletionStream.request("""{"model":"fixture","stream":false,"max_tokens":128}""")
        assertEquals("fixture", ConnectionPolicy.requestModel(request.toByteArray()))
        assertTrue(mapper.readTree(request).path("stream").asBoolean())
        assertTrue(runCatching { EditorCompletionStream.request("""{"model":"fixture","route":"denied"}""") }.isFailure)
        val lines = listOf(chunk("val keep = 1\n"), chunk("compute();\n"), chunk("compute();\n"),
            chunk("compute();\n"), chunk("never"), "data: [DONE]").iterator()
        val partial = mapper.readTree(EditorCompletionStream.collect { lines.next() })
        assertEquals("val keep = 1", parseOpenAIChatCompletion(partial, true))
        assertEquals(chunk("never"), lines.next())
        assertFalse(partial.has("usage"))
        val healthy = listOf(chunk("if (x) {\n"), chunk("    update()\n}"),
            """data: {"choices":[],"usage":{"total_tokens":12}}""", "data: [DONE]").iterator()
        val complete = mapper.readTree(EditorCompletionStream.collect { healthy.next() })
        assertEquals("if (x) {\n    update()\n}", parseOpenAITextCompletion(complete))
        assertEquals(12, complete.path("usage").path("total_tokens").asInt())
    }

    @Test fun invalidPartialIndentationIsDiscardedAndCancellationPropagates() = runBlocking {
        val repeated = chunk("\t  ambiguous()\n" + "repeat()\n".repeat(3))
        val result = EditorCompletionStream.collect { repeated }
        assertEquals("", parseOpenAITextCompletion(mapper.readTree(result)))
        val cancelled = runCatching { EditorCompletionStream.collect { throw CancellationException() } }
        assertTrue(cancelled.exceptionOrNull() is CancellationException)
    }

    @Test fun pauseExpiresWithoutModifyingTheSavedMode() {
        var clock = -1L
        val pause = EditorCompletionPause { clock }
        assertFalse(pause.active())
        pause.start()
        clock += 899_999_999_999L
        assertTrue(pause.active())
        clock++
        assertFalse(pause.active())
        pause.start()
        pause.end()
        assertFalse(pause.active())
    }
}
