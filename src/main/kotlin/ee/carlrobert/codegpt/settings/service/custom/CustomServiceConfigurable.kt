// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.settings.service.custom

import com.intellij.openapi.components.service
import com.intellij.openapi.options.Configurable
import ee.carlrobert.codegpt.CodeGPTBundle
import ee.carlrobert.codegpt.settings.models.ModelSettings
import ee.carlrobert.codegpt.settings.service.custom.form.CustomServiceForm
import ee.carlrobert.codegpt.util.coroutines.EdtDispatchers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import javax.swing.JComponent

class CustomServiceConfigurable : Configurable {

    private var coroutineScope: CoroutineScope? = null
    private lateinit var component: CustomServiceForm

    override fun getDisplayName(): String {
        return CodeGPTBundle.get("settings.navigation.modelServer")
    }

    override fun createComponent(): JComponent {
        val scope = CoroutineScope(SupervisorJob() + EdtDispatchers.Default)
        coroutineScope = scope
        component = CustomServiceForm(service<CustomServicesSettings>(), scope)
        return component.getForm()
    }

    override fun isModified(): Boolean = component.isModified()

    override fun apply() {
        component.applyChanges()
        ModelSettings.getInstance()
            .syncWithAvailableCustomOpenAIModels(component.getSelectedServiceId())
    }

    override fun reset() {
        component.resetForm()
    }

    override fun disposeUIResources() {
        if (::component.isInitialized) component.dispose()
        coroutineScope?.cancel()
        coroutineScope = null
    }
}
