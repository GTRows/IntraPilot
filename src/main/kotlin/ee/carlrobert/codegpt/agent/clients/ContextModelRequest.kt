package ee.carlrobert.codegpt.agent.clients

import ee.carlrobert.codegpt.agent.context.ContextInference
import ee.carlrobert.codegpt.agent.context.ContextPurpose
import ee.carlrobert.codegpt.agent.context.contextJson
import ee.carlrobert.codegpt.agent.context.exact
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.utils.io.readRemaining
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.readByteArray
import java.util.concurrent.atomic.AtomicBoolean

internal class ContextRoute private constructor(
    val serviceId: String, val url: String, val model: String, val dimensions: Int
) {
    companion object {
        fun parse(bytes: ByteArray, purpose: ContextPurpose): ContextRoute {
            val root = contextJson(bytes, 4096)
            require(root.isObject && root["version"]?.isInt == true && root["version"].intValue() == 1)
            val roles = ContextPurpose.values().filter { root.has(it.field) }
            require(purpose in roles && root.size() == roles.size + 1)
            return roles.associateWith { role ->
                val entry = root[role.field]
                val dimensions = if (role == ContextPurpose.EMBEDDINGS) {
                    require(entry.exact("serviceId", "url", "model", "dimensions"))
                    val size = entry["dimensions"]
                    require(size.isInt && size.intValue() in 2..4096)
                    size.intValue()
                } else {
                    require(entry.exact("serviceId", "url", "model"))
                    0
                }
                fun field(name: String) = requireNotNull(entry[name].textValue())
                val service = field("serviceId")
                val model = field("model")
                val url = field("url")
                require(service.matches(Regex("[a-zA-Z0-9_.-]{1,128}")))
                require(model.matches(Regex("[a-zA-Z0-9_./:-]{1,192}")))
                require(url.length <= 512 && ConnectionPolicy.parseUri(url).rawPath.endsWith(role.suffix))
                ContextRoute(service, url, model, dimensions)
            }.getValue(purpose)
        }
    }

    fun authorize(managed: ByteArray): ApprovedConnection =
        ConnectionPolicy.parse(managed, serviceId, url).also { require(model in it.models && it.uri.toString() == url) }
}

internal class ContextModelRequest<T> private constructor(
    private val input: ContextInference<T>,
    private val policy: ByteArray,
    val route: ContextRoute,
    private val connection: ApprovedConnection,
    private val version: Long
) {
    companion object {
        private fun roles() = ConnectionPolicy.readApprovalFile("approved-context-models.json")
        private fun managed() = ConnectionPolicy.readApprovalFile("approved-connections.json")

        fun <T> prepare(input: ContextInference<T>): ContextModelRequest<T> {
            val version = HttpClientProvider.configurationVersion()
            val bytes = roles()
            val route = ContextRoute.parse(bytes, input.purpose)
            return ContextModelRequest(input, bytes, route, route.authorize(managed()), version)
        }
    }

    val approvalStamp = ee.carlrobert.codegpt.agent.context.ReviewMemory.key(listOf(
        policy.decodeToString(), connection.policyDigest, route.serviceId, route.url, route.model))
    val purpose = input.purpose
    val body = input.body(route.model)
    private val sent = AtomicBoolean()

    suspend fun send(current: () -> Boolean): T? {
        check(sent.compareAndSet(false, true))
        return withTimeoutOrNull(15000L) {
            val context = currentCoroutineContext()
            fun verify() {
                context.ensureActive()
                check(HttpClientProvider.configurationVersion() == version && policy.contentEquals(roles()))
                check(route.authorize(managed()).policyDigest == connection.policyDigest && current())
            }
            verify()
            val client = HttpClientProvider.createContextHttpClient(connection, version, ::verify)
            try {
                client.preparePost(route.url) {
                    setBody(TextContent(this@ContextModelRequest.body, ContentType.Application.Json))
                }.execute { response ->
                    require(response.status == HttpStatusCode.OK)
                    val limit = input.purpose.responseLimit
                    val bytes = response.bodyAsChannel().readRemaining(limit + 1L).readByteArray()
                    verify()
                    input.result(bytes, route.model, route.dimensions).also { verify() }
                }
            } finally {
                HttpClientProvider.closeFamily(client)
            }
        }
    }
}
