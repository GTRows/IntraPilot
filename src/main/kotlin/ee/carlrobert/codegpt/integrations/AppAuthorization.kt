package ee.carlrobert.codegpt.integrations

import ee.carlrobert.codegpt.credentials.CredentialsStore
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

@Serializable
internal data class AppAuthorization(val tokenUrl: String, val client: String, val scope: String,
                                     val authorizeUrl: String = "", val redirect: String = "") {
    val interactive get() = authorizeUrl.isNotEmpty()

    fun validate() {
        fun endpoint(text: String) = IntegrationPolicy.parseBase(text).also {
            require(it.toASCIIString() == text && it.path.length > 1)
        }
        val issuer = endpoint(tokenUrl)
        require(client.length in 1..256 && client.all { it in '!'..'~' })
        require(scope.length <= 512 && scope.all { it in ' '..'~' && it != '"' && it != '\\' })
        if (interactive) {
            require(endpoint(authorizeUrl).authority == issuer.authority && authorizeUrl != tokenUrl)
            endpoint(redirect)
        } else require(redirect.isEmpty())
    }

    private fun form(vararg fields: Pair<String, String>) = fields.joinToString("&") {
        it.first + "=" + URLEncoder.encode(it.second, Charsets.UTF_8)
    }

    private fun scopes() = if (scope.isEmpty()) "" else "&" + form("scope" to scope)

    fun serviceForm(): String {
        validate()
        require(!interactive)
        return "grant_type=client_credentials" + scopes()
    }

    fun basic(secret: String): String {
        require(!interactive && secret.length in 8..4096 && secret.all { it in '!'..'~' })
        val text = listOf(client, secret).joinToString(":") { URLEncoder.encode(it, Charsets.UTF_8) }
        return Base64.getEncoder().encodeToString(text.toByteArray())
    }

    inner class Login {
        private fun encode(bytes: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        private fun nonce() = encode(ByteArray(32).also { SecureRandom().nextBytes(it) })
        private val state = nonce()
        private val verifier = nonce()
        private val challenge = encode(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray()))
        private var used = false

        init { validate(); require(interactive) }

        val link = authorizeUrl + "?" + form("response_type" to "code", "client_id" to client,
            "redirect_uri" to redirect, "state" to state, "code_challenge_method" to "S256",
            "code_challenge" to challenge) + scopes()

        fun exchange(callback: String): String {
            require(!used && callback.length <= 8192 && callback.substringBefore('?') == redirect)
            val uri = URI(callback)
            require(uri.rawFragment == null)
            val fields = requireNotNull(uri.rawQuery).split('&').associate {
                it.substringBefore('=') to URLDecoder.decode(it.substringAfter('=', ""), Charsets.UTF_8)
            }
            require(fields.size == uri.rawQuery.split('&').size && fields["state"] == state && "error" !in fields)
            val code = requireNotNull(fields["code"])
            require(code.isNotBlank() && code.none(Char::isISOControl))
            used = true
            return form("grant_type" to "authorization_code", "client_id" to client, "code" to code,
                "redirect_uri" to redirect, "code_verifier" to verifier)
        }
    }

    class Grant(val access: String, val refresh: String, val expires: Long) {
        fun store() = IntegrationPolicy.mapper.writeValueAsString(listOf(access, refresh, expires.toString()))
    }

    fun grant(bytes: ByteArray, previous: String = "", now: Long = System.currentTimeMillis()): Grant {
        require(bytes.size in 2..32768)
        val node = IntegrationPolicy.mapper.readTree(bytes)
        require(node.path("token_type").asText().equals("Bearer", true))
        fun value(key: String): String {
            val token = requireNotNull(node.path(key).textValue())
            require(token.length in 8..8192 && token.all { it in '!'..'~' })
            return token
        }
        val seconds = if (!node.has("expires_in")) 300L else node.path("expires_in").asText().toLong()
        require(seconds in 1..31536000)
        return Grant(value("access_token"), if (node.has("refresh_token")) value("refresh_token") else previous,
            now + seconds * 1000)
    }

    suspend fun access(app: NamedApp, verify: () -> Unit): String = exchangeLock.withLock {
        validate()
        verify()
        val secret = CredentialsStore.getApprovedCredential(app.credential, app.binding)
        if (!interactive) {
            val bytes = IntegrationReader.exchange(this, serviceForm(), basic(secret), verify)
            return@withLock grant(bytes).access
        }
        val saved = IntegrationPolicy.mapper.readTree(secret)
        require(saved.isArray && saved.size() == 3)
        if (saved[2].asLong() > System.currentTimeMillis() + 15000) return@withLock saved[0].asText()
        val refresh = saved[1].asText()
        require(refresh.isNotBlank())
        val body = form("grant_type" to "refresh_token", "client_id" to client, "refresh_token" to refresh)
        val next = grant(IntegrationReader.exchange(this, body, null, verify), refresh)
        verify()
        CredentialsStore.rotateGrant(app.credential, app.binding, secret, next.store())
        next.access
    }

    private companion object { val exchangeLock = Mutex() }
}
