// Modified by the IntraPilot contributors.

package ee.carlrobert.codegpt.settings.service

import com.intellij.ui.TitledSeparator
import com.intellij.util.ui.FormBuilder
import ee.carlrobert.codegpt.CodeGPTBundle
import ee.carlrobert.codegpt.integrations.IntegrationsConfigurable
import ee.carlrobert.codegpt.settings.SettingsNavigation
import ee.carlrobert.codegpt.settings.service.custom.CustomServiceConfigurable
import javax.swing.JPanel

class ServiceConfigurableComponent {

    fun getPanel(): JPanel {
        val form = FormBuilder.createFormBuilder()
            .setVerticalGap(6)
            .addComponent(TitledSeparator(CodeGPTBundle.get("settings.home.modelSetup")))
        SettingsNavigation.addPage(
            form, CodeGPTBundle.get("settings.navigation.modelServer"),
            CodeGPTBundle.get("settings.home.modelServerHelp"), CustomServiceConfigurable::class.java
        )
        SettingsNavigation.addPage(
            form, "Internal Integrations", "Configure approved Bitbucket, Confluence, GitHub, and GitLab connections.",
            IntegrationsConfigurable::class.java
        )
        return form.addComponentFillVertically(JPanel(), 0).panel
    }
}
