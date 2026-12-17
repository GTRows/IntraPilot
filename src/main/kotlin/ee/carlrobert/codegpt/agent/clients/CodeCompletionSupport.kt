// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.agent.clients

import com.fasterxml.jackson.databind.JsonNode
import ee.carlrobert.codegpt.codecompletions.InfillRequest
import ee.carlrobert.codegpt.completions.CompletionError
import ee.carlrobert.codegpt.util.JsonMapper
import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.client.statement.bodyAsChannel
import io.ktor.utils.io.readUTF8Line
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlin.coroutines.CoroutineContext
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import io.ktor.http.isSuccess

internal const val MAX_COMPLETION_TOKENS = 128
internal const val CUSTOM_SERVICE_API_KEY_PLACEHOLDER = "${'$'}CUSTOM_SERVICE_API_KEY"
private val CHAT_FIM_PROMPT_TAGS = setOf("<PREFIX>", "</PREFIX>", "<SUFFIX>", "</SUFFIX>")
private val CHAT_FIM_CODE_BLOCK = Regex("""(?s)```[A-Za-z0-9_+.-]*[ \t]*\r?\n(.*?)\r?\n[ \t]*```""")

internal interface CodeCompletionCapable : AutoCloseable {
    suspend fun getCodeCompletion(infillRequest: InfillRequest): String
}

internal class CodeCompletionClientException(
    val statusCode: Int,
    val body: String
) : RuntimeException("HTTP $statusCode: $body")

internal fun Throwable.toCompletionError(): CompletionError {
    return when (this) {
        is CodeCompletionClientException -> CompletionError(
            message = extractErrorMessage(body).ifBlank {
                "Request failed with status $statusCode"
            }
        )

        else -> CompletionError(message ?: "Request failed")
    }
}

internal suspend fun postCompletionJson(
    client: HttpClient,
    url: String,
    headers: Map<String, String>,
    body: String
): String {
    val stream = currentCoroutineContext()[EditorCompletionStream.Key] != null
    val requestBody = if (stream) EditorCompletionStream.request(body) else body
    return client.preparePost(url) {
        contentType(ContentType.Application.Json)
        header(HttpHeaders.Accept, ContentType.Application.Json.toString())
        headers.forEach { (key, value) -> header(key, value) }
        setBody(requestBody)
    }.execute { response ->
        if (stream) {
            val channel = response.bodyAsChannel()
            try {
                check(response.status.isSuccess()) { "Streaming completion rejected. Check streaming support." }
                return@execute EditorCompletionStream.collect { channel.readUTF8Line(16_384) }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                error("Streaming completion unavailable. Check the approved model's streaming support.")
            } finally {
                channel.cancel(null)
            }
        }
        val payload = response.bodyAsText()
        if (!response.status.isSuccess()) {
            throw CodeCompletionClientException(response.status.value, payload)
        }
        payload
    }
}

internal object EditorCompletionStream : CoroutineContext.Element {
    object Key : CoroutineContext.Key<EditorCompletionStream>
    override val key: CoroutineContext.Key<*> get() = Key

    fun request(body: String): String {
        val model = ConnectionPolicy.requestModel(body.toByteArray())
        val root = JsonMapper.mapper.readTree(body) as com.fasterxml.jackson.databind.node.ObjectNode
        require(root.path("model").textValue() == model)
        root.put("stream", true)
        val options = root.get("stream_options") ?: root.putObject("stream_options")
        require(options is com.fasterxml.jackson.databind.node.ObjectNode)
        options.put("include_usage", true)
        return root.toString()
    }

