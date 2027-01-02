// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.agent.clients

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.util.net.ssl.CertificateManager
import ee.carlrobert.codegpt.credentials.CredentialsStore
import ee.carlrobert.codegpt.settings.advanced.AdvancedSettings
import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.engine.apache5.Apache5
import io.ktor.client.engine.apache5.Apache5EngineConfig
import io.ktor.client.plugins.HttpClientPlugin
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.sse.SSEClientContent
import io.ktor.client.request.HttpSendPipeline
import io.ktor.client.utils.EmptyContent
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.content.OutgoingContent
import io.ktor.http.content.TextContent
import io.ktor.util.AttributeKey
import io.ktor.util.pipeline.PipelinePhase
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.apache.hc.client5.http.DnsResolver
import org.apache.hc.client5.http.impl.DefaultSchemePortResolver
import org.apache.hc.client5.http.impl.nio.PoolingAsyncClientConnectionManagerBuilder
import org.apache.hc.client5.http.impl.routing.DefaultRoutePlanner
import org.apache.hc.client5.http.ssl.ClientTlsStrategyBuilder
import org.apache.hc.client5.http.ssl.HostnameVerificationPolicy
import java.net.InetAddress
import java.security.KeyStore
import java.security.cert.CertPathValidator
import java.security.cert.CertificateFactory
import java.security.cert.PKIXParameters
import java.security.cert.TrustAnchor
import java.security.cert.X509Certificate
import java.util.Timer
import java.util.concurrent.atomic.AtomicLong
import java.util.TimerTask
import java.util.concurrent.CopyOnWriteArraySet
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

object HttpClientProvider {
    private val configurationEpoch = AtomicLong()
    internal fun configurationVersion(): Long = configurationEpoch.get()
    private val families = CopyOnWriteArraySet<ConnectionLease>()
    private val leaseKey = AttributeKey<ConnectionLease>("IntraPilotConnectionLease")

    internal fun modelTimeouts(connect: Int, read: Int, streaming: Boolean): ai.koog.prompt.executor.clients.ConnectionTimeoutConfig {
        val idle = read.coerceIn(1, 600) * 1000L
        return ai.koog.prompt.executor.clients.ConnectionTimeoutConfig(
            connectTimeoutMillis = connect.coerceIn(1, 60) * 1000L,
            socketTimeoutMillis = idle,
            requestTimeoutMillis = if (streaming) idle * 3 else idle
        )
    }

    internal fun modelTimeouts(streaming: Boolean) = AdvancedSettings.getCurrentState().let {
        modelTimeouts(it.connectTimeout, it.readTimeout, streaming)
    }

    fun createHttpClient(serviceId: String, url: String, configurationVersion: Long = configurationVersion(),
                         streaming: Boolean = false): HttpClient {
        val connection = ConnectionPolicy.approve(serviceId, url)
        return createApprovedHttpClient(connection, configurationVersion, catalogOnly = false, streaming = streaming)
    }

    internal fun createCatalogHttpClient(connection: ApprovedConnection, configurationVersion: Long): HttpClient {
        requireNotNull(connection.modelsUri)
        return createApprovedHttpClient(connection, configurationVersion, catalogOnly = true)
    }

    internal fun createContextHttpClient(connection: ApprovedConnection, version: Long, verify: () -> Unit): HttpClient =
        createApprovedHttpClient(connection, version, catalogOnly = false) {
            ConnectionPolicy.verify(connection)
            verify()
        }

    internal fun createTestHttpClient(test: ModelConnectionTest, version: Long): HttpClient =
        createApprovedHttpClient(test.connection, version, catalogOnly = false, verifyPolicy = test.verify)

    private fun createApprovedHttpClient(
        connection: ApprovedConnection,
        configurationVersion: Long,
        catalogOnly: Boolean,
        streaming: Boolean = false,
        verifyPolicy: () -> Unit = { ConnectionPolicy.verify(connection) }
    ): HttpClient {
        service<InternalModelConnectionLifetime>()
        check(configurationVersion == configurationEpoch.get()) { "Model configuration changed" }
        val lease = ConnectionLease(connection, configurationVersion, catalogOnly, verifyPolicy)
        return try {
            lease.verify()
            createPinnedClient(connection.uri.host, connection::resolve, lease::verify, modelTlsContext(), streaming) {
                install(ConnectionGuard) { this.lease = lease }
            }
        } catch (failure: Throwable) {
            lease.close()
            throw failure
        }
    }

