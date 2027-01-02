package ee.carlrobert.codegpt.agent.clients

import ee.carlrobert.codegpt.completions.connectionFailureCode
import ee.carlrobert.codegpt.completions.connectionProbeBody
import ee.carlrobert.codegpt.completions.validConnectionResponse
import io.ktor.client.plugins.sse.SSEClientContent
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.utils.EmptyContent
import io.ktor.http.ContentType
import io.ktor.http.content.OutgoingContent
import io.ktor.http.content.TextContent
import ai.koog.http.client.KoogHttpClientException
import ee.carlrobert.codegpt.agent.clients.ModelDiscovery.Probe
import org.junit.Assert.*
import org.junit.Test
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.time.Duration

class ConnectionPolicyTest {
    @Test fun cancelledKeyIsExpectedOnlyWhenEnqueuingShutdown() {
        val event = StackTraceElement("org.apache.hc.core5.reactor.IOSessionImpl", "setEvent", "IOSessionImpl.java", 168)
        val shutdown = StackTraceElement("org.apache.hc.core5.reactor.SingleCoreIOReactor",
            "initiateSessionShutdown", "SingleCoreIOReactor.java", 155)
        val enqueue = StackTraceElement("org.apache.hc.core5.reactor.IOSessionImpl", "enqueue", "IOSessionImpl.java", 110)
        val error = java.nio.channels.CancelledKeyException()
        error.stackTrace = arrayOf(event, enqueue, shutdown)
        assertTrue(HttpClientProvider.cancelledDuringSessionShutdown(error))
        assertFalse(HttpClientProvider.cancelledDuringSessionShutdown(
            java.io.IOException().apply { stackTrace = error.stackTrace }))
        for (other in listOf(arrayOf(event, enqueue), arrayOf(shutdown), arrayOf(shutdown, event))) {
            error.stackTrace = other
            assertFalse(HttpClientProvider.cancelledDuringSessionShutdown(error))
        }
        assertFalse(HttpClientProvider.cancelledDuringSessionShutdown(java.util.concurrent.CancellationException()))
        fun frame(type: String, name: String) = StackTraceElement("org.apache.hc.core5.reactor.$type", name, null, 1)
        val ssl = arrayOf(StackTraceElement("sun.nio.ch.SelectionKeyImpl", "interestOps", null, 1),
            frame("IOSessionImpl", "getEventMask"), frame("ssl.SSLIOSession", "updateEventMask"),
            frame("ssl.SSLIOSession", "setEvent"), frame("ssl.SSLIOSession", "enqueue"),
            frame("InternalDataChannel", "enqueue"), shutdown)
        error.stackTrace = ssl
        assertTrue(HttpClientProvider.cancelledDuringSessionShutdown(error))
        for (n in 1..6) {
            error.stackTrace = ssl.filterIndexed { i, _ -> i != n }.toTypedArray()
            assertFalse(HttpClientProvider.cancelledDuringSessionShutdown(error))
        }
        error.stackTrace = arrayOf(event, shutdown, enqueue)
        assertFalse(HttpClientProvider.cancelledDuringSessionShutdown(error))
    }

    private val url = "https://model.internal.example/v1/chat/completions"
    private fun policy(address: String = "10.20.30.40", extra: String = "") = """
        {"version":1,"connections":[{"serviceId":"synthetic-service","url":"$url",
        "models":["synthetic-model"],"addresses":["$address"],"credentialVersion":null$extra}]}
    """.trimIndent().toByteArray()

