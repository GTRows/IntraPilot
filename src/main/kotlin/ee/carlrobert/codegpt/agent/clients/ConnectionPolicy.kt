package ee.carlrobert.codegpt.agent.clients

import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.intellij.openapi.components.BaseState
import com.intellij.openapi.components.RoamingType
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.SimplePersistentStateComponent
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.service
import com.sun.jna.Native
import com.sun.jna.Platform
import com.sun.jna.platform.win32.Kernel32
import com.sun.jna.platform.win32.WinError
import com.sun.jna.platform.win32.WinNT
import ee.carlrobert.codegpt.credentials.CredentialsStore
import ee.carlrobert.codegpt.settings.service.custom.CustomServicesSettings
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.net.InetAddress
import java.net.URI
import java.net.UnknownHostException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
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

internal class MissingConnectionApprovalFile : IllegalStateException("No approval file")
internal class InvalidModelSetupEndpoint : IllegalArgumentException("Invalid model endpoint")
internal class ModelSetupPrivateAddressRequired : IllegalArgumentException("A private model address is required")

@Service
@State(name = "IntraPilotModelConnections",
    storages = [Storage("IntraPilotModelConnections.xml", roamingType = RoamingType.DISABLED)])
internal class LocalModelConnections : SimplePersistentStateComponent<LocalModelConnectionsState>(LocalModelConnectionsState()) {
    @Synchronized
    fun get(id: String): ByteArray? = state.policies[id]?.toByteArray()

    @Synchronized
    fun remember(id: String, policy: ByteArray, checkCurrentSettings: () -> Unit) {
        checkCurrentSettings()
        state.policies = (state.policies + (id to policy.toString(Charsets.UTF_8))).toMutableMap()
    }
}

internal class LocalModelConnectionsState : BaseState() {
    var policies by map<String, String>()
}

internal class ModelConnectionTest(
    val connection: ApprovedConnection,
    val verify: () -> Unit,
    val complete: () -> Unit
)

internal object ConnectionPolicy {
    private val mapper = ObjectMapper()
        .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
    private const val POLICY_FILE = "approved-connections.json"

    internal fun diagnosis(serviceId: String?): String {
        if (serviceId == null) return "No Agent model selected."
        val settings = service<CustomServicesSettings>().state.services.singleOrNull { it.id == serviceId }
            ?.chatCompletionSettings ?: return "Model configuration unavailable."
        val url = settings.url ?: return "Missing model URL."
        return try {
            val managed = managedPolicy()
            val source = if (managed == null) "Saved connection" else "Managed policy"
            val bytes = managed ?: service<LocalModelConnections>().get(serviceId)
                ?: return "No saved approval. Test the configured connection."
            val approved = parse(bytes, serviceId, url)
            val model = settings.body["model"] as? String
            if (model == null || model !in approved.models) "$source: model ID is not allowed."
            else "$source: route and model match. Network and credentials have not been tested."
        } catch (_: Exception) {
            "Connection blocked. Check the active policy, saved address and model binding."
        }
    }

    fun approve(serviceId: String, url: String): ApprovedConnection {
        managedPolicy()?.let { return parse(it, serviceId, url) }
        val local = service<LocalModelConnections>().get(serviceId) ?: throw MissingConnectionApprovalFile()
        return parse(local, serviceId, url).also { requireSavedModel(serviceId, url, it.models.single()) }
    }

    fun verify(connection: ApprovedConnection) {
        val managed = managedPolicy()
        val policy = managed ?: service<LocalModelConnections>().get(connection.serviceId)
            ?: throw MissingConnectionApprovalFile()
        require(digest(policy) == connection.policyDigest) { "Model approval changed" }
        if (managed == null) {
            requireSavedModel(connection.serviceId, connection.uri.toString(), connection.models.single())
            if (connection.credentialVersion == null) {
                CredentialsStore.requireCredentialVersion(connection.serviceId, null)
            }
        }
    }

