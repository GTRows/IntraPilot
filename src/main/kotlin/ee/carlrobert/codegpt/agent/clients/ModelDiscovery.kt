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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.io.readByteArray

internal class ModelCatalogNotApproved : IllegalStateException()

internal class ModelCatalogHttpError(val status: Int) : IllegalStateException()

internal data class CatalogModel(val id: String, val contextWindow: Long?)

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

    suspend fun detectContext(serviceId: String, endpoint: String, model: String): Long? = withContext(Dispatchers.IO) {
        val version = HttpClientProvider.configurationVersion()
        val connection = ConnectionPolicy.approve(serviceId, endpoint)
        require(model in connection.models)
        withTimeout(REQUEST_TIMEOUT_MILLIS) {
            val limit = resolveContext(model, connection.modelsUri != null, {
                fetchModels(connection, version)
            }) {
                ConnectionPolicy.verify(connection)
                val client = HttpClientProvider.createHttpClient(serviceId, endpoint, version)
                try {
                    client.preparePost(endpoint) {
                        setBody(TextContent(probeBody(model), ContentType.Application.Json))
                    }.execute { response ->
                        val status = response.status.value
                        if (status in 200..299) {
                            // A successful stream does not establish the limit. Stop before consuming model output.
                            response.bodyAsChannel().cancel(null)
                            null
                        } else {
                            if (status !in listOf(400, 413, 422)) throw ModelCatalogHttpError(status)
                            val bytes = response.bodyAsChannel().readRemaining(16_385L).readByteArray()
                            probeLimit(bytes)
                        }
                    }
                } finally {
                    HttpClientProvider.closeFamily(client)
                }
            }
            ConnectionPolicy.verify(connection)
            check(version == HttpClientProvider.configurationVersion())
            limit
        }
    }

    internal suspend fun resolveContext(
        model: String, hasCatalog: Boolean,
        catalog: suspend () -> List<CatalogModel>, probe: suspend () -> Long?
    ): Long? {
        if (hasCatalog) {
            try {
                catalog().singleOrNull { it.id == model }?.contextWindow?.let { return it }
            } catch (failure: ModelCatalogHttpError) {
                if (failure.status != 404 && failure.status != 405) throw failure
            }
        }
        currentCoroutineContext().ensureActive()
        return probe()
    }

    internal fun probeBody(model: String): String = mapper.createObjectNode().apply {
        put("model", model)
        putArray("messages").addObject().put("role", "user").put("content", "Reply only OK.")
        // Ask for validation of the per-request ceiling without filling the input window.
        put("max_tokens", 262_145)
        put("stream", true)
        putArray("stop").add("OK").add("\n")
    }.toString()

    private val contextLimit = Regex(
        """\b(?:max(?:imum)? context (?:length|window|size)|max_model_len)\s*(?:is|of|:|=)\s*([1-9][0-9]{0,9})(?![0-9.,][0-9]|\w)""",
        RegexOption.IGNORE_CASE
    )

    internal fun probeLimit(bytes: ByteArray): Long? {
        if (bytes.size !in 1..16_384) return null
        val root = runCatching { mapper.readTree(bytes) }.getOrNull() ?: return null
        val error = root["error"] ?: root
        val message = error["message"]?.textValue().orEmpty()
        val limits = listOfNotNull(validContextWindow(error["max_model_len"]),
            validContextWindow(error["max_context_length"])) +
            contextLimit.findAll(message).map { it.groupValues[1].toLong() }
        return limits.distinct().singleOrNull()?.takeIf { it in 2L..Int.MAX_VALUE.toLong() }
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
        validContextWindow(get("max_model_len"))?.let { return it }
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
