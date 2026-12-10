package ee.carlrobert.codegpt.integrations

import com.intellij.openapi.components.service
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.UIUtil
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import javax.swing.JCheckBox
import javax.swing.JPasswordField
import javax.swing.JTabbedPane

class IntegrationsConfigurableTest : BasePlatformTestCase() {
    fun testAllProvidersStartOffAndBlankAndApplyAndResetAreIndependent() {
        val settings = service<IntegrationSettings>()
        val original = IntegrationProvider.entries.associateWith(settings::connection)
        settings.save(IntegrationProvider.entries.associateWith { IntegrationConnection() })
        val configurable = IntegrationsConfigurable()
        try {
            val tabs = configurable.createComponent() as JTabbedPane
            assertEquals(listOf("Bitbucket", "Confluence", "GitHub", "GitLab"),
                (0 until tabs.tabCount).map(tabs::getTitleAt))
            assertFalse(IntegrationContextAction().enabled)
            for (index in 0 until tabs.tabCount) {
                assertTrue(UIUtil.uiTraverser(tabs.getComponentAt(index)).filter(JBTextField::class.java).all { it.text.isEmpty() })
                assertTrue(UIUtil.uiTraverser(tabs.getComponentAt(index)).filter(JPasswordField::class.java).all { it.password.isEmpty() })
                assertTrue(UIUtil.uiTraverser(tabs.getComponentAt(index)).filter(JCheckBox::class.java)
                    .none { it.isEnabled && it.isSelected })
            }
            val github = tabs.getComponentAt(2)
            val fields = UIUtil.uiTraverser(github).filter(JBTextField::class.java).toList()
            fields[0].text = "https://fixture.internal.example"
            fields[1].text = "team/repo"
            UIUtil.uiTraverser(github).filter(JCheckBox::class.java).single { it.text == "Enable GitHub" }.isSelected = true
            assertTrue(configurable.isModified)
            assertFalse(settings.connection(IntegrationProvider.GITHUB).enabled)
            configurable.apply()
            assertTrue(IntegrationContextAction().enabled)
            assertEquals(IntegrationConnection(true, "https://fixture.internal.example", "team/repo"),
                settings.connection(IntegrationProvider.GITHUB))
            for (provider in IntegrationProvider.entries.filterNot { it == IntegrationProvider.GITHUB }) {
                assertEquals(IntegrationConnection(), settings.connection(provider))
            }
            fields[1].text = "discard/repo"
            configurable.reset()
            assertEquals("team/repo", fields[1].text)
            assertFalse(configurable.isModified)
        } finally {
            configurable.disposeUIResources()
            settings.save(original)
        }
    }

    fun testConfluenceReadAndSearchCanBeSelectedSeparately() {
        val settings = service<IntegrationSettings>()
        val provider = IntegrationProvider.CONFLUENCE
        val original = settings.connection(provider)
        val configurable = IntegrationsConfigurable()
        try {
            settings.save(mapOf(provider to IntegrationConnection(true, "https://fixture.internal.example", "DOCS")))
            val tabs = configurable.createComponent() as JTabbedPane
            val permissions = UIUtil.uiTraverser(tabs.getComponentAt(1)).filter(JCheckBox::class.java).toList()
            permissions.single { it.text == "Read approved pages" }.isSelected = false
            assertTrue(configurable.isModified)
            configurable.apply()
            val saved = settings.connection(provider)
            assertFalse(saved.allowsRead(provider, false))
            assertTrue(saved.allowsRead(provider, true))
            val error = runCatching {
                runBlocking { IntegrationReader.preview(provider, "1", search = false) }
            }.exceptionOrNull()
            assertEquals("This integration action is disabled", error?.message)
        } finally {
            configurable.disposeUIResources()
            settings.save(mapOf(provider to original))
        }
    }
}
