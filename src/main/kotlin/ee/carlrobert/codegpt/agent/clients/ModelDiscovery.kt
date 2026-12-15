package ee.carlrobert.codegpt.agent.clients

import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import io.ktor.client.request.prepareGet
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.content.TextContent
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpStatusCode
import io.ktor.utils.io.readRemaining
import io.ktor.utils.io.readUTF8Line
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.io.readByteArray

internal class ModelCatalogNotApproved : IllegalStateException()

internal class ModelCatalogHttpError(val status: Int) : IllegalStateException()

internal data class CatalogModel(val id: String, val contextWindow: Long?)

internal data class ContextDetection(val limit: Long? = null, val minimum: Long? = null)

internal object ModelDiscovery {
    private const val RESPONSE_LIMIT = 256 * 1024
    private const val REQUEST_TIMEOUT_MILLIS = 20_000L
    private val mapper = ObjectMapper()
        .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)

    suspend fun listModels(serviceId: String, endpoint: String): List<CatalogModel> = withContext(Dispatchers.IO) {
        val version = HttpClientProvider.configurationVersion()
        val connection = ConnectionPolicy.approve(serviceId, endpoint)
        fetchModels(connection, version)
    }

    private suspend fun fetchModels(connection: ApprovedConnection, version: Long): List<CatalogModel> {
        val catalog = connection.modelsUri ?: throw ModelCatalogNotApproved()
        val client = HttpClientProvider.createCatalogHttpClient(connection, version)
        try {
            return withTimeout(REQUEST_TIMEOUT_MILLIS) {
                client.prepareGet(catalog.toString()).execute { response ->
                    if (response.status != HttpStatusCode.OK) throw ModelCatalogHttpError(response.status.value)
                    val bytes = response.bodyAsChannel().readRemaining((RESPONSE_LIMIT + 1).toLong()).readByteArray()
                    val models = parseModels(bytes, connection.models)
                    ConnectionPolicy.verify(connection)
                    models
                }
            }
        } finally {
            HttpClientProvider.closeFamily(client)
        }
    }

    suspend fun detectContext(serviceId: String, endpoint: String, model: String): ContextDetection =
        withContext(Dispatchers.IO) {
            val version = HttpClientProvider.configurationVersion()
            val connection = ConnectionPolicy.approve(serviceId, endpoint)
            require(model in connection.models)
            withTimeout(REQUEST_TIMEOUT_MILLIS) {
                val result = resolveContext(model, connection.modelsUri != null, {
                    fetchModels(connection, version)
                }) {
                    val client = HttpClientProvider.createHttpClient(serviceId, endpoint, version)
                    try {
                        measureContext { output, padding ->
                            ConnectionPolicy.verify(connection)
                            check(version == HttpClientProvider.configurationVersion())
                            client.preparePost(endpoint) {
                                setBody(TextContent(probeBody(model, output, padding), ContentType.Application.Json))
                            }.execute { response ->
                                val status = response.status.value
                                if (status !in listOf(200, 400, 413, 422)) throw ModelCatalogHttpError(status)
                                val channel = response.bodyAsChannel()
                                try {
                                    if (status == 200 && output > 1) {
                                        // Stop at the first data frame. Some gateways stream validation errors.
                                        for (i in 1..4) {
                                            val line = channel.readUTF8Line(4096)?.trim() ?: break
                                            if (line.startsWith("data:") || line.startsWith("{")) {
                                                return@execute parseProbe(status, line.removePrefix("data:").toByteArray())
                                            }
                                        }
                                        Probe.Unknown
                                    } else {
                                        parseProbe(status, channel.readRemaining(16_385L).readByteArray())
                                    }
                                } finally {
                                    channel.cancel(null)
                                }
                            }
                        }
                    } finally {
                        HttpClientProvider.closeFamily(client)
                    }
                }
                ConnectionPolicy.verify(connection)
                check(version == HttpClientProvider.configurationVersion())
                result
            }
        }

    internal suspend fun resolveContext(
        model: String, hasCatalog: Boolean,
        catalog: suspend () -> List<CatalogModel>, probe: suspend () -> ContextDetection
    ): ContextDetection {
        if (hasCatalog) {
            try {
                catalog().singleOrNull { it.id == model }?.contextWindow?.let { return ContextDetection(it) }
            } catch (failure: ModelCatalogHttpError) {
                if (failure.status != 404 && failure.status != 405) throw failure
            }
        }
        currentCoroutineContext().ensureActive()
        return probe()
    }

    internal sealed interface Probe {
        data class Reported(val limit: Long) : Probe
        data class Accepted(val input: Long?) : Probe
        data object ContextExceeded : Probe
        data object OutputRestricted : Probe
        data object Unknown : Probe
    }

    private const val CEILING = 262_145

    internal suspend fun measureContext(send: suspend (Int, Int) -> Probe): ContextDetection {
        suspend fun ask(output: Int, padding: Int = 0): Probe {
            currentCoroutineContext().ensureActive()
            return send(output, padding).also { currentCoroutineContext().ensureActive() }
        }

        val first = ask(CEILING)
        if (first is Probe.Reported) return ContextDetection(first.limit)
        if (first == Probe.Unknown) return ContextDetection()

        // An accepted output budget can be silently reduced. Measure real inputs instead.
        if (first != Probe.ContextExceeded) {
            var minimum: Long? = null
            for (padding in listOf(2048, 8192)) {
                when (val result = ask(1, padding)) {
                    is Probe.Reported -> return ContextDetection(result.limit)
                    is Probe.Accepted -> {
                        val count = result.input ?: break
                        if (count <= (minimum ?: 0)) break
                        minimum = count
                    }
                    else -> break
                }
            }
            return ContextDetection(minimum = minimum)
        }

        // Calibrate the chat template using the server's own tokenizer.
        val calibration = ask(1)
        if (calibration is Probe.Reported) return ContextDetection(calibration.limit)
        val input = (calibration as? Probe.Accepted)?.input?.takeIf { it in 1..1024 }
            ?: return ContextDetection()
        val unknown = ContextDetection()
        val windows = intArrayOf(
            2048, 4096, 8192, 12288, 16384, 24576, 32000, 32768, 49152, 64000, 65536,
            98304, 100000, 114688, 128000, 131072, 196608, 200000, 256000, 262144
        )
        var low = -1
        var high = windows.size
        while (high - low > 1) {
            val mid = (low + high) / 2
            when (val result = ask(windows[mid] - input.toInt())) {
                is Probe.Reported -> return ContextDetection(result.limit)
                is Probe.Accepted -> low = mid
                Probe.ContextExceeded -> high = mid
                else -> return unknown
            }
        }
        if (low < 0) return unknown
        val output = windows[low] - input.toInt()
        // Require an exact transition and verify that more input moves the boundary.
        for ((budget, padding) in listOf(output + 1 to 0, output to 64)) {
            when (val check = ask(budget, padding)) {
                is Probe.Reported -> return ContextDetection(check.limit)
                Probe.ContextExceeded -> Unit
                else -> return unknown
            }
        }
        return ContextDetection(windows[low].toLong())
    }

    internal fun probeBody(model: String, output: Int = CEILING, padding: Int = 0): String =
        mapper.createObjectNode().apply {
            put("model", model)
            putArray("messages").addObject().put("role", "user")
                .put("content", " x".repeat(padding) + "Reply only OK.")
            put("max_tokens", output)
            put("stream", output > 1)
            if (output > 1) putArray("stop").add("OK").add("\n")
        }.toString()

    private val contextLimit = Regex(
        """\b(?:max(?:imum)?[ _]context[ _](?:length|window|size)|max_model_len|context window)\s*(?:is|of|:|=)\s*([1-9][0-9]{0,9})(?![0-9.,][0-9]|\w)""",
        RegexOption.IGNORE_CASE
    )

    internal fun probeLimit(bytes: ByteArray): Long? = (parseProbe(400, bytes) as? Probe.Reported)?.limit

    internal fun parseProbe(status: Int, bytes: ByteArray): Probe {
        if (bytes.size !in 1..16_384) return Probe.Unknown
        val root = runCatching { mapper.readTree(bytes) }.getOrNull() ?: return Probe.Unknown
        if (status == 200 && !root.hasNonNull("error")) {
            if (!root.path("choices").isArray || !root.path("choices").path(0).isObject) return Probe.Unknown
            return Probe.Accepted(validContextWindow(root.path("usage")["prompt_tokens"]))
        }
        val error = root["error"] ?: root
        val message = error["message"]?.textValue() ?: error.textValue() ?: error["detail"]?.textValue().orEmpty()
        val nested = if (message.trimStart().startsWith("{")) {
            runCatching { mapper.readTree(message) }.getOrNull()?.get("error")
        } else null
        val errors = listOfNotNull(error, error["error"], nested)
        val messages = listOf(message) + errors.drop(1).mapNotNull { it["message"]?.textValue() }
        val limits = errors.flatMap { obj ->
            listOfNotNull(validContextWindow(obj["max_model_len"]), validContextWindow(obj["max_context_length"]),
                validContextWindow(obj["context_window"]),
                validContextWindow(obj["n_ctx"])?.takeIf { obj.has("n_prompt_tokens") })
        } + messages.flatMap { text -> contextLimit.findAll(text).map { it.groupValues[1].toLong() } }
        if (limits.isNotEmpty()) {
            return limits.distinct().singleOrNull()?.takeIf { it in 2L..Int.MAX_VALUE.toLong() }
                ?.let { Probe.Reported(it) } ?: Probe.Unknown
        }
        if (errors.any { it["code"]?.textValue() == "context_length_exceeded" } ||
            messages.any { it.contains("context", true) &&
                (it.contains("exceed", true) || it.contains("too long", true)) }) return Probe.ContextExceeded
        if (messages.any { it.contains("max_tokens", true) && !it.contains("unsupported", true) }) return Probe.OutputRestricted
        return Probe.Unknown
    }

    internal fun parseModels(bytes: ByteArray, approved: Set<String>): List<CatalogModel> {
        require(bytes.size in 1..RESPONSE_LIMIT) { "Invalid model catalog response size" }
        val models = mapper.readTree(bytes)?.get("data")
        require(models != null && models.isArray) { "Invalid model catalog response" }
        return models.mapNotNull { model ->
            val id = model.get("id")?.takeIf { it.isTextual }?.textValue()?.takeIf {
                it in approved && it.isNotBlank() && it.none(Char::isISOControl)
            } ?: return@mapNotNull null
            CatalogModel(id, model.servedContextWindow())
        }.groupBy(CatalogModel::id).toSortedMap().map { (id, rows) ->
            CatalogModel(id, rows.map(CatalogModel::contextWindow).distinct().singleOrNull())
        }
    }

    private fun JsonNode.servedContextWindow(): Long? {
        val served = listOfNotNull(validContextWindow(get("max_model_len")), validContextWindow(get("max_context_length")))
        if (served.isNotEmpty()) return served.distinct().singleOrNull()?.takeIf { it > 1 }
        if (get("owned_by")?.textValue() != "llamacpp") return null

        val args = path("status").path("args")
        if (!args.isArray) return null
        val flags = args.map { it.textValue() }
        if (flags.singleArgument("--parallel", "-np") != 1L) return null
        val configured = flags.singleArgument("--ctx-size", "-c") ?: return null
        val metadata = path("meta")
        val activeLimit = validContextWindow(metadata.get("n_ctx"))
        val trainingLimit = validContextWindow(metadata.get("n_ctx_train"))
            ?: validContextWindow(get("context_length"))
        val slotLimit = flags.singleArgument("--kv-unified-per-slot")
        if ("--kv-unified-per-slot" in flags && slotLimit == null) return null
        return minOf(configured, activeLimit ?: configured, trainingLimit ?: configured, slotLimit ?: configured)
    }

    private fun validContextWindow(node: JsonNode?): Long? = node
        ?.takeIf { it.isIntegralNumber && it.canConvertToInt() }
        ?.longValue()?.takeIf { it > 0 }

    private fun List<String?>.singleArgument(vararg names: String): Long? = indices
        .filter { this[it] in names }
        .singleOrNull()?.let { getOrNull(it + 1) }
        ?.toIntOrNull()?.takeIf { it > 0 }?.toLong()
}