    internal fun cancelledDuringSessionShutdown(error: Exception): Boolean {
        if (error !is java.nio.channels.CancelledKeyException) return false
        val frames = error.stackTrace
        val reactor = "org.apache.hc.core5.reactor."
        val shutdown = frames.indexOfFirst {
            it.className == reactor + "SingleCoreIOReactor" && it.methodName == "initiateSessionShutdown"
        }
        if (shutdown < 1) return false
        val path = frames.take(shutdown)
        fun StackTraceElement.matches(type: String, method: String) =
            className == reactor + type && methodName == method
        val session = path.indexOfFirst { it.matches("IOSessionImpl", "setEvent") }
        if (session >= 0) return path.drop(session + 1).any { it.matches("IOSessionImpl", "enqueue") }
        val ssl = "ssl.SSLIOSession"
        return path.windowed(5).any { chain ->
            chain[0].matches("IOSessionImpl", "getEventMask") &&
                chain[1].matches(ssl, "updateEventMask") && chain[2].matches(ssl, "setEvent") &&
                chain[3].matches(ssl, "enqueue") && chain[4].matches("InternalDataChannel", "enqueue")
        }
    }

    internal fun createPinnedClient(
        approvedHost: String,
        resolvePinned: (String) -> Array<InetAddress>,
        verify: () -> Unit,
        tlsContext: SSLContext = localTlsContext(),
        streaming: Boolean = false,
        configure: HttpClientConfig<Apache5EngineConfig>.() -> Unit = {}
    ): HttpClient {
        val settings = modelTimeouts(streaming)
        return HttpClient(Apache5) {
            followRedirects = false
            engine {
                followRedirects = false
                customizeRequest {
                    setAuthenticationEnabled(false)
                    setRedirectsEnabled(false)
                }
                customizeClient {
                    // The reactor has already caught this exception. Keep request failures visible.
                    setIoReactorExceptionCallback { error ->
                        val log = com.intellij.openapi.diagnostic.Logger.getInstance(HttpClientProvider::class.java)
                        if (cancelledDuringSessionShutdown(error)) {
                            log.debug("HTTP session already cancelled during reactor shutdown")
                        } else {
                            val diagnostic = IllegalStateException("HTTP reactor failed: " + error.javaClass.simpleName)
                            diagnostic.stackTrace = error.stackTrace
                            log.error(diagnostic)
                        }
                    }
                    disableAutomaticRetries()
                    disableRedirectHandling()
                    disableCookieManagement()
                    disableAuthCaching()
                    setRoutePlanner(DefaultRoutePlanner(DefaultSchemePortResolver.INSTANCE))
                    setConnectionManager(PoolingAsyncClientConnectionManagerBuilder.create()
                        .setDnsResolver(object : DnsResolver {
                            override fun resolve(host: String): Array<InetAddress> {
                                verify()
                                return resolvePinned(host)
                            }
                            override fun resolveCanonicalHostname(host: String): String {
                                verify()
                                require(host == approvedHost)
                                return host
                            }
                        })
                        .setTlsStrategy(ClientTlsStrategyBuilder.create()
                            .setSslContext(tlsContext)
                            .setHostVerificationPolicy(HostnameVerificationPolicy.BOTH)
                            .buildAsync())
                        .build())
                }
            }
            install(HttpTimeout) {
                connectTimeoutMillis = settings.connectTimeoutMillis
                requestTimeoutMillis = settings.requestTimeoutMillis
                socketTimeoutMillis = settings.socketTimeoutMillis
            }
            configure()
        }
    }

    fun invalidate() {
        configurationEpoch.incrementAndGet()
        families.toList().forEach(ConnectionLease::close)
    }

    internal fun closeFamily(client: HttpClient) {
        client.attributes[leaseKey].close()
    }

    private class ConnectionLease(
        val connection: ApprovedConnection,
        private val epoch: Long,
        val catalogOnly: Boolean,
        val verifyPolicy: () -> Unit
    ) {
        private val clients = CopyOnWriteArraySet<HttpClient>()
        @Volatile private var revoked = false
        private val timer = Timer("IntraPilot model approval", true)

        init {
            families.add(this)
            timer.schedule(object : TimerTask() {
                override fun run() {
                    if (runCatching { verify() }.isFailure) close()
                }
            }, 500, 500)
        }

        fun register(client: HttpClient) {
            check(!revoked && epoch == configurationEpoch.get()) { "Model connection was revoked" }
            client.attributes.put(leaseKey, this)
            clients.add(client)
            client.coroutineContext.job.invokeOnCompletion { clients.remove(client) }
            if (revoked) close()
        }

        fun verify() {
            check(!revoked && epoch == configurationEpoch.get()) { "Model connection was revoked" }
            verifyPolicy()
            connection.credentialVersion?.let {
                CredentialsStore.requireCredentialVersion(connection.serviceId, it)
            }
        }

        fun close() {
            revoked = true
            timer.cancel()
            families.remove(this)
            clients.toList().forEach {
                it.coroutineContext.cancel()
                it.close()
            }
        }
    }

    private class GuardConfig { lateinit var lease: ConnectionLease }

