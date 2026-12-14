// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.agent.clients

import ai.koog.prompt.executor.clients.openai.base.models.Content
import ai.koog.prompt.executor.clients.openai.base.models.OpenAIMessage
import ee.carlrobert.codegpt.settings.service.custom.CustomServiceChatCompletionSettingsState
import kotlinx.serialization.json.*
import org.assertj.core.api.Assertions.assertThat
import org.junit.Test
import org.junit.Assert.assertThrows

class CustomOpenAILLMClientBodyTransformTest {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }

    @Test
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    fun usageInFinalStreamChunkSurvivesEmptyChoices() {
        val streamJson = Json(json) { namingStrategy = JsonNamingStrategy.SnakeCase }
        val chunk = decodeInternalChatStreamChunk(streamJson,
            """{"id":"fixture","object":"chat.completion.chunk","created":1,"model":"test","choices":[],"usage":{"prompt_tokens":7,"completion_tokens":4,"total_tokens":11}}""",
            null)
        assertThat(chunk.choices).isEmpty()
        assertThat(chunk.usage?.totalTokens).isEqualTo(11)
    }

    @Test
    fun streamingUsageRespectsOptInAndExistingOptions() {
        fun options(body: Map<String, Any>, streaming: Boolean, request: Boolean) =
            buildCustomOpenAIAdditionalProperties(body, emptyList(), streaming, json, request)
                ?.get("stream_options")?.jsonObject

        assertThat(options(emptyMap(), true, false)).isNull()
        assertThat(options(emptyMap(), false, true)).isNull()
        assertThat(options(emptyMap(), true, true)?.get("include_usage")).isEqualTo(JsonPrimitive(true))
        val body = mapOf("stream_options" to mapOf("other" to true))
        val merged = requireNotNull(options(body, true, true))
        assertThat(merged["include_usage"]).isEqualTo(JsonPrimitive(true))
        assertThat(merged["other"]).isEqualTo(JsonPrimitive(true))
        val disabled = mapOf("stream_options" to mapOf("include_usage" to false))
        assertThat(options(disabled, true, true)?.get("include_usage")).isEqualTo(JsonPrimitive(false))
    }

    @Test
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    fun emitsAgentThinkingDeltasSeparatelyFromTextAndTools() {
        val received = mutableListOf<String>()
        val streamJson = Json(json) { namingStrategy = JsonNamingStrategy.SnakeCase }
        fun chunk(delta: String, finish: String? = null, observing: Boolean = true) =
            decodeInternalChatStreamChunk(
                streamJson,
                """{"id":"fixture","object":"chat.completion.chunk","created":1,"model":"test","choices":[{"index":0,"finish_reason":${JsonPrimitive(finish)},"delta":$delta}]}""",
                if (observing) { text -> received.add(text) } else null
            )
        val progress = chunk("""{"reasoning_content":"Checking"}""")
        assertThat(received).containsExactly("Checking")
        assertThat(progress.choices.single().delta.content).isNull()
        chunk("""{"reasoning_content":" the file"}""")
        val answer = chunk(
            """{"reasoning_summary":"Verified the method.","reasoning_content":"Duplicate","content":"Found it."}"""
        )
        assertThat(answer.choices.single().delta.content).isEqualTo("Found it.")
        assertThat(received).containsExactly("Checking", " the file", "Verified the method.")

        val tool = chunk("""{"tool_calls":[{"index":0,"id":"x","type":"function","function":{"name":"Read","arguments":"{}"}}]}""", "tool_calls")
        assertThat(tool.choices.single().delta.toolCalls?.single()?.function?.name).isEqualTo("Read")
        assertThat(tool.choices.single().finishReason).isEqualTo("tool_calls")
        chunk("""{"reasoning":"Ignored without an observer"}""", observing = false)
        assertThat(received).hasSize(3)
    }

    @Test
    fun `should transform nested placeholder values in custom body`() {
        val body = mapOf(
            "model" to "gpt-test",
            "payload" to mapOf(
                "prompt_alias" to $$"$PROMPT",
                "messages_alias" to $$"$OPENAI_MESSAGES",
                "items" to listOf(
                    mapOf("kind" to "prompt", "value" to $$"$PROMPT"),
                    mapOf("kind" to "messages", "value" to $$"$OPENAI_MESSAGES"),
                )
            ),
        )

        val properties = buildCustomOpenAIAdditionalProperties(
            body = body,
            messages = listOf(
                OpenAIMessage.System(content = Content.Text("System instructions")),
                OpenAIMessage.User(content = Content.Text("Write a test")),
            ),
            streamRequest = true,
            json = json
        ) ?: emptyMap()

        val payload = properties.getValue("payload").jsonObject
        val payloadItems = payload.getValue("items").jsonArray
        assertThat(payload.getValue("prompt_alias").jsonPrimitive.content)
            .isEqualTo("System instructions\n\nWrite a test")
        assertThat(
            payload.getValue("messages_alias").jsonArray
                .map { message ->
                    val msg = message.jsonObject
                    msg.getValue("role").jsonPrimitive.content to msg.getValue("content").jsonPrimitive.content
                }
        ).containsExactly(
            "system" to "System instructions",
            "user" to "Write a test"
        )
        assertThat(
            payloadItems.map { item ->
                val node = item.jsonObject
                Triple(
                    node.getValue("kind").jsonPrimitive.content,
                    node.getValue("value").toString().startsWith("["),
                    node.getValue("value").toString().startsWith("\"")
                )
            }
        ).containsExactly(
            Triple("prompt", false, true),
            Triple("messages", true, false)
        )
        assertThat(payloadItems[0].jsonObject.getValue("value").jsonPrimitive.content)
            .isEqualTo("System instructions\n\nWrite a test")
        assertThat(
            payloadItems[1].jsonObject.getValue("value").jsonArray
                .map { it.jsonObject.getValue("role").jsonPrimitive.content }
        ).containsExactly("system", "user")
    }

    @Test
    fun `should preserve nested arrays and objects in custom body`() {
        val body = mapOf(
            "model" to "gpt-test",
            "config" to mapOf(
                "temperature" to 0.2,
                "enabled" to true,
                "tags" to listOf("alpha", 2, false),
                "nested" to mapOf("arr" to listOf(mapOf("k" to "v")))
            )
        )

        val properties = buildCustomOpenAIAdditionalProperties(
            body = body,
            messages = listOf(OpenAIMessage.User(content = Content.Text("hello"))),
            streamRequest = true,
            json = json
        ) ?: emptyMap()

        val config = properties.getValue("config").jsonObject
        assertThat(config.getValue("temperature").jsonPrimitive.double).isEqualTo(0.2)
        assertThat(config.getValue("enabled").jsonPrimitive.boolean).isTrue()
        assertThat(
            config.getValue("tags").jsonArray
                .map { it.jsonPrimitive.content }).containsExactly("alpha", "2", "false")
        assertThat(
            config.getValue("nested").jsonObject.getValue("arr").jsonArray
                .map { it.jsonObject.getValue("k").jsonPrimitive.content }
        ).containsExactly("v")
    }

    @Test
    fun `should replace nested stream flags when stream is disabled`() {
        val body = mapOf(
            "model" to "gpt-test",
            "stream" to "true",
            "config" to mapOf(
                "stream" to "true",
                "note" to "ordinary metadata"
            ),
            "items" to listOf(
                mapOf("stream" to "true"),
                "ordinary item"
            )
        )

        val properties = buildCustomOpenAIAdditionalProperties(
            body = body,
            messages = listOf(OpenAIMessage.User(content = Content.Text("hello"))),
            streamRequest = false,
            json = json
        ) ?: emptyMap()

        assertThat(properties).doesNotContainKey("stream")
        assertThat(
            listOf(
                properties.getValue("config").jsonObject.getValue("stream").jsonPrimitive.boolean,
                properties.getValue("items").jsonArray[0].jsonObject.getValue("stream").jsonPrimitive.boolean
            )
        ).containsExactly(false, false)
        assertThat(
            listOf(
                properties.getValue("config").jsonObject.getValue("note").jsonPrimitive.content,
                properties.getValue("items").jsonArray[1].jsonPrimitive.content
            )
        ).containsExactly("ordinary metadata", "ordinary item")
    }

    @Test
    fun `should enable custom openai streaming only when body stream is explicitly true`() {
        val defaultState = CustomServiceChatCompletionSettingsState().apply {
            body.remove("stream")
        }
        val disabledState = CustomServiceChatCompletionSettingsState().apply {
            body["stream"] = false
        }
        val enabledState = CustomServiceChatCompletionSettingsState().apply {
            body["stream"] = true
        }
        val enabledStringState = CustomServiceChatCompletionSettingsState().apply {
            body["stream"] = "true"
        }

        assertThat(defaultState.shouldStream()).isFalse()
        assertThat(disabledState.shouldStream()).isFalse()
        assertThat(enabledState.shouldStream()).isTrue()
        assertThat(enabledStringState.shouldStream()).isTrue()
    }
    @Test
    fun `user and tool source literals survive message and prompt expansion`() {
        val literal = $$"$CUSTOM_SERVICE_API_KEY"
        val messages = listOf(
            OpenAIMessage.User(content = Content.Text("User source: $literal")),
            OpenAIMessage.Tool(content = Content.Text("Tool source: $literal"), toolCallId = "synthetic-call")
        )
        val properties = requireNotNull(buildCustomOpenAIAdditionalProperties(
            body = mapOf("message_alias" to $$"$OPENAI_MESSAGES", "prompt_alias" to $$"$PROMPT"),
            messages = messages,
            streamRequest = true,
            json = json
        ))
        val contents = properties.getValue("message_alias").jsonArray.map {
            it.jsonObject.getValue("content").jsonPrimitive.content
        }
        assertThat(contents).containsExactly("User source: $literal", "Tool source: $literal")
        assertThat(properties.getValue("prompt_alias").jsonPrimitive.content).contains(literal)
    }

    @Test
    fun `configured credential placeholders cannot be expanded into model bodies`() {
        assertThrows(IllegalStateException::class.java) {
            buildCustomOpenAIAdditionalProperties(
                body = mapOf("nested" to mapOf("token" to $$"Bearer $CUSTOM_SERVICE_API_KEY")),
                messages = listOf(OpenAIMessage.User(content = Content.Text("synthetic input"))),
                streamRequest = true,
                json = json
            )
        }
    }

}