    @Test fun minimalGatewayProbePreservesNamespacedModelAndRejectsErrorEnvelopes() {
        val body = connectionProbeBody("org/test-model")
        assertEquals("""{"model":"org/test-model","messages":[{"role":"user","content":"Reply with OK."}]}""", body)
        assertEquals("org/test-model", ConnectionPolicy.requestModel(body.toByteArray()))
        val reply = """{"choices":[{"message":{"role":"assistant","content":"OK"},"finish_reason":"stop","logprobs":null,"index":0}],"usage":{"total_tokens":5},"extra_fields":{"routing_info":{"provider":"synthetic"}}}"""
        assertTrue(validConnectionResponse(reply.toByteArray()))
        assertFalse(validConnectionResponse(reply.replace("OK", " ").toByteArray()))
        assertFalse(validConnectionResponse(reply.replace("assistant", "user").toByteArray()))
        assertFalse(validConnectionResponse(reply.replace(""""usage":""", """"error":""").toByteArray()))
        assertFalse(validConnectionResponse(ByteArray(1024 * 1024 + 1)))
    }

    @Test fun modelAuthorizationUsesExactlyOneBearerPrefix() {
        assertEquals("Bearer synthetic", modelAuthorization("synthetic"))
        assertEquals("Bearer synthetic", modelAuthorization(" Bearer synthetic "))
        assertThrows(IllegalArgumentException::class.java) { modelAuthorization("synthetic\r\nX-Test: x") }
    }

    @Test fun connectionErrorsAreClassifiedWithoutPrivateExceptionText() {
        val tls = javax.net.ssl.SSLHandshakeException("private")
        assertEquals("tls", connectionFailureCode(tls, "request"))
        tls.initCause(java.security.cert.CertificateException("private"))
        assertEquals("certificate", connectionFailureCode(IllegalStateException(tls), "request"))
        assertEquals("timeout", connectionFailureCode(java.net.SocketTimeoutException("private"), "request"))
        assertEquals("dns", connectionFailureCode(java.net.UnknownHostException("private"), "approval"))
        assertEquals("connect", connectionFailureCode(java.net.ConnectException("private"), "request"))
    }

    @Test fun missingApprovalFileIsReportedWithoutItsLocalPath() {
        val error = assertThrows(MissingConnectionApprovalFile::class.java) {
            ConnectionPolicy.readApprovalFile("absent-connection-approval-fixture.json")
        }
        assertEquals("No approval file", error.message)
    }

    @Test fun savedConnectionPinsOnlyTheExactInternalAddressAndModel() {
        val policy = ConnectionPolicy.localModelPolicy("synthetic-service", url, "synthetic-model", { "synthetic-credential" }) { host ->
            assertEquals("model.internal.example", host)
            listOf("10.20.30.40", "10.20.30.40")
        }
        val approved = ConnectionPolicy.parse(policy, "synthetic-service", url)
        assertEquals(setOf("synthetic-model"), approved.models)
        assertEquals("synthetic-credential", approved.credentialVersion)
        assertEquals(listOf("10.20.30.40"), approved.resolve("model.internal.example").map { it.hostAddress })
        assertFalse(approved.matches("https://model.internal.example/v1/other"))
        assertThrows(IllegalArgumentException::class.java) {
            approved.validateRequest("POST", url, """{"model":"different"}""".toByteArray())
        }
    }

