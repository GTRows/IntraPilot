package ee.carlrobert.codegpt.settings.service.custom.form

import com.intellij.ui.components.JBLabel
import ee.carlrobert.codegpt.CodeGPTBundle
import ee.carlrobert.codegpt.completions.CancellableRequest
import ee.carlrobert.codegpt.completions.CompletionError
import ee.carlrobert.codegpt.completions.CompletionStreamEventListener
import javax.swing.JButton
import javax.swing.SwingUtilities

internal class ConnectionTestControl {
    private val label = CodeGPTBundle.get("settingsConfigurable.service.custom.openai.testConnection.label")
    val button = JButton(label)
    val status = JBLabel()
    private var activeTest: Listener? = null

    fun start(request: (CompletionStreamEventListener) -> CancellableRequest) {
        val listener = Listener()
        activeTest = listener
        status.text = CodeGPTBundle.get("ui.connection.testingTheApprovedConnection")
        button.text = "Cancel Test"
        try {
            listener.request = request(listener)
        } catch (error: Exception) {
            listener.onError(CompletionError("Connection test could not start"), error)
        }
    }

    fun cancel(): Boolean {
        if (activeTest == null) return false
        clear()
        status.text = CodeGPTBundle.get("ui.connection.testCanceled")
        return true
    }

    fun clear() {
        val previous = activeTest
        activeTest = null
        previous?.request?.cancel()
        status.text = ""
        button.text = label
    }

    private inner class Listener : CompletionStreamEventListener {
        var request: CancellableRequest? = null

        private fun finish(text: String) {
            SwingUtilities.invokeLater {
                if (activeTest !== this) return@invokeLater
                activeTest = null
                status.text = text
                button.text = label
            }
        }

        override fun onMessage(message: String) = Unit

        override fun onError(error: CompletionError, ex: Throwable) {
            val statusCode = error.code?.toIntOrNull()?.takeIf { it in 300..599 }
            val key = when {
                error.code == "approvalMissing" -> "ui.connection.diagnostics.approvalMissing"
                error.code == "invalidSetupEndpoint" -> "ui.connection.diagnostics.invalidSetupEndpoint"
                error.code == "privateAddressRequired" -> "ui.connection.diagnostics.privateAddressRequired"
                error.code == "approval" -> "ui.connection.diagnostics.approval"
                error.code == "credentials" -> "ui.connection.diagnostics.binding"
                error.code in setOf("certificate", "tls", "dns", "timeout", "connect", "client", "response") ->
                    "ui.connection.diagnostics.${error.code}"
                statusCode != null && statusCode in 300..399 -> "ui.connection.diagnostics.redirect"
                statusCode == 401 || statusCode == 403 -> "ui.connection.diagnostics.authentication"
                statusCode != null -> "ui.connection.diagnostics.http"
                else -> "ui.connection.diagnostics.request"
            }
            finish(CodeGPTBundle.get(key, statusCode ?: ""))
        }

        override fun onComplete(messageBuilder: StringBuilder) =
            finish(if (messageBuilder.isNotBlank()) "The model responded."
            else "The server returned an empty model response.")

        override fun onCancelled(messageBuilder: StringBuilder) = finish(CodeGPTBundle.get("ui.connection.testCanceled"))
    }
}