    internal suspend fun collect(next: suspend () -> String?): String {
        val text = StringBuilder()
        var usage: JsonNode? = null
        var bytes = 0
        fun result(value: String): String {
            val root = JsonMapper.mapper.createObjectNode()
            val choice = root.putArray("choices").addObject()
            choice.put("text", value)
            choice.putObject("message").put("role", "assistant").put("content", value)
            usage?.let { root.set<JsonNode>("usage", it) }
            return root.toString()
        }
        repeat(1024) {
            currentCoroutineContext().ensureActive()
            val line = next() ?: error("Incomplete completion stream")
            bytes += line.toByteArray().size
            require(bytes <= 256 * 1024)
            if (!line.startsWith("data:")) return@repeat
            val data = line.removePrefix("data:").trim()
            if (data == "[DONE]") return result(text.toString())
            val frame = JsonMapper.mapper.readTree(data)
            require(!frame.hasNonNull("error"))
            frame.path("usage").takeIf { it.isObject }?.let { usage = it }
            val choice = frame.path("choices").path(0)
            if (choice.path("index").asInt(0) != 0) return@repeat
            val delta = choice.path("delta").path("content").textValue()
                ?: choice.path("text").textValue() ?: return@repeat
            require(text.length + delta.length <= 8192)
            for (character in delta) {
                text.append(character)
                val partial = repeatedPrefix(text)
                if (partial != null) return result(partial)
            }
        }
        error("Completion stream exceeded its frame limit")
    }

    // Retain only complete lines preceding the loop. The editor formatter supplies the caret indentation.
    private fun repeatedPrefix(text: StringBuilder): String? {
        val end = text.length
        for (size in 4..minOf(96, end / 3)) {
            val start = end - 3 * size
            if (!text.regionMatches(start, text, start + size, size * 2)) continue
            val block = text.substring(start, start + size)
            if (block.none { it.isLetterOrDigit() } || block.length < 12 && '\n' !in block) continue
            val prefix = if (text[start] == '\n') text.substring(0, start).trimEnd()
                else text.substring(0, start).substringBeforeLast('\n', "").trimEnd()
            if (prefix.lineSequence().any { line ->
                    val indent = line.takeWhile { it == ' ' || it == '\t' }
                    indent.length > 80 || ' ' in indent && '\t' in indent
                }) return ""
            return prefix
        }
        return null
    }
}

internal fun parseOpenAITextCompletion(root: JsonNode): String {
    val choice = root.path("choices").firstOrNull() ?: return ""
    return choice.path("text").asText("")
}

internal fun parseOpenAIChatCompletion(root: JsonNode, chatBasedFim: Boolean): String {
    val choice = root.path("choices").firstOrNull() ?: return ""
    val completion = choice.path("message").path("content").asText("")
        .ifBlank { choice.path("delta").path("content").asText("") }
    if (!chatBasedFim) return completion
    val lines = completion.lines().map { it.trim().removeSuffix(":") }.toSet()
    if (lines.any { it in CHAT_FIM_PROMPT_TAGS }) return ""
    if ("PREFIX" in lines && "SUFFIX" in lines) return ""
    if (lines.none { it.startsWith("```") }) return completion

    val code = CHAT_FIM_CODE_BLOCK.matchEntire(completion.trim())?.groupValues?.get(1).orEmpty()
    return code.takeUnless { it.lineSequence().any { line -> line.trimStart().startsWith("```") } }.orEmpty()
}

internal fun parseOllamaCompletion(payload: String): String {
    val root = JsonMapper.mapper.readTree(payload)
    return root.path("response").asText()
        .ifBlank { root.path("message").path("content").asText() }
}

internal fun parseLlamaCompletion(payload: String): String {
    return JsonMapper.mapper.readTree(payload).path("content").asText("")
}

internal fun buildOpenAIStyleCompletionBody(model: String, infillRequest: InfillRequest): String {
    return JsonMapper.mapper.writeValueAsString(
        mapOf(
            "model" to model,
            "prompt" to infillRequest.prefix,
            "suffix" to infillRequest.suffix,
            "stream" to false,
            "max_tokens" to MAX_COMPLETION_TOKENS,
            "temperature" to 0.0,
            "frequency_penalty" to 0.0,
            "presence_penalty" to 0.0,
            "stop" to infillRequest.stopTokens.ifEmpty { null }
        ).filterValues { it != null }
    )
}

private fun JsonNode.firstOrNull(): JsonNode? {
    return if (isArray && size() > 0) get(0) else null
}

private fun extractErrorMessage(body: String): String {
    return runCatching {
        val root = JsonMapper.mapper.readTree(body)
        root.path("error").path("message").asText()
            .ifBlank { root.path("message").asText() }
            .ifBlank { body }
    }.getOrDefault(body)
}
