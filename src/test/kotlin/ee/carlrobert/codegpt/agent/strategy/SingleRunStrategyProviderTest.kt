// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.agent.strategy

import ai.koog.prompt.dsl.Prompt
import ai.koog.prompt.llm.LLMProvider
import ai.koog.prompt.message.Message
import ai.koog.prompt.message.RequestMetaInfo
import ai.koog.prompt.message.ResponseMetaInfo
import ai.koog.prompt.tokenizer.OnDemandTokenizer
import ai.koog.prompt.tokenizer.Tokenizer
import ee.carlrobert.codegpt.agent.normalizeToolArgumentsJson
import ee.carlrobert.codegpt.agent.clients.CustomOpenAILLMClient
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import kotlin.test.Test
import java.util.concurrent.atomic.AtomicInteger

class SingleRunStrategyProviderTest {

    @Test
    fun compactThresholdCountsReadResultsAddedAfterReportedUsage() {
        val tokenizer = OnDemandTokenizer(object : Tokenizer {
            override fun countTokens(text: String): Int = text.length
        })
        val exceedsLimit = buildHistoryTooBigPredicate(100)
        val read = Message.Tool.Call("read-1", "Read", "{}", ResponseMetaInfo.Empty.copy(totalTokensCount = 80))
        val response = Prompt(listOf(read), "compact-budget")
        val smallResult = Message.Tool.Result("read-1", "Read", "x".repeat(19), RequestMetaInfo.Empty)
        val largeResult = Message.Tool.Result("read-1", "Read", "x".repeat(20), RequestMetaInfo.Empty)

        assertThat(exceedsLimit(response, tokenizer)).isFalse()
        assertThat(exceedsLimit(response.copy(messages = listOf(read, smallResult)), tokenizer)).isFalse()
        assertThat(exceedsLimit(response.copy(messages = listOf(read, largeResult)), tokenizer)).isTrue()
    }

    @Test
    fun repeatedClarificationsCannotLoop() {
        val question = Message.Tool.Call("question", "AskUserQuestion", "{}", ResponseMetaInfo.Empty)
        val attempts = AtomicInteger()

        assertThat(limitAgentClarifications(listOf(question), attempts)).containsExactly(question)
        assertThat(limitAgentClarifications(listOf(question), attempts)).containsExactly(question)
        assertThat(limitAgentClarifications(listOf(question), attempts))
            .singleElement().isInstanceOf(Message.Assistant::class.java)
    }

    @Test
    fun prematureExitDoesNotPreventInspectingTheProject() {
        val exit = Message.Tool.Call("exit", "__exit__", """{"message":"Done"}""", ResponseMetaInfo.Empty)
        val read = Message.Tool.Call("read", "Read", """{"file_path":"pom.xml"}""", ResponseMetaInfo.Empty)

        assertThat(discardPrematureAgentExit(listOf(exit, read))).containsExactly(read)
        assertThat(discardPrematureAgentExit(listOf(exit))).containsExactly(exit)
    }

    @Test
    fun `exit becomes a terminal assistant response with the original usage metadata`() {
        val exit = Message.Tool.Call("exit-1", "__exit__", """{"message":"Final result"}""", ResponseMetaInfo.Empty)

        assertThat(resolveAgentExit(listOf(exit)))
            .isEqualTo(Message.Assistant("Final result", exit.metaInfo))
        assertThat(resolveAgentExit(listOf(Message.Assistant("I will summarize.", exit.metaInfo), exit)))
            .isEqualTo(Message.Assistant("Final result", exit.metaInfo))
    }

    @Test
    fun `invalid exit or exit with another tool fails before routing a tool batch`() {
        val exit = Message.Tool.Call("exit-1", "__exit__", """{"message":"Final result"}""", ResponseMetaInfo.Empty)
        val invalidExit = Message.Tool.Call("exit-2", "__exit__", "{}", ResponseMetaInfo.Empty)
        val edit = Message.Tool.Call("edit-1", "Edit", "{}", ResponseMetaInfo.Empty)

        assertThat(resolveAgentExit(listOf(edit))).isNull()
        assertThatThrownBy { resolveAgentExit(listOf(exit, edit)) }
            .hasMessage("The model returned an exit request with other tools.")
        assertThatThrownBy { resolveAgentExit(listOf(invalidExit)) }
            .hasMessage("The model ended the run without a valid final message.")
        val duplicateMessage = Message.Tool.Call(
            "exit-3", "__exit__", """{"message":"First","message":"Second"}""", ResponseMetaInfo.Empty
        )
        assertThatThrownBy { resolveAgentExit(listOf(duplicateMessage)) }
            .hasMessage("The model ended the run without a valid final message.")
    }

