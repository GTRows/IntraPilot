package ee.carlrobert.codegpt.agent.clients

import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import io.ktor.client.request.prepareGet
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
        val catalog = connection.modelsUri ?: throw ModelCatalogNotApproved()
        val client = HttpClientProvider.createCatalogHttpClient(connection, version)
        try {
            withTimeout(REQUEST_TIMEOUT_MILLIS) {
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
