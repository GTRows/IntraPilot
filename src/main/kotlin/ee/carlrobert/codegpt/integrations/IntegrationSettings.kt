package ee.carlrobert.codegpt.integrations

import com.intellij.openapi.components.BaseState
import com.intellij.openapi.components.RoamingType
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.SimplePersistentStateComponent
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import ee.carlrobert.codegpt.credentials.CredentialsStore.CredentialKey

internal enum class IntegrationProvider(val label: String, val scopeExample: String) {
    BITBUCKET("Bitbucket", "PROJECT/repository"),
    CONFLUENCE("Confluence", "SPACE"),
    GITHUB("GitHub", "owner/repository"),
    GITLAB("GitLab", "group/project");

    val supportsDiscovery: Boolean get() = this == BITBUCKET || this == CONFLUENCE

    val credentialKey: CredentialKey
        get() = CredentialKey.InternalIntegration(name)

    override fun toString(): String = label
}

internal data class ScopeFilters(val allow: String = "", val deny: String = "") {
    private fun keys(value: String) = value.split(',').map { it.trim() }.filter { it.isNotEmpty() }
    fun validate(provider: IntegrationProvider) {
        for (value in listOf(allow, deny)) {
            require(value.length <= 8192)
            keys(value).forEach { IntegrationPolicy.validateScope(provider, it) }
            require(value.isBlank() || keys(value).isNotEmpty())
        }
    }

    fun accepts(key: String): Boolean {
        val allowed = keys(allow)
        return keys(deny).none { it.equals(key, true) } && (allowed.isEmpty() || key in allowed)
    }
}

internal data class IntegrationConnection(
    val enabled: Boolean = false,
    val baseUrl: String = "",
    val scope: String = "",
    val readResource: Boolean = true,
    val searchSpace: Boolean = true,
    val readDiff: Boolean = true,
    val searchRepositories: Boolean = false,
    val askCreate: Boolean = true,
    val askComment: Boolean = true,
    val filters: ScopeFilters = ScopeFilters()
) {
    fun bindingSnapshot(): String = if (filters == ScopeFilters())
        toString().removeSuffix(", filters=ScopeFilters(allow=, deny=))") + ")" else toString()

    fun allowsRead(provider: IntegrationProvider, search: Boolean): Boolean =
        enabled && when {
            search -> provider == IntegrationProvider.CONFLUENCE && searchSpace
            provider == IntegrationProvider.CONFLUENCE -> readResource
            else -> readResource || readDiff
        }

    fun allowsReview(provider: IntegrationProvider, action: ReviewAction): Boolean =
        enabled && provider != IntegrationProvider.CONFLUENCE && when (action) {
            ReviewAction.CREATE -> askCreate
            ReviewAction.COMMENT -> askComment
        }

    fun allowsAgentSearch(provider: IntegrationProvider) = enabled && when (provider) {
        IntegrationProvider.CONFLUENCE -> searchSpace
        IntegrationProvider.BITBUCKET -> searchRepositories && (scope.isEmpty() || readResource)
        else -> false
    }

    fun canBrowse(provider: IntegrationProvider) =
        enabled && provider == IntegrationProvider.BITBUCKET && scope.isEmpty() && searchRepositories
}

internal class IntegrationConnectionState : BaseState() {
    var enabled by property(false)
    var baseUrl by string()
    var scope by string()
    var readResource by property(true)
    var searchSpace by property(true)

    var diffEnabled by string()
    var searchRepositories by property(false)
    var askCreate by property(true)
    var askComment by property(true)
    var allow by string()
    var deny by string()
    var tokenOrigin by string()
    var tokenBinding by string()

    fun snapshot() = IntegrationConnection(enabled, baseUrl.orEmpty(), scope.orEmpty(), readResource, searchSpace,
        diffEnabled?.toBooleanStrictOrNull() ?: readResource, searchRepositories, askCreate, askComment, ScopeFilters(allow.orEmpty(), deny.orEmpty()))

    fun set(connection: IntegrationConnection) {
        allow = connection.filters.allow
        deny = connection.filters.deny
        enabled = connection.enabled
        baseUrl = connection.baseUrl.takeIf(String::isNotEmpty)
        scope = connection.scope.takeIf(String::isNotEmpty)
        readResource = connection.readResource
        searchSpace = connection.searchSpace
        diffEnabled = connection.readDiff.toString()
        searchRepositories = connection.searchRepositories
        askCreate = connection.askCreate
        askComment = connection.askComment
    }
}

internal class IntegrationSettingsState : BaseState() {
    var bitbucket by property(IntegrationConnectionState())
    var confluence by property(IntegrationConnectionState())
    var github by property(IntegrationConnectionState())
    var gitlab by property(IntegrationConnectionState())

    operator fun get(provider: IntegrationProvider) = when (provider) {
        IntegrationProvider.BITBUCKET -> bitbucket
        IntegrationProvider.CONFLUENCE -> confluence
        IntegrationProvider.GITHUB -> github
        IntegrationProvider.GITLAB -> gitlab
    }
}

@Service
@State(name = "IntraPilot_Integrations", storages = [Storage("IntraPilot_Integrations.xml", roamingType = RoamingType.DISABLED)])
internal class IntegrationSettings : SimplePersistentStateComponent<IntegrationSettingsState>(IntegrationSettingsState()) {

    @Synchronized
    fun connection(provider: IntegrationProvider): IntegrationConnection = state[provider].snapshot()

    @Synchronized
    fun localBinding(provider: IntegrationProvider, connection: IntegrationConnection): String? {
        val entry = state[provider]
        return entry.tokenBinding?.takeIf { entry.snapshot() == connection && entry.tokenOrigin == connection.baseUrl }
    }

    @Synchronized
    fun save(
        connections: Map<IntegrationProvider, IntegrationConnection>,
        updatedBindings: Map<IntegrationProvider, String?> = emptyMap()
    ) {
        connections.forEach { (provider, connection) ->
            val entry = state[provider]
            if (provider in updatedBindings || entry.baseUrl.orEmpty() != connection.baseUrl) {
                entry.tokenBinding = updatedBindings[provider]
                entry.tokenOrigin = connection.baseUrl.takeIf { entry.tokenBinding != null }
            }
            entry.set(connection)
        }
    }
}