    suspend fun approveFromConnectionTest(
        serviceId: String,
        url: String,
        model: String,
        configurationVersion: Long,
        resolveHost: (String) -> List<String> = { host ->
            InetAddress.getAllByName("$host.").map { it.hostAddress }
        }
    ): ModelConnectionTest {
        val job = currentCoroutineContext()
        fun requireActive() {
            job.ensureActive()
            check(configurationVersion == HttpClientProvider.configurationVersion()) { "Model configuration changed" }
        }
        managedPolicy()?.let {
            val connection = parse(it, serviceId, url)
            fun checkManaged() {
                requireActive()
                require(managedPolicy()?.let(::digest) == connection.policyDigest)
                connection.credentialVersion?.let { version -> CredentialsStore.requireCredentialVersion(serviceId, version) }
            }
            return ModelConnectionTest(connection, ::checkManaged, ::checkManaged)
        }
        val store = service<LocalModelConnections>()
        val previous = store.get(serviceId)
        fun requireCurrentSettings() {
            requireActive()
            requireSavedModel(serviceId, url, model)
        }
        requireCurrentSettings()
        val policy = localModelPolicy(serviceId, url, model, {
            requireCurrentSettings()
            CredentialsStore.bindingId(CredentialsStore.CredentialKey.CustomServiceApiKeyById(serviceId))
        }, resolveHost)
        val approved = parse(policy, serviceId, url)
        fun checkPending() {
            check(managedPolicy() == null) { "A managed model policy was installed" }
            check(previous.contentEquals(store.get(serviceId))) { "Model approval changed" }
            CredentialsStore.requireCredentialVersion(serviceId, approved.credentialVersion)
            requireCurrentSettings()
        }
        checkPending()
        return ModelConnectionTest(approved, ::checkPending) {
            store.remember(serviceId, policy, ::checkPending)
        }
    }

    internal fun localModelPolicy(
        serviceId: String,
        url: String,
        model: String,
        credentialVersion: () -> String?,
        resolveHost: (String) -> List<String>
    ): ByteArray {
        require(serviceId.isNotBlank() && serviceId.length <= 512)
        require(model.isNotBlank() && model.length <= 512 && model.none(Char::isISOControl))
        val uri = runCatching { parseUri(url) }.getOrElse { throw InvalidModelSetupEndpoint() }
        if (!uri.rawPath.endsWith("/chat/completions")) throw InvalidModelSetupEndpoint()
        val host = uri.host
        val addresses = try {
            val resolved = if (host.all { it.isDigit() || it == '.' }) listOf(host) else {
                if ('.' !in host) throw InvalidModelSetupEndpoint()
                resolveHost(host)
            }
            require(resolved.size in 1..32)
            resolved.onEach { parseAddress(it) }.distinct()
        } catch (failure: InvalidModelSetupEndpoint) {
            throw failure
        } catch (_: IllegalArgumentException) {
            throw ModelSetupPrivateAddressRequired()
        } catch (_: UnknownHostException) {
            throw UnknownHostException()
        }
        val entry = mapper.createObjectNode().apply {
            put("serviceId", serviceId)
            put("url", uri.toString())
            putArray("models").add(model)
            val pins = putArray("addresses")
            addresses.forEach { pins.add(it) }
            credentialVersion()?.let { put("credentialVersion", it) } ?: putNull("credentialVersion")
        }
        return mapper.writeValueAsBytes(mapper.createObjectNode().apply {
            put("version", 1)
            putArray("connections").add(entry)
        })
    }

    private fun managedPolicy(): ByteArray? = try {
        readApprovalFile(POLICY_FILE)
    } catch (_: MissingConnectionApprovalFile) {
        null
    }

    private fun requireSavedModel(serviceId: String, url: String, model: String) {
        val settings = service<CustomServicesSettings>().state.services
            .singleOrNull { it.id == serviceId }?.chatCompletionSettings
        require(settings != null && settings.url == url && settings.body["model"] == model) {
            "Model configuration changed"
        }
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
                if (attributes == -1) {
                    when (Native.getLastError()) {
                        WinError.ERROR_FILE_NOT_FOUND, WinError.ERROR_PATH_NOT_FOUND -> throw MissingConnectionApprovalFile()
                    }
                }
                require(attributes != -1 && attributes and 0x400 == 0) { "Invalid model approval path" }
                require(current == path || attributes and WinNT.FILE_ATTRIBUTE_DIRECTORY != 0) {
                    "Invalid model approval directory"
                }
            }
        }

        val attributes = try {
            Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        } catch (_: NoSuchFileException) {
            throw MissingConnectionApprovalFile()
        }
        require(attributes.isRegularFile)
        ee.carlrobert.codegpt.agent.tools.ModelFileAccess.requireSingleLink(path)
        return Files.newInputStream(path, NOFOLLOW_LINKS).use { it.readNBytes(65_537) }
            .also { require(it.size <= 65_536) }
    }

    private fun digest(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
