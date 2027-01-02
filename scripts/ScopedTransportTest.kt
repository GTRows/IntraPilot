package ee.carlrobert.codegpt.integrations

import com.intellij.openapi.application.PathManager
import com.intellij.openapi.components.service
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import ee.carlrobert.codegpt.agent.clients.ConnectionPolicy
import ee.carlrobert.codegpt.agent.clients.HttpClientProvider
import ee.carlrobert.codegpt.completions.connectionProbeBody
import ee.carlrobert.codegpt.completions.validConnectionResponse
import ee.carlrobert.codegpt.credentials.CredentialsStore
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.content.TextContent
import kotlinx.coroutines.runBlocking
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyStore
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext

class ScopedTransportTest : BasePlatformTestCase() {
    fun testIsolatedEndpoints() {
        check(PathManager.getConfigPath() == "/tmp/lab/config")
        check(Files.exists(Path.of("/.dockerenv")))
        PlatformTestUtil.waitForFuture(CompletableFuture.runAsync { runBlocking { exercise() } })
    }

    private suspend fun exercise() {
        val address = System.getenv("LAB_ADDRESS") ?: error("Isolated fixture required")
        ConnectionPolicy.parseAddress(address)
        val password = System.getenv("LAB_TLS").toCharArray()
        val keys = KeyStore.getInstance("PKCS12")
        Files.newInputStream(Path.of("/tmp/lab/test.p12")).use { keys.load(it, password) }
        val manager = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        manager.init(keys, password)
        val context = SSLContext.getInstance("TLS").apply { init(manager.keyManagers, null, null) }
        val server = HttpsServer.create(InetSocketAddress(address, 0), 8)
        server.httpsConfigurator = HttpsConfigurator(context)
        val port = server.address.port
        val base = "https://review.invalid:$port"
        val model = "https://model.invalid:$port/v1/chat/completions"
        val token = UUID.randomUUID().toString()
        val calls = CopyOnWriteArrayList<String>()
        val errors = CopyOnWriteArrayList<String>()
        val endpoint = "/rest/api/1.0/projects/TEST/repos/sample/pull-requests/7"
        val provider = IntegrationProvider.BITBUCKET
        val key = provider.credentialKey
        val entry = service<IntegrationSettings>().state.bitbucket
        val settings = IntegrationConnection(true, base, "TEST/sample")
        val config = Files.createDirectories(Path.of(PathManager.getConfigPath(), "intrapilot"))
        val policy = config.resolve("approved-integrations.json")
        val models = config.resolve("approved-connections.json")
        val link = "$base/projects/TEST/repos/sample/pull-requests/7/overview"
        fun grant() {
            val binding = requireNotNull(CredentialsStore.bindingId(key))
            Files.writeString(policy, """{"version":1,"integrations":[{"provider":"BITBUCKET","baseUrl":"$base","scope":"TEST/sample","addresses":["$address"],"credentialVersion":"$binding"}]}""")
        }
        var reply = 200
        server.createContext("/") { request ->
            request.use {
                val path = it.requestURI.rawPath
                val auth = it.requestHeaders.getFirst("Authorization")
                val host = it.requestHeaders.getFirst("Host")
                val body = it.requestBody.readNBytes(4096).decodeToString()
                calls.add(path)
                val result = when (path) {
                    endpoint, "$endpoint.diff" -> {
                        if (auth != "Bearer $token" || host != "review.invalid:$port" || it.requestMethod != "GET" || body.isNotEmpty())
                            errors.add("Review request mismatch")
                        if (reply == 302) it.responseHeaders.add("Location", "$model/forbidden")
                        if (path == endpoint) """{"id":7,"title":"Test change","description":"$token","state":"OPEN"}"""
                        else "diff --git a/file b/file\n+sample"
                    }
                    "/v1/chat/completions" -> {
                        if (auth != null || host != "model.invalid:$port" || token in body ||
                            "synthetic-model" !in body || it.requestMethod != "POST") errors.add("Unexpected model input")
                        """{"choices":[{"message":{"role":"assistant","content":"READY"}}]}"""
                    }
                    else -> { errors.add("Unexpected route"); "{}" }
                }.toByteArray()
                it.responseHeaders.add("Content-Type", if (path.endsWith(".diff")) "text/plain" else "application/json")
                it.sendResponseHeaders(reply, result.size.toLong())
                it.responseBody.write(result)
            }
        }
        server.start()
        try {
            check(!entry.snapshot().enabled && !Files.exists(policy) && !Files.exists(models))
            entry.set(settings)
            CredentialsStore.setCredential(key, token)
            grant()
            suspend fun preview() = IntegrationReader.preview(provider, link, false)
            val result = preview()
            check("Test change" in result && token !in result && calls == listOf(endpoint, "$endpoint.diff"))
            for (status in listOf(302, 401, 403)) {
                reply = status
                val before = calls.size
                check(runCatching { preview() }.isFailure)
                check(calls.size == before + 1 && calls.last() == endpoint)
            }
            reply = 200
            val before = calls.size
            entry.set(settings.copy(baseUrl = "https://other.invalid:$port"))
            check(runCatching { preview() }.isFailure)
            entry.set(settings)
            CredentialsStore.setCredential(key, UUID.randomUUID().toString())
            check(runCatching { preview() }.isFailure)
            CredentialsStore.setCredential(key, null)
            check(runCatching { preview() }.isFailure && calls.size == before)
            Files.writeString(models, """{"version":1,"connections":[{"serviceId":"fixture","url":"$model","models":["synthetic-model"],"addresses":["$address"],"credentialVersion":null}]}""")
            val version = HttpClientProvider.configurationVersion()
            val test = ConnectionPolicy.approveFromConnectionTest("fixture", model, "synthetic-model", version)
            val client = HttpClientProvider.createTestHttpClient(test, version)
            try {
                suspend fun probe(name: String) = client.post(model) {
                    setBody(TextContent(connectionProbeBody(name), ContentType.Application.Json))
                }
                check(validConnectionResponse(probe("synthetic-model").bodyAsText().toByteArray()))
                check(runCatching { probe("unknown") }.isFailure)
                check(calls.size == before + 1 && calls.last() == "/v1/chat/completions")
                test.complete()
            } finally {
                HttpClientProvider.closeFamily(client)
            }
            check(errors.isEmpty()) { errors.joinToString() }
            println("PASS HTTPS synthetic review metadata, diff, redaction, redirect, 401, 403, rotation, removal, service change, model probe, denied model and credential separation")
        } finally {
            server.stop(0)
            CredentialsStore.setCredential(key, null)
        }
    }
}