    private object ConnectionGuard : HttpClientPlugin<GuardConfig, ConnectionLease> {
        override val key = AttributeKey<ConnectionLease>("IntraPilotConnectionGuard")
        override fun prepare(block: GuardConfig.() -> Unit): ConnectionLease = GuardConfig().apply(block).lease
        override fun install(plugin: ConnectionLease, scope: HttpClient) {
            plugin.register(scope)
            val phase = PipelinePhase("IntraPilot approved model send")
            scope.sendPipeline.insertPhaseBefore(HttpSendPipeline.Engine, phase)
            scope.sendPipeline.intercept(phase) {
                context.executionContext.ensureActive()
                scope.coroutineContext.ensureActive()
                plugin.verify()
                val approval = plugin.connection
                val content = subject as? OutgoingContent
                    ?: error("Only bounded JSON model requests are permitted")
                val method = context.method.value
                val url = context.url.buildString()
                val frozen = if (plugin.catalogOnly) {
                    freezeApprovedCatalogContent(approval, method, url, content)
                } else {
                    freezeApprovedContent(approval, method, url, content)
                }
                context.headers.clear()
                context.headers.append(HttpHeaders.Accept,
                    if (plugin.catalogOnly) "application/json" else "application/json, text/event-stream")
                approval.credentialVersion?.let { version ->
                    context.headers.append(HttpHeaders.Authorization,
                        modelAuthorization(CredentialsStore.getApprovedCredential(approval.serviceId, version)))
                }
                plugin.verify()
                context.executionContext.ensureActive()
                scope.coroutineContext.ensureActive()
                proceedWith(frozen)
            }
        }
    }

    internal fun modelTlsContext(
        headless: Boolean = ApplicationManager.getApplication().isHeadlessEnvironment
    ): SSLContext {
        val certificates = CertificateManager.getInstance()
        // The IDE can auto-accept unknown certificates in headless mode regardless of user settings.
        if (headless) return localTlsContext(certificates.trustManager.acceptedIssuers.toList())
        return certificates.sslContext
    }

    private fun localTlsContext(ideIssuers: List<X509Certificate> = emptyList()): SSLContext {
        val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        factory.init(null as KeyStore?)
        val anchors = factory.trustManagers.filterIsInstance<X509TrustManager>()
            .flatMap { it.acceptedIssuers.toList() }.plus(ideIssuers).map { TrustAnchor(it, null) }.toSet()
        require(anchors.isNotEmpty())
        val trust = object : X509TrustManager {
            override fun getAcceptedIssuers(): Array<X509Certificate> = anchors.map { it.trustedCert }.toTypedArray()
            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) =
                throw UnsupportedOperationException("Client certificates are not supported")
            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
                require(chain.isNotEmpty())
                val leaf = chain.first()
                leaf.checkValidity()
                leaf.extendedKeyUsage?.let {
                    require("1.3.6.1.5.5.7.3.1" in it || "2.5.29.37.0" in it)
                }
                leaf.keyUsage?.let { require(it[0] || it.size > 2 && it[2]) }
                if (leaf in ideIssuers) return
                val supplied = if (anchors.any { it.trustedCert == chain.last() }) chain.dropLast(1) else chain.toList()
                require(supplied.isNotEmpty())
                val path = CertificateFactory.getInstance("X.509").generateCertPath(supplied)
                CertPathValidator.getInstance("PKIX").validate(path, PKIXParameters(anchors).apply {
                    isRevocationEnabled = false
                })
            }
        }
        return SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }
    }
}

internal fun modelAuthorization(value: String): String {
    val key = value.trim()
    val token = if (key.startsWith("Bearer ", ignoreCase = true)) key.substring(7).trim() else key
    require(token.isNotBlank() && token.none { it.isWhitespace() || it.isISOControl() })
    return "Bearer $token"
}

@OptIn(io.ktor.utils.io.InternalAPI::class)
internal fun freezeApprovedContent(
    approval: ApprovedConnection,
    method: String,
    url: String,
    content: OutgoingContent
): OutgoingContent {
    val streaming = content as? SSEClientContent
    if (streaming != null) require(streaming.maxReconnectionAttempts == 0) { "Model stream reconnection is not permitted" }
    val bytes = ((streaming?.delegate() ?: content) as? OutgoingContent.ByteArrayContent)
        ?.bytes()?.copyOf() ?: error("Only bounded JSON model requests are permitted")
    val frozen = TextContent(approval.validateRequest(method, url, bytes), ContentType.Application.Json)
    return streaming?.copy(frozen) ?: frozen
}

internal fun freezeApprovedCatalogContent(
    approval: ApprovedConnection,
    method: String,
    url: String,
    content: OutgoingContent
): OutgoingContent {
    approval.validateCatalogRequest(method, url)
    require(content is OutgoingContent.NoContent) { "Model catalog requests cannot have a body" }
    return EmptyContent
}

@Service
class InternalModelConnectionLifetime : Disposable {
    override fun dispose() = HttpClientProvider.invalidate()
}
