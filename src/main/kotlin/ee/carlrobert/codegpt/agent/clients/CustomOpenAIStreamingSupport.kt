package ee.carlrobert.codegpt.agent.clients

import com.intellij.openapi.components.service
import ee.carlrobert.codegpt.settings.models.ModelSelection
import ee.carlrobert.codegpt.settings.service.custom.CustomServicesSettings

internal fun shouldStreamCustomOpenAI(selection: ModelSelection): Boolean =
    service<CustomServicesSettings>().state.services.singleOrNull { it.id == selection.serviceId }
        ?.chatCompletionSettings?.shouldStream() == true
