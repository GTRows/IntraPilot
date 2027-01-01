package ee.carlrobert.codegpt.integrations

import com.intellij.openapi.components.service
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.UIUtil
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import ee.carlrobert.codegpt.credentials.CredentialsStore
import com.intellij.util.xmlb.XmlSerializer
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JPasswordField
import javax.swing.JTabbedPane

class IntegrationsConfigurableTest : BasePlatformTestCase() {
    fun testAllProvidersStartOffAndBlankAndApplyAndResetAreIndependent() {
        val settings = service<IntegrationSettings>()
        val original = IntegrationProvider.entries.associateWith(settings::connection)
        settings.save(IntegrationProvider.entries.associateWith { IntegrationConnection() })
        val configurable = IntegrationsConfigurable(project)
        try {
            val tabs = configurable.createComponent() as JTabbedPane
            assertEquals(listOf("Bitbucket", "Confluence", "GitHub", "GitLab", "Other"),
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

    fun testUrlAndTokenSaveWithoutRepositoryOrSpaceAndChangesCannotReuseTheToken() {
        val settings = service<IntegrationSettings>()
        val original = settings.state
        val providers = listOf(IntegrationProvider.BITBUCKET, IntegrationProvider.CONFLUENCE)
        val configurable = IntegrationsConfigurable(project)
        val secret = java.util.UUID.randomUUID().toString()
        check(providers.all { CredentialsStore.bindingId(it.credentialKey) == null })
        try {
            settings.loadState(IntegrationSettingsState())
            val tabs = configurable.createComponent() as JTabbedPane
            providers.forEachIndexed { index, provider ->
                val ui = UIUtil.uiTraverser(tabs.getComponentAt(index))
                ui.filter(JBTextField::class.java).toList().first().text = "https://fixture.internal.example/service/"
                ui.filter(JPasswordField::class.java).toList().single().text = "Bearer $secret"
                val toggles = ui.filter(JCheckBox::class.java).toList()
                toggles.single { it.text == "Enable " + provider.label }.isSelected = true
                if (index == 0) {
                    toggles.single { it.text == "Read diffs" }.isSelected = false
                    toggles.single { it.text.startsWith("Search repositories") }.isSelected = true
                }
                ui.filter(JButton::class.java).single { it.text == "Test Connection" }.doClick()
            }
            configurable.apply()
            assertFalse(configurable.isModified)
            val xml = XmlSerializer.serialize(settings.state)
            assertFalse(com.intellij.openapi.util.JDOMUtil.writeElement(xml).contains(secret))
            val restored = XmlSerializer.deserialize(xml, IntegrationSettingsState::class.java)
            settings.loadState(restored)
            for (provider in providers) {
                val connection = settings.connection(provider)
                assertTrue(connection.enabled && connection.scope.isEmpty())
                assertEquals("https://fixture.internal.example/service", connection.baseUrl)
                val binding = requireNotNull(settings.localBinding(provider, connection))
                assertTrue(secret == CredentialsStore.getApprovedCredential(provider.credentialKey, binding))
                if (provider == IntegrationProvider.BITBUCKET) {
                    assertTrue(connection.readResource && !connection.readDiff && connection.canBrowse(provider))
                }
            }
            UIUtil.uiTraverser(tabs.getComponentAt(0)).filter(JBTextField::class.java).toList().first().text =
                "https://other.internal.example"
            org.junit.Assert.assertThrows(com.intellij.openapi.options.ConfigurationException::class.java) {
                configurable.apply()
            }
            assertEquals("https://fixture.internal.example/service", settings.connection(providers.first()).baseUrl)
        } finally {
            configurable.disposeUIResources()
            providers.forEach { CredentialsStore.setCredential(it.credentialKey, null) }
            settings.loadState(original)
        }
    }

    fun testResearchAndTokenApplyTogetherWithNoManagedList() {
        val settings = service<IntegrationSettings>()
        val wiki = service<WikiLibrary>()
        val original = settings.state
        val previous = wiki.state
        val provider = IntegrationProvider.CONFLUENCE
        val form = IntegrationsConfigurable(project)
        check(CredentialsStore.bindingId(provider.credentialKey) == null)
        try {
            settings.loadState(IntegrationSettingsState())
            wiki.loadState(WikiLibrary.Data())
            val tabs = form.createComponent() as JTabbedPane
            val ui = UIUtil.uiTraverser(tabs.getComponentAt(1))
            ui.filter(JBTextField::class.java).toList().first().text = "https://docs.invalid/wiki"
            ui.filter(JPasswordField::class.java).toList().single().text = java.util.UUID.randomUUID().toString()
            val boxes = ui.filter(JCheckBox::class.java).toList()
            boxes.single { it.text == "Enable Confluence" }.isSelected = true
            boxes.single { it.text.startsWith("Research approved") }.isSelected = true
            com.intellij.openapi.ui.TestDialogManager.setTestDialog({ com.intellij.openapi.ui.Messages.OK },testRootDisposable)
            form.apply()
            assertFalse(form.isModified)
            val o = wikiOptions(project)
            assertTrue(o.enabled && !o.tree && !o.review)
            assertEquals(o.binding,wikiBinding(project,o).digest)
            assertTrue(wikiBinding(project,o).grants.single().local)
            boxes.single { it.text.startsWith("Include children") }.isSelected = true
            form.apply()
            assertTrue(wikiOptions(project).tree)
        } finally {
            form.disposeUIResources()
            CredentialsStore.setCredential(provider.credentialKey,null)
            settings.loadState(original)
            wiki.loadState(previous)
        }
    }

    fun testCustomSiteFromSettingsThroughApprovalAndSyntheticPreview() {
        val form = IntegrationsConfigurable(project)
        val store = project.service<ReadSites>()
        val library = service<SiteLibrary>()
        val original = library.state
        try {
            library.loadState(SiteLibrary.Data())
            val tabs = form.createComponent() as JTabbedPane
            val ui = UIUtil.uiTraverser(tabs.getComponentAt(4))
            ui.filter(JButton::class.java).single { it.text == "Add site" }.doClick()
            val base = "https://docs.invalid/approved"
            ui.filter(JBTextField::class.java).first { it.isEditable }.text = base
            form.apply()
            val saved = store.sites().single()
            var calls = 0
            val resolve = { host: String ->
                calls++
                assertEquals("docs.invalid",host)
                listOf(java.net.InetAddress.getByAddress(byteArrayOf(11,22,33,4)))
            }
            assertTrue(runCatching { store.grant(saved,guard = {},resolve = resolve) }.isFailure)
            assertEquals(0,calls)
            store.approve(saved,"")
            val grant = store.grant(saved,guard = {},resolve = resolve)
            assertEquals(1,calls)
            assertEquals("$base/guide",grant.site.target("$base/guide").toString())
            assertTrue(IntegrationReader.siteExcerpt(saved,"<p>Example</p>".toByteArray(),"").contains("Example"))
            assertEquals(grant,store.grant(saved,grant,{},resolve))
            store.save(emptyList())
            assertTrue(runCatching { store.grant(saved,grant,{},resolve) }.isFailure)
            assertEquals(1,calls)
        } finally {
            form.disposeUIResources()
            library.loadState(original)
        }
    }

    fun testReviewPermissionsAreSeparatePersistedAndNeverOfferedForConfluence() {
        val settings = service<IntegrationSettings>()
        val previous = settings.state
        val configurable = IntegrationsConfigurable(project)
        val provider = IntegrationProvider.BITBUCKET
        try {
            settings.loadState(IntegrationSettingsState())
            settings.save(mapOf(provider to IntegrationConnection(true, "https://fixture.internal.example", "TEAM/repo")))
            val tabs = configurable.createComponent() as JTabbedPane
            fun asks(index: Int) = UIUtil.uiTraverser(tabs.getComponentAt(index))
                .filter(JCheckBox::class.java).toList().filter { it.text.endsWith("(ask every time)") }
            assertTrue(asks(1).isEmpty())
            assertEquals(2, asks(0).size)
            assertTrue(asks(0).all { it.isSelected && it.isEnabled })
            asks(0).first().isSelected = false
            configurable.apply()
            val restored = XmlSerializer.deserialize(XmlSerializer.serialize(settings.state), IntegrationSettingsState::class.java)
            settings.loadState(restored)
            assertFalse(settings.connection(provider).allowsReview(provider, ReviewAction.CREATE))
            assertTrue(settings.connection(provider).allowsReview(provider, ReviewAction.COMMENT))
            assertTrue(settings.connection(provider).readResource)
            asks(0).last().isSelected = false
            configurable.apply()
            assertFalse(ReviewRequests.enabled())
            assertFalse(ee.carlrobert.codegpt.agent.AgentRunMode.PLAN.allowsTool("PullRequest"))
        } finally {
            configurable.disposeUIResources()
            settings.loadState(previous)
        }
    }

    fun testLegacyDisabledReadsDoNotGainDiffAccess() {
        val legacy = IntegrationConnectionState().apply { enabled = true; readResource = false }
        assertFalse(legacy.snapshot().allowsRead(IntegrationProvider.BITBUCKET, false))
        assertFalse(legacy.snapshot().canBrowse(IntegrationProvider.BITBUCKET))
    }

    fun testConfluenceReadAndSearchCanBeSelectedSeparately() {
        val settings = service<IntegrationSettings>()
        val provider = IntegrationProvider.CONFLUENCE
        val original = settings.connection(provider)
        val configurable = IntegrationsConfigurable(project)
        try {
            settings.save(mapOf(provider to IntegrationConnection(true, "https://fixture.internal.example", "DOCS")))
            val tabs = configurable.createComponent() as JTabbedPane
            val permissions = UIUtil.uiTraverser(tabs.getComponentAt(1)).filter(JCheckBox::class.java).toList()
            permissions.single { it.text == "Read pages" }.isSelected = false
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

    fun testReviewerSettingsAndReviewDraftsAreSeparateFromPostApproval() {
        val settings = PrReviewConfigurable(project)
        val panel = settings.createComponent()
        assertFalse(settings.isModified)
        val toggles = UIUtil.uiTraverser(panel).filter(JCheckBox::class.java).toList()
        val verify = toggles.single { it.text.startsWith("Verify findings") }
        verify.doClick(0)
        assertTrue(settings.isModified)
        settings.reset()
        assertFalse(settings.isModified)
        val snapshot = PrSnapshot(IntegrationConnection(true, "https://fixture.internal.example", "TEAM/repo"),
            "TEAM/repo", "9", "a".repeat(40), "b".repeat(40), "", """
                diff --git a/file.kt b/file.kt
                --- a/file.kt
                +++ b/file.kt
                @@ -1 +1 @@
                -before
                +after
            """.trimIndent(), "binding", "")
        val line = snapshot.patch.parts.single().lines.getValue(2)
        val issue = Issue(line, Severity.HIGH, "Guard", "Input", "Evidence", "Fix", "Logic")
        val report = ReviewReport(listOf(issue), emptyMap(), emptyList(), listOf("Boundary test"), 1, emptyList(), emptySet())
        fun drafts(canPost: Boolean, baseline: ReviewBaseline): List<CommentDraft> {
            val dialog = PrReviewDialog(project, snapshot, report, ReviewOptions(), baseline, canPost)
            return try {
                val prepared = dialog.drafts()
                if (prepared.size == 2) {
                    val dismiss = dialog.dismissControls.getValue(issue)
                    assertTrue(javax.swing.SwingUtilities.isDescendingFrom(dismiss, dialog.reviewPanel))
                    assertEquals("Dismiss finding", dismiss.text)
                    dismiss.doClick(0)
                    assertEquals(1, dialog.drafts().size)
                    assertFalse(dialog.drafts().single().text.contains("Guard"))
                }
                prepared
            } finally {
                dialog.close(com.intellij.openapi.ui.DialogWrapper.CANCEL_EXIT_CODE)
            }
        }
        val selected = drafts(true, ReviewBaseline())
        assertEquals(2, selected.size)
        assertEquals(line, selected.first().line)
        assertTrue(selected.first().text.contains("Evidence"))
        assertNull(selected.last().line)
        assertTrue(selected.last().text.contains("Boundary test"))
        assertTrue(drafts(false, ReviewBaseline()).isEmpty())
        val baseline = report.saved(snapshot.head, selected.map { it.key })
        assertTrue(drafts(true, baseline).isEmpty())
        val store = ReviewStore()
        store.save(project, ReviewOptions(knowledge = "docs/knowledge"))
        store.remember(snapshot.identity, baseline)
        val xml = XmlSerializer.serialize(store.state)
        val restored = ReviewStore()
        restored.loadState(XmlSerializer.deserialize(xml, ReviewStore.Data::class.java))
        assertEquals(baseline, restored.baseline(snapshot.identity))
        assertEquals("docs/knowledge", restored.options(project).knowledge)
    }

    fun testKnowledgeReviewReadsOnlyIndexAndRelevantPage() {
        val root = java.nio.file.Files.createDirectories(java.nio.file.Path.of(requireNotNull(project.basePath)))
        val folder = java.nio.file.Files.createTempDirectory(root, "review-knowledge")
        folder.toFile().deleteOnExit()
        fun fixture(name: String, text: String) {
            java.nio.file.Files.writeString(folder.resolve(name), text).toFile().deleteOnExit()
        }
        fixture("INDEX.md", "[Controller](controller.md) [Accounting](ledger.md) [Controller](../secret.md)")
        fixture("controller.md", "TARGETED_GUIDELINE")
        fixture("ledger.md", "UNRELATED_PAGE")
        val snapshot = PrSnapshot(IntegrationConnection(true, "https://fixture.internal.example", "TEAM/repo"),
            "TEAM/repo", "7", "a".repeat(40), "b".repeat(40), "", "", "test", "")
        val options = ReviewOptions(knowledge = folder.fileName.toString())
        val access = ReviewAccess(project) { _, _ -> true }
        val context = PrReviewContext(project, snapshot, options, access)
        val part = ReviewPart("ExampleController.java", "+validate()", emptyMap())
        val text = runBlocking { context.collect(part) }
        assertTrue(text.contains("TARGETED_GUIDELINE"))
        assertFalse(text.contains("UNRELATED_PAGE"))
        assertEquals(2, context.inspected.size)
        assertTrue(context.notes.any { it.contains("Local source skipped") })
        val quick = PrReviewContext(project, snapshot, options.copy(depth = ReviewDepth.QUICK), access)
        assertEquals("", runBlocking { quick.collect(part) })
        assertTrue(quick.inspected.isEmpty())
    }
}