    @Test fun directSetupRefusesPublicAddressesBeforeItCanUseTheModel() {
        assertThrows(IllegalArgumentException::class.java) {
            ConnectionPolicy.localModelPolicy("synthetic-service", url, "synthetic-model", { fail("Public destinations must not read credentials"); null }) {
                listOf("10.20.30.40", "203.0.113.10")
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            ConnectionPolicy.localModelPolicy("synthetic-service", "http://model.internal.example/v1/chat/completions",
                "synthetic-model", { null }) { fail("Invalid URLs must not be resolved"); emptyList() }
        }
    }

    @Test fun rejectedRequestsExposeOnlyFixedGuidance() {
        val cases = mapOf(
            """{"error":{"code":"context_length_exceeded","param":"messages"}}""" to RequestRejection.CONTEXT,
            """{"message":"This model's maximum context length is 1234: private-value"}""" to RequestRejection.CONTEXT,
            """{"error":{"param":"tools[0].function","message":"private-value"}}""" to RequestRejection.TOOLS,
            """{"error":{"param":"stream_options.include_usage"}}""" to RequestRejection.STREAM,
            """{"error":{"param":"messages[1].content"}}""" to RequestRejection.HISTORY,
            """{"error":{"param":"max_tokens"}}""" to RequestRejection.OUTPUT,
            """{"error":{"code":"model_not_found"}}""" to RequestRejection.MODEL,
            """{"error":{"message":"private-value mentions tools"}}""" to RequestRejection.UNKNOWN,
            "private-value" to RequestRejection.UNKNOWN,
            """{"param":"model"}""" + " ".repeat(8192) to RequestRejection.UNKNOWN
        )
        for ((body, expected) in cases) {
            val original = KoogHttpClientException("private-value", 400, body, "private-value", null)
            val safe = safeModelFailure(IllegalStateException("private-value", original)) as KoogHttpClientException
            assertEquals(expected, RequestRejection.fromFailure(safe))
            assertEquals(expected, RequestRejection.fromFailure(safeModelFailure(safe)))
            assertFalse(safe.toString().contains("private-value"))
            assertNull(safe.cause)
            assertNull(safe.errorBody)
            assertEquals(400, safe.statusCode)
        }
    }

    @Test fun modelFailuresKeepStatusWithoutSourceBearingMessagesOrCauses() {
        val original = KoogHttpClientException(clientName = "synthetic-client", statusCode = 500,
            errorBody = "synthetic-private-response", message = "synthetic-private-prompt",
            cause = IllegalStateException("synthetic-private-cause"))
        val safe = safeModelFailure(original) as KoogHttpClientException
        assertEquals(500, safe.statusCode)
        assertNull(safe.errorBody)
        assertNull(safe.cause)
        assertFalse(safe.toString().contains("synthetic-private"))
        assertTrue(RetryingPromptExecutor.isRetryableFailure(safe))
        val cancelled = kotlinx.coroutines.CancellationException("synthetic-cancel")
        assertSame(cancelled, safeModelFailure(cancelled))
    }

    @OptIn(io.ktor.utils.io.InternalAPI::class)
    @Test fun streamingBodyIsFrozenValidatedAndKeepsItsSseWrapper() {
        val approval = ConnectionPolicy.parse(policy(), "synthetic-service", url)
        val bytes = """{"model":"synthetic-model","messages":[]}""".toByteArray()
        val streaming = SSEClientContent(Duration.ZERO, false, false, 0, EmptyCoroutineContext,
            HttpRequestBuilder(), object : OutgoingContent.ByteArrayContent() {
                override val contentType = ContentType.Application.Json
                override fun bytes() = bytes
            })
        val frozen = freezeApprovedContent(approval, "POST", url, streaming) as SSEClientContent
        bytes.fill(0)
        assertEquals(0, frozen.maxReconnectionAttempts)
        assertEquals("synthetic-model", ConnectionPolicy.requestModel((frozen.delegate() as OutgoingContent.ByteArrayContent).bytes()))
        assertEquals(ContentType.Application.Json, frozen.contentType)
    }

    @OptIn(io.ktor.utils.io.InternalAPI::class)
    @Test fun streamingCannotReconnectOrBypassTheApprovedModel() {
        val approval = ConnectionPolicy.parse(policy(), "synthetic-service", url)
        fun streaming(retries: Int, model: String) = SSEClientContent(Duration.ZERO, false, false, retries,
            EmptyCoroutineContext, HttpRequestBuilder(), TextContent("""{"model":"$model","messages":[]}""", ContentType.Application.Json))
        assertThrows(Exception::class.java) { freezeApprovedContent(approval, "POST", url, streaming(1, "synthetic-model")) }
        assertThrows(Exception::class.java) { freezeApprovedContent(approval, "POST", url, streaming(0, "unapproved-model")) }
        assertThrows(Exception::class.java) { freezeApprovedContent(approval, "POST", "https://outside.example/v1/chat/completions", streaming(0, "synthetic-model")) }
    }

    @Test fun approvedRequestUsesExactHostPathAndPinnedAddress() {
        val approval = ConnectionPolicy.parse(policy(), "synthetic-service", url)
        assertTrue(approval.matches(url))
        assertTrue(approval.matches(url.replace("example/", "example:443/")))
        assertFalse(approval.matches("$url/other"))
        assertFalse(approval.matches("$url?redirect=https://outside.example"))
        assertEquals("10.20.30.40", approval.resolve("model.internal.example").single().hostAddress)
        assertThrows(IllegalArgumentException::class.java) { approval.resolve("outside.example") }
        val literalBody = """{"model":"synthetic-model","messages":[{"role":"user","content":"${'$'}CUSTOM_SERVICE_API_KEY"}]}"""
        assertEquals(literalBody, approval.validateRequest("POST", url, literalBody.toByteArray()))
        assertThrows(Exception::class.java) { approval.validateRequest("GET", url, literalBody.toByteArray()) }
        assertThrows(Exception::class.java) { approval.validateRequest("POST", "https://outside.example/v1/chat/completions", literalBody.toByteArray()) }
        assertThrows(Exception::class.java) { approval.validateRequest("POST", url, literalBody.replace("synthetic-model", "unapproved-model").toByteArray()) }
    }

    @Test fun catalogRequestsRequireExplicitApprovalOfTheExactGetRoute() {
        val catalog = "https://model.internal.example/v1/models"
        val withoutCatalog = ConnectionPolicy.parse(policy(), "synthetic-service", url)
        assertThrows(IllegalArgumentException::class.java) {
            freezeApprovedCatalogContent(withoutCatalog, "GET", catalog, EmptyContent)
        }
        val approval = ConnectionPolicy.parse(policy(extra = ",\"modelsUrl\":\"$catalog\""), "synthetic-service", url)
        assertSame(EmptyContent, freezeApprovedCatalogContent(approval, "GET", catalog, EmptyContent))
        listOf(url, "$catalog/other", "$catalog?cursor=next", "$catalog#fragment",
            catalog.replace("example/", "example:8443/"), catalog.replace("model.internal", "other.internal")).forEach {
            assertThrows(IllegalArgumentException::class.java) {
                freezeApprovedCatalogContent(approval, "GET", it, EmptyContent)
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            freezeApprovedCatalogContent(approval, "POST", catalog, EmptyContent)
        }
        assertThrows(IllegalArgumentException::class.java) {
            freezeApprovedCatalogContent(approval, "GET", catalog, TextContent("{}", ContentType.Application.Json))
        }
        assertThrows(IllegalArgumentException::class.java) { approval.validateRequest("GET", catalog, byteArrayOf()) }
        assertThrows(IllegalArgumentException::class.java) {
            approval.validateRequest("POST", catalog, """{"model":"synthetic-model"}""".toByteArray())
        }
        listOf(url, catalog.replace("model.internal", "other.internal"), catalog.replace("example/", "example:8443/")).forEach {
            assertThrows(IllegalArgumentException::class.java) {
                ConnectionPolicy.parse(policy(extra = ",\"modelsUrl\":\"$it\""), "synthetic-service", url)
            }
        }
    }

    @Test fun catalogResponseIsBoundedAndOnlyIncludesApprovedIds() {
        val approved = setOf("agent/v2:latest", "chat-v2", "absent")
        val response = """
            {"data":[{"id":"chat-v2"},{"id":"agent/v2:latest","owned_by":"synthetic"},
            {"id":"chat-v2"},{"id":"outside"},{"id":12},null],"next":"https://outside.example"}
        """.trimIndent().toByteArray()
        assertEquals(listOf("agent/v2:latest", "chat-v2"), ModelDiscovery.parseModels(response, approved).map { it.id })
        assertTrue(ModelDiscovery.parseModels("{\"data\":[]}".toByteArray(), approved).isEmpty())
        assertThrows(Exception::class.java) { ModelDiscovery.parseModels("{}".toByteArray(), approved) }
        assertThrows(Exception::class.java) {
            ModelDiscovery.parseModels("{\"data\":[]} {}".toByteArray(), approved)
        }
        assertThrows(IllegalArgumentException::class.java) {
            ModelDiscovery.parseModels(ByteArray(256 * 1024 + 1), approved)
        }
    }

    @Test fun contextProbeUsesOnlyAnApprovedModelAndExplicitWindowEvidence() {
        val approval = ConnectionPolicy.parse(policy(), "synthetic-service", url)
        val body = ModelDiscovery.probeBody("synthetic-model")
        assertEquals(body, approval.validateRequest("POST", url, body.toByteArray()))
        assertTrue(body.length < 200 && body.contains("Reply only OK.") && body.contains("\"stream\":true"))
        assertThrows(IllegalArgumentException::class.java) {
            approval.validateRequest("POST", url, ModelDiscovery.probeBody("other").toByteArray())
        }
        fun limit(text: String) = ModelDiscovery.probeLimit(text.toByteArray())
        assertEquals(131_072L, limit("""{"error":{"message":"This model's maximum context length is 131072 tokens. You requested 262145."}}"""))
        assertEquals(32_768L, limit("""{"message":"max_model_len=32768, prompt length 10"}"""))
        assertEquals(8_192L, limit("""{"error":{"max_context_length":8192}}"""))
        assertNull(limit("""{"error":{"message":"max_tokens must be below 4096"}}"""))
        assertNull(limit("""{"error":{"message":"maximum context length is 32,768"}}"""))
        assertNull(limit("""{"error":{"message":"max_model_len=4096.5"}}"""))
        assertNull(limit("""{"error":{"message":"max_model_len=4096","max_context_length":8192}}"""))
        assertNull(limit("""{"choices":[{"message":{"content":"max_model_len=8192"}}]}"""))
        assertNull(limit("""{"error":{"max_context_length":9223372036854775807}}"""))
        assertNull(limit("not JSON"))
        assertNull(ModelDiscovery.probeLimit(ByteArray(16_385)))
    }

    @Test fun contextValidationChecksBothSidesAndChangesInput() {
        kotlinx.coroutines.runBlocking {
            for (window in listOf(2048, 12288, 32768, 65536, 128000, 131072, 262144, 50000)) {
                val calls = mutableListOf<Pair<Int, Int>>()
                val measured = ModelDiscovery.measureContext { output, padding ->
                    calls += output to padding
                    val input = 17L + padding
                    if (input + output > window) Probe.ContextExceeded else Probe.Accepted(if (output == 1) input else null)
                }
                assertTrue(calls.size <= 9)
                if (window == 50000) {
                    assertNull(measured.limit)
                } else {
                    assertEquals(window.toLong(), measured.limit)
                    assertTrue((window - 17 to 0) in calls)
                    assertTrue((window - 16 to 0) in calls)
                    assertTrue((window - 17 to 64) in calls)
                }
            }
            val outputOnly = ModelDiscovery.measureContext { output, _ ->
                if (output > 8192 - 17) Probe.ContextExceeded else Probe.Accepted(17)
            }
            assertNull(outputOnly.limit)
        }
    }

    @Test fun contextSilentClampShowsOnlyMeasuredInputsAndStopsOnErrors() {
        kotlinx.coroutines.runBlocking {
            val approval = ConnectionPolicy.parse(policy(), "synthetic-service", url)
            val calls = mutableListOf<Pair<Int, Int>>()
            val measured = ModelDiscovery.measureContext { output, padding ->
                calls += output to padding
                val body = ModelDiscovery.probeBody("synthetic-model", output, padding)
                assertEquals(body, approval.validateRequest("POST", url, body.toByteArray()))
                assertTrue(body.length < 17000)
                if (padding > 0) assertTrue(body.contains("\"max_tokens\":1") && body.contains("\"stream\":false"))
                Probe.Accepted(13L + padding)
            }
            assertEquals(listOf(262145 to 0, 1 to 2048, 1 to 8192), calls)
            assertNull(measured.limit)
            assertEquals(8205L, measured.minimum)
            val smaller = ModelDiscovery.measureContext { output, padding ->
                if (output > 1) Probe.OutputRestricted
                else if (padding == 8192) Probe.Reported(4096) else Probe.Accepted(2060)
            }
            assertEquals(4096L, smaller.limit)
            for (first in listOf(Probe.Unknown, Probe.Reported(24576))) {
                var count = 0
                val result = ModelDiscovery.measureContext { _, _ -> count++; first }
                assertEquals(1, count)
                assertEquals((first as? Probe.Reported)?.limit, result.limit)
            }
            var attempts = 0
            val failure = runCatching {
                ModelDiscovery.measureContext { _, _ ->
                    if (++attempts == 1) Probe.ContextExceeded else throw ModelCatalogHttpError(429)
                }
            }.exceptionOrNull()
            assertTrue(failure is ModelCatalogHttpError)
            assertEquals(2, attempts)
            attempts = 0
            val cancelled = runCatching {
                ModelDiscovery.measureContext { _, _ ->
                    if (++attempts == 1) Probe.ContextExceeded else throw kotlinx.coroutines.CancellationException()
                }
            }.exceptionOrNull()
            assertTrue(cancelled is kotlinx.coroutines.CancellationException)
            assertEquals(2, attempts)
        }
    }

    @Test fun contextProbeDistinguishesGatewayErrorsFromModelTextAndOutputCaps() {
        fun probe(json: String, status: Int = 400) = ModelDiscovery.parseProbe(status, json.toByteArray())
        assertEquals(Probe.Reported(32768), probe("""{"error":{"message":"{\"error\":{\"max_context_length\":32768}}"}}"""))
        assertEquals(Probe.Reported(65536), probe("""{"error":{"message":"maximum context window is 65536 tokens"}}""", 200))
        assertEquals(Probe.ContextExceeded, probe("""{"error":{"code":"context_length_exceeded"}}"""))
        assertEquals(Probe.Reported(8192), probe("""{"error":{"n_ctx":8192,"n_prompt_tokens":8201}}"""))
        assertEquals(Probe.Unknown, probe("""{"error":{"n_ctx":8192}}"""))
        assertEquals(Probe.OutputRestricted, probe("""{"error":{"message":"max_tokens cannot exceed 4096"}}"""))
        assertEquals(Probe.Unknown, probe("""{"error":{"message":"request rejected"}}"""))
        assertEquals(Probe.Unknown, probe("""{"error":{"message":"max_model_len=8192","context_window":4096}}"""))
        assertEquals(Probe.Accepted(57), probe("""{"choices":[{"message":{"content":"max_model_len=999"}}],"usage":{"prompt_tokens":57}}""", 200))
        assertEquals(Probe.Unknown, probe("""{"usage":{"prompt_tokens":123}}""", 200))
    }

    @Test fun contextLookupStopsAtFirstSupportedAnswerAndHonorsDeniedCatalog() {
        kotlinx.coroutines.runBlocking {
            var probes = 0
            suspend fun probe(): ContextDetection { probes++; return ContextDetection(8_192L) }
            assertEquals(12_288L, ModelDiscovery.resolveContext("a", true,
                { listOf(CatalogModel("a", 12_288L)) }, ::probe).limit)
            assertEquals(0, probes)
            assertEquals(8_192L, ModelDiscovery.resolveContext("a", false,
                { error("Catalog not approved") }, ::probe).limit)
            assertEquals(8_192L, ModelDiscovery.resolveContext("a", true,
                { listOf(CatalogModel("b", 65_536L), CatalogModel("a", null)) }, ::probe).limit)
            assertEquals(8_192L, ModelDiscovery.resolveContext("a", true,
                { throw ModelCatalogHttpError(404) }, ::probe).limit)
            val failure = runCatching { ModelDiscovery.resolveContext("a", true,
                { throw ModelCatalogHttpError(403) }, ::probe) }.exceptionOrNull()
            assertTrue(failure is ModelCatalogHttpError)
            assertEquals(3, probes)
        }
    }

    @Test fun catalogContextUsesServedLimitsAndIgnoresUnapprovedOrAmbiguousData() {
        val response = """
            {"data":[
              {"id":"loaded","owned_by":"llamacpp","context_length":32768,"meta":{"n_ctx":12288,"n_ctx_train":32768},"status":{"args":["server","--ctx-size","12288","--parallel","1"]}},
              {"id":"unloaded","owned_by":"llamacpp","context_length":40960,"status":{"args":["server","--ctx-size","12288","--parallel","1"]}},
              {"id":"shared","owned_by":"llamacpp","meta":{"n_ctx":12288},"status":{"args":["--ctx-size","12288","--parallel","2"]}},
              {"id":"training-only","context_length":32768,"meta":{"n_ctx_train":32768}},
              {"id":"typed","max_model_len":8192},
              {"id":"invalid","max_model_len":"8192"},
              {"id":"ambiguous","max_model_len":8192},{"id":"ambiguous","max_model_len":16384},
              {"id":"outside","max_model_len":65536}
            ]}
        """.trimIndent().toByteArray()
        val expected = mapOf("loaded" to 12288L, "unloaded" to 12288L, "shared" to null,
            "training-only" to null, "typed" to 8192L, "invalid" to null, "ambiguous" to null)
        assertEquals(expected, ModelDiscovery.parseModels(response, expected.keys).associate { it.id to it.contextWindow })
    }

    @Test fun missingApprovalAndUnapprovedServiceAreRefused() {
        assertThrows(Exception::class.java) { ConnectionPolicy.parse(ByteArray(0), "synthetic-service", url) }
        assertThrows(Exception::class.java) { ConnectionPolicy.parse(policy(), "other-service", url) }
        assertThrows(Exception::class.java) { ConnectionPolicy.parse(policy(), "synthetic-service", "https://outside.example/v1/chat/completions") }
    }

    @Test fun publicLoopbackAndResolverInputsAreRefused() {
        listOf("127.0.0.1", "169.254.169.254", "8.8.8.8", "outside.example", "010.0.0.1", "10.0.0.256", "::1").forEach {
            assertThrows(Exception::class.java) { ConnectionPolicy.parse(policy(it), "synthetic-service", url) }
        }
    }

    @Test fun urlsCannotCarryCredentialsQueriesOrTraversal() {
        listOf("http://model.internal.example/v1/chat/completions", "https://key@model.internal.example/v1/chat/completions",
            "$url?api_key=synthetic", "$url#fragment", "https://model.internal.example/v1/../chat/completions",
            "https://model.internal.example/%2e%2e/chat/completions").forEach {
            assertThrows(Exception::class.java) { ConnectionPolicy.parseUri(it) }
        }
    }

    @Test fun unknownFieldsDuplicateKeysAndAmbiguousBodiesAreRefused() {
        assertThrows(Exception::class.java) { ConnectionPolicy.parse(policy(extra = ",\"allowAll\":true"), "synthetic-service", url) }
        assertThrows(Exception::class.java) { ConnectionPolicy.parse(policy(extra = ",\"credentialVersion\":null"), "synthetic-service", url) }
        assertEquals("synthetic-model", ConnectionPolicy.requestModel("""{"model":"synthetic-model","messages":[]}""".toByteArray()))
        assertThrows(Exception::class.java) { ConnectionPolicy.requestModel("""{"model":"other","model":"synthetic-model"}""".toByteArray()) }
        assertThrows(Exception::class.java) { ConnectionPolicy.requestModel("""{"model":["synthetic-model"]}""".toByteArray()) }
        assertThrows(Exception::class.java) { ConnectionPolicy.requestModel("""{"model":"synthetic-model","models":["fallback"]}""".toByteArray()) }
        assertThrows(Exception::class.java) { ConnectionPolicy.parse(policy().toString(Charsets.UTF_8).replace("\"version\":1", "\"version\":4294967297").toByteArray(), "synthetic-service", url) }
    }
}
