package ee.carlrobert.codegpt.integrations

import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.intellij.openapi.components.service
import ee.carlrobert.codegpt.agent.clients.ConnectionPolicy
import ee.carlrobert.codegpt.agent.clients.MissingConnectionApprovalFile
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
    val digest: String,
    val local: Boolean = false,
    val reviewActions: Set<ReviewAction> = emptySet(),
    val inbox: InboxGrant? = null,
    val research: Set<WikiFeature> = emptySet(),
    val treeRootIds: Set<String> = emptySet(),
    val deniedPageIds: Set<String> = emptySet(),
    val filters: ScopeFilters = ScopeFilters()
) {
    fun permitsPage(id: String) = IntegrationPolicy.identifier.matches(id) && id !in deniedPageIds &&
        (local || id in pageIds)

    fun resolve(host: String): Array<InetAddress> {
        require(host == base.host)
        return addresses.map { InetAddress.getByAddress(host, it.copyOf()) }.toTypedArray()
    }
}

internal class IntegrationIssue(val key: String, val status: Int? = null) : IllegalStateException(key)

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
        val managed = managedPolicy()
        if (managed != null) return parse(managed, provider, connection)
        val binding = service<IntegrationSettings>().localBinding(provider, connection)
        return localApproval(provider, connection, binding) { host ->
            InetAddress.getAllByName("$host.").map { it.hostAddress }
        }
    }

    internal data class ReviewGrant(val binding: String, val policyDigest: String) {
        fun verify(plan: ReviewPlan, approval: ApprovedIntegration) {
            require(approval.provider == plan.provider && approval.credentialVersion == binding &&
                approval.digest == policyDigest && approval.local == policyDigest.isEmpty())
            require(approval.scope == plan.repository || approval.local && approval.scope.isEmpty())
            require(approval.local || plan.action in approval.reviewActions)
        }
    }

    internal fun reviewGrant(plan: ReviewPlan, connection: IntegrationConnection): ReviewGrant {
        require(connection.allowsReview(plan.provider, plan.action) && connection.filters.accepts(plan.repository))
        val policy = managedPolicy()
        if (policy == null) {
            require(plan.provider == IntegrationProvider.BITBUCKET)
            val binding = service<IntegrationSettings>().localBinding(plan.provider, connection)
                ?: throw IntegrationIssue("tokenRequired")
            return ReviewGrant(binding, "")
        }
        val approval = parse(policy, plan.provider, connection)
        return ReviewGrant(approval.credentialVersion, approval.digest).also { it.verify(plan, approval) }
    }

    fun inboxes(connection: IntegrationConnection, bytes: ByteArray = requireNotNull(managedPolicy())): List<ApprovedIntegration> {
        require(connection.enabled && connection.readDiff && connection.readResource && bytes.size in 1..65536)
        val base = parseBase(connection.baseUrl)
        val kind = IntegrationProvider.BITBUCKET
        return mapper.readTree(bytes).path("integrations").filter {
            it.has("reviewInbox") && connection.filters.accepts(it.path("scope").asText()) && it.path("provider").asText() == kind.name &&
                parseBase(it.path("baseUrl").asText()) == base &&
                (connection.scope.isEmpty() || connection.scope == it.path("scope").asText())
        }.map { parse(bytes, kind, connection.copy(scope = it.path("scope").asText())) }.also { entries ->
            require(entries.isNotEmpty() && entries.map { it.credentialVersion to it.inbox!!.user }.distinct().size == 1)
        }
    }

    fun wikiSpaces(connection: IntegrationConnection): List<ApprovedIntegration> =
        managedPolicy()?.let { matching(it, IntegrationProvider.CONFLUENCE, connection).also { grants ->
            require(grants.isNotEmpty())
        } }.orEmpty()

    fun wiki(connection: IntegrationConnection, bytes: ByteArray = requireNotNull(managedPolicy())) =
        matching(bytes, IntegrationProvider.CONFLUENCE, connection).filter { WikiFeature.RESEARCH in it.research }
            .also { require(it.isNotEmpty()) }

    val localResearch = setOf(WikiFeature.RESEARCH, WikiFeature.TREE, WikiFeature.INDEX)

    fun research(connection: IntegrationConnection, binding: String?): List<ApprovedIntegration> {
        val bytes = managedPolicy()
        if (bytes != null) return wiki(connection, bytes)
        if (binding.isNullOrEmpty()) throw IntegrationIssue("tokenRequired")
        val provider = IntegrationProvider.CONFLUENCE
        connection.filters.validate(provider)
        if (connection.scope.isNotEmpty()) require(connection.filters.accepts(validateScope(provider, connection.scope)))
        return listOf(ApprovedIntegration(provider, parseBase(connection.baseUrl), connection.scope,
            emptyList(), binding, emptySet(), "", local = true, research = localResearch, filters = connection.filters))
    }

    fun managedScopes(provider: IntegrationProvider, connection: IntegrationConnection) =
        managedPolicy()?.let { matching(it, provider, connection) }

    private fun managedPolicy(): ByteArray? = try {
        ConnectionPolicy.readApprovalFile(POLICY_FILE)
    } catch (_: MissingConnectionApprovalFile) {
        null
    }

    internal fun localApproval(provider: IntegrationProvider, connection: IntegrationConnection,
                               binding: String?, resolve: (String) -> List<String>): ApprovedIntegration {
        require(provider.supportsDiscovery && connection.enabled)
        if (binding.isNullOrBlank()) throw IntegrationIssue("tokenRequired")
        val base = parseBase(connection.baseUrl)
        val scope = connection.scope
        connection.filters.validate(provider)
        if (scope.isNotEmpty()) require(connection.filters.accepts(validateScope(provider, scope)))
        val host = base.host
        val addresses = if (host.all { it.isDigit() || it == '.' }) listOf(host) else resolve(host)
        val pins = try {
            require(addresses.size in 1..32)
            addresses.distinct().map(ConnectionPolicy::parseAddress)
        } catch (_: IllegalArgumentException) {
            throw IntegrationIssue("privateOnly")
        }
        return ApprovedIntegration(provider, base, scope, pins, binding, emptySet(), "", local = true, filters = connection.filters)
    }

    fun verify(approval: ApprovedIntegration, connection: IntegrationConnection) {
        if (approval.local) {
            check(managedPolicy() == null && service<IntegrationSettings>().localBinding(approval.provider, connection) ==
                approval.credentialVersion) { "Integration settings changed" }
        } else {
            check(digest(ConnectionPolicy.readApprovalFile(POLICY_FILE)) == approval.digest) {
                "Integration approval changed"
            }
        }
    }

    fun parse(bytes: ByteArray, provider: IntegrationProvider, connection: IntegrationConnection): ApprovedIntegration =
        matching(bytes, provider, connection).singleOrNull() ?: error("This internal integration has not been approved")

    private fun matching(bytes: ByteArray, provider: IntegrationProvider, connection: IntegrationConnection): List<ApprovedIntegration> {
        require(connection.enabled && bytes.size in 1..65_536)
        val base = parseBase(connection.baseUrl)
        val scope = connection.scope
        if (scope.isNotEmpty()) validateScope(provider, scope)
        val root = mapper.readTree(bytes)
        require(root.isObject && root.fieldNames().asSequence().toSet() == setOf("version", "integrations"))
        val version = root["version"]
        require(version.isIntegralNumber && version.canConvertToInt() && version.intValue() == 1)
        val entries = root["integrations"]
        require(entries.isArray && entries.size() in 1..32)
        val approvals = entries.map { entry ->
            require(entry.isObject && entry.fieldNames().asSequence().toSet() - setOf("pageIds", "reviewActions", "reviewInbox", "research", "treeRootIds", "deniedPageIds") ==
                setOf("provider", "baseUrl", "scope", "addresses", "credentialVersion"))
            val kind = IntegrationProvider.valueOf(entry["provider"].strictText())
            val entryBase = parseBase(entry["baseUrl"].strictText())
            val entryScope = validateScope(kind, entry["scope"].strictText())
            val addresses = entry["addresses"].textList(16).distinct().map(ConnectionPolicy::parseAddress)
            val credential = entry["credentialVersion"].strictText()
            require(addresses.isNotEmpty() && credential.matches(Regex("[A-Za-z0-9-]{16,80}")))
            val pages = entry["pageIds"]?.let {
                require(kind == IntegrationProvider.CONFLUENCE)
                it.textList(2048).onEach { id -> require(identifier.matches(id)) }.toSet()
            }.orEmpty()
            fun ids(field: String) = entry[field]?.let { values ->
                require(kind == IntegrationProvider.CONFLUENCE)
                values.textList(2048).onEach { require(identifier.matches(it)) }.toSet().also {
                    require(it.isNotEmpty() && it.size == values.size())
                }
            }.orEmpty()
            val roots = ids("treeRootIds")
            val denied = ids("deniedPageIds")
            require(pages.containsAll(roots) && pages.none { it in denied })
            val actions = entry["reviewActions"]?.let { values ->
                require(kind != IntegrationProvider.CONFLUENCE && values.isArray && values.size() <= 2)
                values.map { ReviewAction.valueOf(it.strictText()) }.toSet().also { require(it.size == values.size()) }
            }.orEmpty()
            ApprovedIntegration(kind, entryBase, entryScope, addresses, credential, pages, digest(bytes),
                treeRootIds = roots, deniedPageIds = denied,
                research = entry["research"]?.let { values ->
                    require(kind == IntegrationProvider.CONFLUENCE && pages.isNotEmpty())
                    values.textList(WikiFeature.entries.size).map { WikiFeature.valueOf(it) }.toSet().also {
                        require(it.size == values.size() && WikiFeature.RESEARCH in it)
                    }
                }.orEmpty(), reviewActions = actions, inbox = entry["reviewInbox"]?.let { inbox ->
                    require(kind == IntegrationProvider.BITBUCKET && inbox.isObject &&
                        inbox.fieldNames().asSequence().toSet() - "jira" == setOf("user", "automatic", "decisions"))
                    val user = inbox["user"].strictText()
                    require(segment.matches(user) && inbox["automatic"].isBoolean && inbox["decisions"].isBoolean)
                    InboxGrant(user, inbox["automatic"].booleanValue(), inbox["decisions"].booleanValue(),
                        inbox["jira"]?.strictText()?.also { require(it.matches(Regex("[a-f0-9]{64}"))) }.orEmpty())
                }).also { require(roots.isEmpty() || WikiFeature.TREE in it.research) }
        }
        val matches = approvals.filter { it.provider == provider && it.base == base && (scope.isEmpty() || it.scope == scope) }
        if (provider == IntegrationProvider.CONFLUENCE && matches.size > 1) {
            val first = matches.first()
            val ids = mutableSetOf<String>()
            require(matches.map { it.scope }.distinct().size == matches.size)
            require(matches.all { entry ->
                entry.credentialVersion == first.credentialVersion &&
                    entry.addresses.map { it.toList() }.toSet() == first.addresses.map { it.toList() }.toSet() &&
                    entry.pageIds.all(ids::add)
            })
            require(matches.none { entry -> entry.deniedPageIds.any { it in ids } })
        }
        connection.filters.validate(provider)
        return matches.filter { connection.filters.accepts(it.scope) }.map { it.copy(filters = connection.filters) }
    }

    fun parseBase(value: String): URI {
        require(value.length in 1..512)
        val input = URI(value.removeSuffix("/"))
        require(input.scheme.equals("https", true) && input.host != null && input.rawUserInfo == null &&
            input.rawQuery == null && input.rawFragment == null && !input.rawAuthority.endsWith(':'))
        val portPart = if (input.port == -1) "" else ":" + input.port
        val verified = ConnectionPolicy.parseUri("https://" + input.host.lowercase() + portPart + input.rawPath + "/intrapilot-boundary")
        if (verified.host.all { it.isDigit() || it == '.' }) ConnectionPolicy.parseAddress(verified.host)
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