    @Test
    fun `extract assistant output prefers assistant text when available`() {
        val responses = listOf(
            Message.Reasoning(content = "Reasoning text", metaInfo = ResponseMetaInfo.Empty),
            Message.Assistant("Final answer", ResponseMetaInfo.Empty)
        )

        val actual = extractAssistantOutput(responses)

        assertThat(actual).isEqualTo("Final answer")
    }

    @Test
    fun `extract assistant output falls back to reasoning when assistant text is blank`() {
        val responses = listOf(
            Message.Reasoning(content = "Reasoning text", metaInfo = ResponseMetaInfo.Empty),
            Message.Assistant("", ResponseMetaInfo.Empty)
        )

        val actual = extractAssistantOutput(responses)

        assertThat(actual).isEqualTo("<think>Reasoning text</think>")
    }

    @Test
    fun `appendable responses keeps reasoning fallback for non google when assistant is blank`() {
        val responses = listOf(
            Message.Reasoning(content = "Reasoning text", metaInfo = ResponseMetaInfo.Empty),
            Message.Assistant("", ResponseMetaInfo.Empty)
        )

        val actual = appendableResponses(responses, LLMProvider.OpenAI)

        assertThat(actual)
            .singleElement()
            .isInstanceOf(Message.Reasoning::class.java)
    }

    @Test
    fun `appendable responses removes reasoning for non google when assistant has text`() {
        val responses = listOf(
            Message.Reasoning(content = "Reasoning text", metaInfo = ResponseMetaInfo.Empty),
            Message.Assistant("Final answer", ResponseMetaInfo.Empty)
        )

        val actual = appendableResponses(responses, LLMProvider.OpenAI)

        assertThat(actual)
            .singleElement()
            .isInstanceOf(Message.Assistant::class.java)
    }

    @Test
    fun `internal model keeps assistant text when reasoning is also present`() {
        val responses = listOf(
            Message.Reasoning(content = "Reasoning text", metaInfo = ResponseMetaInfo.Empty),
            Message.Assistant("Final answer", ResponseMetaInfo.Empty)
        )

        val actual = appendableResponses(responses, CustomOpenAILLMClient.CustomOpenAI)

        assertThat(actual.map { it::class.simpleName })
            .containsExactly("Assistant")
    }

    @Test
    fun `internal model keeps assistant text and tool calls in a tool turn`() {
        val responses = listOf(
            Message.Reasoning(content = "Reasoning text", metaInfo = ResponseMetaInfo.Empty),
            Message.Assistant("I will inspect the file.", ResponseMetaInfo.Empty),
            Message.Tool.Call(
                id = "tool-1",
                tool = "Read",
                content = """{"path":"build.gradle.kts"}""",
                metaInfo = ResponseMetaInfo.Empty
            )
        )

        val actual = appendableResponses(responses, CustomOpenAILLMClient.CustomOpenAI)
        val toolCall = actual.filterIsInstance<Message.Tool.Call>().single()

        assertThat(actual.map { it::class.simpleName })
            .containsExactly("Assistant", "Call")
        assertThat(toolCall.tool).isEqualTo("Read")
        assertThat(toolCall.content).isEqualTo("""{"path":"build.gradle.kts"}""")
    }

    @Test
    fun `normalize tool arguments unwraps string encoded json object`() {
        val actual = normalizeToolArgumentsJson("\"{\\\"file_path\\\":\\\"/tmp/fixture.txt\\\"}\"")

        assertThat(actual).isEqualTo("""{"file_path":"/tmp/fixture.txt"}""")
    }
}
