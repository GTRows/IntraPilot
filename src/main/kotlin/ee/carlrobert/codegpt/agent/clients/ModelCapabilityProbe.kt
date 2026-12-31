package ee.carlrobert.codegpt.agent.clients

import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.content.TextContent
import io.ktor.utils.io.readRemaining
import io.ktor.utils.io.readUTF8Line
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.io.readByteArray

internal data class ModelChecks(val read: Boolean, val edit: Boolean, val stream: Boolean, val json: Boolean) {
    val passed get() = listOf(read, edit, stream, json).count { it }
    val recommendation get() = when {
        passed == 4 -> "Try Build"
        read && stream -> "Try Plan"
        stream -> "Try Chat"
        else -> "Review the model settings"
    }

    fun label(): String = listOf("Read" to read, "Edit" to edit, "Stream" to stream, "JSON" to json)
        .joinToString(" | ") { (check, result) -> check + if (result) " passed" else " unverified" }
}

internal object ModelCapabilityProbe {
    private const val LIMIT = 32_768
    private val mapper = ObjectMapper().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)

    enum class Sample(val tool: String, val expected: String) {
        READ("Read", """{"file_path":"fixture.txt","offset":1,"limit":3}"""),
        EDIT("Edit", """{"file_path":"fixture.txt","old_string":"blue","new_string":"green","short_description":"Change color"}"""),
        STREAM("", """{"answer":42}""")
    }

    private data class Key(val service: String, val endpoint: String, val model: String, val version: Long)
    private val checks = linkedMapOf<Key, ModelChecks>()

    @Synchronized
    fun result(service: String, endpoint: String, model: String): ModelChecks? =
        checks[Key(service, endpoint, model, HttpClientProvider.configurationVersion())]

    @Synchronized
    private fun remember(key: Key, report: ModelChecks) {
        checks[key] = report
        if (checks.size > 32) checks.remove(checks.keys.first())
    }

    fun body(model: String, sample: Sample): String = mapper.createObjectNode().apply {
        put("model", model)
        put("stream", sample == Sample.STREAM)
        put("max_tokens", 192)
        val prompt = if (sample == Sample.STREAM) "Return only this JSON object: " + sample.expected
            else "Call " + sample.tool + " once with exactly these synthetic arguments: " + sample.expected
        putArray("messages").addObject().put("role", "user").put("content", prompt)
        if (sample != Sample.STREAM) {
            val function = putArray("tools").addObject().put("type", "function").putObject("function")
            function.put("name", sample.tool)
            function.put("description", "Synthetic test only. No operation is executed.")
            val parameters = function.putObject("parameters").put("type", "object")
            val properties = parameters.putObject("properties")
            val required = parameters.putArray("required")
            mapper.readTree(sample.expected).properties().forEach { (key, value) ->
                required.add(key)
                properties.putObject(key).put("type", if (value.isIntegralNumber) "integer" else "string")
            }
        }
    }.toString()

    private fun choice(root: com.fasterxml.jackson.databind.JsonNode): com.fasterxml.jackson.databind.JsonNode? {
        val choices = root.path("choices")
        if (root.hasNonNull("error") || !choices.isArray || choices.size() != 1) return null
        val item = choices.path(0)
        val index = item.path("index")
        return item.takeIf { item.isObject && (index.isMissingNode || index.isInt && index.intValue() == 0) }
    }

    fun validTool(sample: Sample, response: ByteArray): Boolean {
        if (sample == Sample.STREAM || response.size !in 1..LIMIT) return false
        return runCatching {
            val root = mapper.readTree(response)
            val message = choice(root)?.path("message") ?: return false
            val calls = message.path("tool_calls")
            val call = calls.path(0)
            val fn = call.path("function")
            message.path("role").asText() == "assistant" &&
                calls.isArray && calls.size() == 1 && call.path("type").asText() == "function" &&
                call.path("id").isTextual && call.path("id").asText().isNotBlank() &&
                fn.path("name").asText() == sample.tool && fn.path("arguments").isTextual &&
                mapper.readTree(fn.path("arguments").asText()) == mapper.readTree(sample.expected)
        }.getOrDefault(false)
    }

    internal suspend fun streamResult(next: suspend () -> String?): Pair<Boolean, Boolean> {
        val answer = StringBuilder()
        var total = 0
        repeat(160) {
            currentCoroutineContext().ensureActive()
            val line = next() ?: return false to false
            total += line.toByteArray(Charsets.UTF_8).size + 1
            if (total > LIMIT) return false to false
            if (!line.startsWith("data:")) return@repeat
            val data = line.removePrefix("data:").trim()
            if (data == "[DONE]") {
                val json = runCatching { mapper.readTree(answer.toString()) == mapper.readTree(Sample.STREAM.expected) }
                return answer.isNotBlank() to json.getOrDefault(false)
            }
            val root = runCatching { mapper.readTree(data) }.getOrNull() ?: return false to false
            if (!root.hasNonNull("error") && root.path("usage").isObject &&
                root.path("choices").isArray && root.path("choices").size() == 0) return@repeat
            val delta = choice(root)?.path("delta") ?: return false to false
            if (!delta.isObject || delta.hasNonNull("tool_calls") || delta.hasNonNull("function_call")) return false to false
            val text = delta.path("content")
            if (text.isTextual) answer.append(text.asText())
        }
        return false to false
    }

    suspend fun run(service: String, endpoint: String, model: String): ModelChecks = withContext(Dispatchers.IO) {
        val version = HttpClientProvider.configurationVersion()
        val key = Key(service, endpoint, model, version)
        val connection = ConnectionPolicy.approve(service, endpoint)
        require(model in connection.models)
        val client = HttpClientProvider.createHttpClient(service, endpoint, version)
        try {
            withTimeout(45_000) {
                suspend fun sample(kind: Sample): Pair<Boolean, Boolean> {
                    currentCoroutineContext().ensureActive()
                    ConnectionPolicy.verify(connection)
                    check(version == HttpClientProvider.configurationVersion())
                    return client.preparePost(endpoint) {
                        setBody(TextContent(body(model, kind), ContentType.Application.Json))
                    }.execute { response ->
                        val channel = response.bodyAsChannel()
                        try {
                            if (response.status.value in setOf(400, 422)) return@execute false to false
                            check(response.status.value == 200)
                            if (kind == Sample.STREAM) streamResult { channel.readUTF8Line(8192) }
                            else validTool(kind, channel.readRemaining(LIMIT + 1L).readByteArray()) to false
                        } finally {
                            channel.cancel(null)
                        }
                    }
                }
                val read = sample(Sample.READ).first
                val edit = sample(Sample.EDIT).first
                val (stream, json) = sample(Sample.STREAM)
                currentCoroutineContext().ensureActive()
                ConnectionPolicy.verify(connection)
                check(version == HttpClientProvider.configurationVersion())
                ModelChecks(read, edit, stream, json).also { remember(key, it) }
            }
        } finally {
            HttpClientProvider.closeFamily(client)
        }
    }
}
