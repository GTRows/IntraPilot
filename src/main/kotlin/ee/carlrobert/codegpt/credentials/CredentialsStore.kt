// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.credentials

import com.intellij.credentialStore.CredentialAttributes
import com.intellij.credentialStore.Credentials
import com.intellij.credentialStore.generateServiceName
import com.intellij.ide.passwordSafe.PasswordSafe
import ee.carlrobert.codegpt.agent.clients.HttpClientProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

object CredentialsStore {
    private val failedBindings = ConcurrentHashMap.newKeySet<String>()

    private fun attributes(key: CredentialKey) =
        CredentialAttributes(generateServiceName("IntraPilot", key.value))

    private fun read(key: CredentialKey): Credentials? = runBlocking(Dispatchers.IO) {
        check(key.value !in failedBindings) { "Credential update must be completed" }
        PasswordSafe.instance.get(attributes(key))
    }

    @JvmStatic
    fun getCredential(keyModel: CredentialKey): String? = read(keyModel)?.password?.toString()
        ?.takeIf { it.isNotEmpty() }

    @Synchronized
    fun setCredential(keyModel: CredentialKey, password: String?) {
        val previous = runBlocking(Dispatchers.IO) { PasswordSafe.instance.get(attributes(keyModel)) }
        if (previous?.password?.toString().orEmpty() == password.orEmpty() && keyModel.value !in failedBindings) return
        failedBindings.add(keyModel.value)
        if (keyModel is CredentialKey.CustomServiceApiKeyById) HttpClientProvider.invalidate()
        runBlocking(Dispatchers.IO) {
            PasswordSafe.instance.set(attributes(keyModel), password?.takeIf { it.isNotEmpty() }?.let {
                Credentials(UUID.randomUUID().toString(), it)
            })
        }
        failedBindings.remove(keyModel.value)
    }

    @Synchronized
    internal fun rotateGrant(key: CredentialKey.InternalIntegration, binding: String, previous: String, next: String) {
        check(key.provider.startsWith("APP-") && getApprovedCredential(key, binding) == previous)
        runBlocking(Dispatchers.IO) { PasswordSafe.instance.set(attributes(key), Credentials(binding, next)) }
    }

    internal fun requireCredentialVersion(serviceId: String, version: String?) {
        val credential = read(CredentialKey.CustomServiceApiKeyById(serviceId))
        check(credential?.userName == version) { "The credential binding has not been approved" }
    }

    internal fun getApprovedCredential(serviceId: String, version: String): String =
        getApprovedCredential(CredentialKey.CustomServiceApiKeyById(serviceId), version)

    internal fun getApprovedCredential(key: CredentialKey, version: String): String {
        val credential = read(key)
        check(credential?.userName == version) { "The credential binding has not been approved" }
        val value = credential.password?.toString()
        check(!value.isNullOrEmpty() && !value.contains('\r') && !value.contains('\n')) { "No approved API key is available" }
        return value
    }

    internal fun bindingId(key: CredentialKey): String? = read(key)?.userName

    fun isCredentialSet(keyModel: CredentialKey): Boolean = !getCredential(keyModel).isNullOrEmpty()

    sealed class CredentialKey {
        abstract val value: String
        data class InternalIntegration(val provider: String) : CredentialKey() {
            override val value: String = "INTERNAL_INTEGRATION:$provider"
        }

        data class CustomServiceApiKeyById(val id: String) : CredentialKey() {
            override val value: String = "CUSTOM_SERVICE_API_KEY_ID:$id"
        }
    }
}
