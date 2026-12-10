package ee.carlrobert.codegpt.agent.clients

import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.sun.jna.Platform
import com.sun.jna.platform.win32.Kernel32
import java.net.InetAddress
import java.net.URI
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.security.MessageDigest

internal data class ApprovedConnection(
    val serviceId: String,
    val uri: URI,
    val models: Set<String>,
    val addresses: List<ByteArray>,
    val credentialVersion: String?,
    val policyDigest: String,
    val modelsUri: URI? = null
) {
    fun validateRequest(method: String, url: String, bytes: ByteArray): String {
        require(method == "POST" && matches(url)) { "Unapproved model request" }
        require(bytes.size <= 16 * 1024 * 1024)
        require(ConnectionPolicy.requestModel(bytes) in models) { "Unapproved model ID" }
        return bytes.toString(Charsets.UTF_8)
    }

    fun matches(url: String): Boolean = matchesRoute(uri, url)

    fun validateCatalogRequest(method: String, url: String) {
        require(method == "GET" && modelsUri?.let { matchesRoute(it, url) } == true) {
            "Unapproved model catalog request"
        }
    }

    private fun matchesRoute(approved: URI, url: String): Boolean = runCatching {
        val candidate = ConnectionPolicy.parseUri(url)
        sameOrigin(candidate, approved) && candidate.rawPath == approved.rawPath
    }.getOrDefault(false)

    fun resolve(host: String): Array<InetAddress> {
        require(host == uri.host) { "Unapproved model host" }
        return addresses.map { InetAddress.getByAddress(host, it.copyOf()) }.toTypedArray()
    }
}

private fun sameOrigin(first: URI, second: URI): Boolean =
    first.host == second.host && first.effectiveHttpsPort() == second.effectiveHttpsPort()

private fun URI.effectiveHttpsPort(): Int = if (port == -1) 443 else port

internal object ConnectionPolicy {
    private val mapper = ObjectMapper()
        .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
    private const val POLICY_FILE = "approved-connections.json"

    fun approve(serviceId: String, url: String): ApprovedConnection =
        parse(readApprovalFile(POLICY_FILE), serviceId, url)

    fun verify(connection: ApprovedConnection) {
        require(digest(readApprovalFile(POLICY_FILE)) == connection.policyDigest) { "Model approval changed" }
    }

    internal fun requestModel(bytes: ByteArray): String {
        val body = mapper.readTree(bytes)
        require(body.isObject && listOf("models", "route", "provider", "providers", "api_key", "apiKey", "base_url", "baseUrl", "endpoint", "authorization").none { body.has(it) }) { "Model routing overrides are not permitted" }
        require(body["model"]?.isTextual == true) { "A model ID is required" }
        return text(body["model"])
    }

    internal fun parse(bytes: ByteArray, serviceId: String, url: String): ApprovedConnection {
        require(bytes.size <= 65_536) { "Invalid model approval" }
        val root = mapper.readTree(bytes)
        require(root.isObject && root.fieldNames().asSequence().toSet() == setOf("version", "connections"))
        require(root["version"].isIntegralNumber && root["version"].canConvertToInt() && root["version"].intValue() == 1)
        val entries = root["connections"]
        require(entries.isArray && entries.size() in 1..32)
        val parsed = entries.map { entry ->
            require(entry.isObject && entry.fieldNames().asSequence().toSet() - "modelsUrl" ==
                setOf("serviceId", "url", "models", "addresses", "credentialVersion"))
            val id = text(entry["serviceId"])
            val uri = parseUri(text(entry["url"]))
            val models = strings(entry["models"]).toSet()
            val addresses = strings(entry["addresses"]).map(::parseAddress)
            val version = entry["credentialVersion"].let {
                if (it.isNull) null else text(it).also { value -> require(value.matches(Regex("[A-Za-z0-9-]{16,80}"))) }
            }
            val modelsUri = entry["modelsUrl"]?.let {
                parseUri(text(it)).also { catalog ->
                    require(sameOrigin(uri, catalog) && uri.rawPath != catalog.rawPath) {
                        "The model catalog must be a distinct route on the approved server"
                    }
                }
            }
            ApprovedConnection(id, uri, models, addresses, version, digest(bytes), modelsUri)
        }
        require(parsed.map { it.serviceId to it.uri.toString() }.distinct().size == parsed.size)
        return parsed.singleOrNull { it.serviceId == serviceId && it.matches(url) }
            ?: error("This internal model connection has not been approved")
    }

    internal fun parseUri(value: String): URI {
        val uri = URI(value)
        require(uri.scheme == "https" && uri.host != null && uri.host == uri.host.lowercase())
        require(uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null)
        require(uri.port == -1 || uri.port in 1..65535)
        require(uri.host.matches(Regex("[a-z0-9](?:[a-z0-9.-]*[a-z0-9])?")))
        require(uri.rawPath.matches(Regex("/[A-Za-z0-9/_.-]+")) && uri.normalize() == uri)
        return uri
    }

    internal fun parseAddress(value: String): ByteArray {
        val parts = value.split('.')
        require(parts.size == 4 && parts.all { it.matches(Regex("0|[1-9][0-9]{0,2}")) })
        val numbers = parts.map { it.toInt().also { number -> require(number in 0..255) } }
        require(numbers[0] == 10 || numbers[0] == 172 && numbers[1] in 16..31 ||
            numbers[0] == 192 && numbers[1] == 168 || numbers[0] == 100 && numbers[1] in 64..127)
        return numbers.map(Int::toByte).toByteArray()
    }

    private fun text(node: JsonNode): String {
        require(node.isTextual && node.textValue().length in 1..512)
        return node.textValue()
    }

    private fun strings(node: JsonNode): List<String> {
        require(node.isArray && node.size() in 1..32)
        return node.map(::text).also { require(it.distinct().size == it.size) }
    }

    internal fun readApprovalFile(fileName: String): ByteArray {
        val path = Path.of(com.intellij.openapi.application.PathManager.getConfigPath(), "intrapilot", fileName)
        require(path.isAbsolute && !path.toString().startsWith("\\\\"))
        val ancestors = generateSequence(path) { it.parent }.toList().asReversed()
        ancestors.forEach { current ->
            require(!Files.isSymbolicLink(current)) { "Linked model approval path" }
            if (Platform.isWindows()) {
                val attributes = Kernel32.INSTANCE.GetFileAttributes(current.toString())
                require(attributes != -1 && attributes and 0x400 == 0) { "Invalid model approval path" }
            }
        }

        require(Files.isRegularFile(path, NOFOLLOW_LINKS))
        ee.carlrobert.codegpt.agent.tools.ModelFileAccess.requireSingleLink(path)
        return Files.newInputStream(path, NOFOLLOW_LINKS).use { it.readNBytes(65_537) }
            .also { require(it.size <= 65_536) }
    }

    private fun digest(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
