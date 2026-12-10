package ee.carlrobert.codegpt.integrations

import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import ee.carlrobert.codegpt.agent.clients.ConnectionPolicy
import java.net.InetAddress
import java.net.URI
import java.security.MessageDigest

internal data class ApprovedIntegration(
    val provider: IntegrationProvider,
    val base: URI,
    val scope: String,
    val addresses: List<ByteArray>,
    val credentialVersion: String,
    val pageIds: Set<String>,
    val digest: String
) {
    fun resolve(host: String): Array<InetAddress> {
        require(host == base.host)
        return addresses.map { InetAddress.getByAddress(host, it.copyOf()) }.toTypedArray()
    }
}

internal object IntegrationPolicy {
    private const val POLICY_FILE = "approved-integrations.json"
    private val segment = Regex("[A-Za-z0-9_][A-Za-z0-9_.-]{0,79}")
    private val publicHosts = setOf("github.com", "gitlab.com", "bitbucket.org", "atlassian.net", "atlassian.com")
    internal val identifier = Regex("[1-9][0-9]{0,17}")
    internal val mapper = ObjectMapper()
        .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)

    fun approve(provider: IntegrationProvider, connection: IntegrationConnection): ApprovedIntegration {
        check(connection.enabled) { "Integration is disabled" }
        return parse(ConnectionPolicy.readApprovalFile(POLICY_FILE), provider, connection)
    }

    fun verify(approval: ApprovedIntegration) {
        check(digest(ConnectionPolicy.readApprovalFile(POLICY_FILE)) == approval.digest) {
            "Integration approval changed"
        }
    }

    fun parse(bytes: ByteArray, provider: IntegrationProvider, connection: IntegrationConnection): ApprovedIntegration {
        require(connection.enabled && bytes.size in 1..65_536)
        val base = parseBase(connection.baseUrl)
        val scope = validateScope(provider, connection.scope)
        val root = mapper.readTree(bytes)
        require(root.isObject && root.fieldNames().asSequence().toSet() == setOf("version", "integrations"))
        val version = root["version"]
        require(version.isIntegralNumber && version.canConvertToInt() && version.intValue() == 1)
        val entries = root["integrations"]
        require(entries.isArray && entries.size() in 1..32)
        val approvals = entries.map { entry ->
            require(entry.isObject && entry.fieldNames().asSequence().toSet() - "pageIds" ==
                setOf("provider", "baseUrl", "scope", "addresses", "credentialVersion"))
            val kind = IntegrationProvider.valueOf(entry["provider"].strictText())
            val entryBase = parseBase(entry["baseUrl"].strictText())
            val entryScope = validateScope(kind, entry["scope"].strictText())
            val addresses = entry["addresses"].textList(16).distinct().map(ConnectionPolicy::parseAddress)
            val credential = entry["credentialVersion"].strictText()
            require(addresses.isNotEmpty() && credential.matches(Regex("[A-Za-z0-9-]{16,80}")))
            val pages = entry["pageIds"]?.let {
                require(kind == IntegrationProvider.CONFLUENCE)
                it.textList(64).onEach { id -> require(identifier.matches(id)) }.toSet()
            }.orEmpty()
            ApprovedIntegration(kind, entryBase, entryScope, addresses, credential, pages, digest(bytes))
        }
        return approvals.singleOrNull { it.provider == provider && it.base == base && it.scope == scope }
            ?: error("This internal integration has not been approved")
    }

    fun parseBase(value: String): URI {
        require(value.length in 1..512)
        val trimmed = value.removeSuffix("/")
        val verified = ConnectionPolicy.parseUri("$trimmed/intrapilot-boundary")
        val path = verified.rawPath.removeSuffix("/intrapilot-boundary")
        require(path.isEmpty() || path.drop(1).split('/').all(segment::matches))
        require(publicHosts.none { verified.host == it || verified.host.endsWith(".$it") })
        val port = if (verified.port == 443) -1 else verified.port
        return URI("https", null, verified.host, port, path, null, null)
    }

    fun validateScope(provider: IntegrationProvider, scope: String): String {
        require(scope.length in 1..320)
        val parts = scope.split('/')
        val allowed = when (provider) {
            IntegrationProvider.CONFLUENCE -> parts.size == 1
            IntegrationProvider.GITLAB -> parts.size in 2..8
            else -> parts.size == 2
        }
        require(allowed && parts.all(segment::matches)) { "Invalid integration repository or space" }
        return scope
    }

    private fun JsonNode.strictText(): String {
        require(isTextual && textValue().length in 1..512)
        return textValue()
    }

    private fun JsonNode.textList(limit: Int): List<String> {
        require(isArray && size() <= limit)
        return map { it.strictText() }
    }

    private fun digest(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
