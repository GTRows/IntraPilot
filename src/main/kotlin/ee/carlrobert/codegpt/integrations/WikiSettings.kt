package ee.carlrobert.codegpt.integrations

import com.intellij.openapi.components.*
import com.intellij.openapi.options.Configurable
import com.intellij.openapi.options.ConfigurationException
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.FormBuilder
import javax.swing.*

internal class WikiScopeProblem : IllegalStateException()

internal data class WikiBinding(val connection: IntegrationConnection, val grants: List<ApprovedIntegration>, val digest: String) {
    val summary get() = grants.first().base.toASCIIString() + " / " + grants.joinToString { it.scope } +
        " (" + grants.sumOf { it.pageIds.size } + " pages, " + grants.sumOf { it.treeRootIds.size } + " subtree roots)"
}

internal fun wikiBinding(project: Project, options: WikiOptions): WikiBinding = try {
    val connection = service<IntegrationSettings>().connection(IntegrationProvider.CONFLUENCE)
    require(connection.enabled && connection.readResource)
    val grants = IntegrationPolicy.wiki(connection)
    grants.forEach(options::verify)
    val grant = grants.first()
    WikiBinding(connection, grants, fingerprint(listOf(project.locationHash, connection, grant.digest,
        grant.credentialVersion, options.features().sortedBy { it.name }).joinToString("\n")))
} catch (cancelled: java.util.concurrent.CancellationException) {
    throw cancelled
} catch (_: Exception) {
    throw WikiScopeProblem()
}

@Service
@State(name = "IntraPilotWiki", storages = [Storage("IntraPilotWiki.xml", roamingType = RoamingType.DISABLED)])
internal class WikiLibrary : SimplePersistentStateComponent<WikiLibrary.Data>(Data()) {
    class Data : BaseState() {
        var options by map<String,String>()
        var indexes by map<String,String>()
    }

    private val mapper get() = IntegrationPolicy.mapper
    private val revisions = mutableMapOf<String,Long>()

    @Synchronized fun get(key: String) = state.options[key]?.let {
        mapper.readValue(it, WikiOptions::class.java)
    } ?: WikiOptions()

    @Synchronized fun revision(key: String) = revisions[key] ?: 0L

    @Synchronized fun clear(key: String) {
        revisions[key] = revision(key) + 1
        state.indexes = state.indexes.toMutableMap().apply { remove(key) }
    }

    @Synchronized fun save(key: String, options: WikiOptions) {
        if (get(key) != options) clear(key)
        state.options = state.options.toMutableMap().apply { put(key,mapper.writeValueAsString(options)) }
    }

    @Synchronized fun index(key: String, options: WikiOptions): WikiIndex {
        if (!options.enabled || !options.index || options != get(key)) return WikiIndex()
        return state.indexes[key]?.let { mapper.readValue(it,WikiIndex::class.java) } ?: WikiIndex()
    }

    @Synchronized fun remember(key: String, options: WikiOptions, revision: Long, data: WikiIndex) {
        check(options.enabled && options.index && get(key) == options && revision == revision(key))
        state.indexes = state.indexes.toMutableMap().apply { put(key,mapper.writeValueAsString(data)) }
    }
}

class WikiConfigurable(private val project: Project) : Configurable {
    private val library get() = service<WikiLibrary>()
    private val key get() = project.locationHash
    private val enabled = JBCheckBox("Research approved Confluence pages in Agent")
    private val tree = JBCheckBox("Include children and descendants under approved roots")
    private val links = JBCheckBox("Follow approved references within each space")
    private val files = JBCheckBox("Read PDF, Word (.docx) and Excel (.xlsx) attachments")
    private val vision = JBCheckBox("Send PNG and JPEG attachments to the selected internal vision model")
    private val index = JBCheckBox("Keep a project index and resume tree scans across sessions")
    private val background = JBCheckBox("Refresh indexed pages every 15 minutes while open, without a model")
    private val review = JBCheckBox("Include Confluence evidence in assigned Bitbucket reviews")
    private val status = JLabel()

    override fun getDisplayName() = "Confluence Research"

    override fun createComponent(): JComponent {
        reset()
        val panel = FormBuilder.createFormBuilder()
            .addComponent(JLabel("Enable Read in Internal Integrations. Leave Space key blank for approved spaces."))
            .addComponent(enabled).addComponent(tree).addComponent(links).addComponent(files).addComponent(vision)
            .addComponent(JLabel("Paste up to 8 roots in Agent. Enable Search pages for title links."))
            .addComponent(JLabel("Managed subtree scans skip references and files. Resend the roots to continue."))
            .addSeparator().addComponent(index).addComponent(background).addComponent(status)
            .addComponent(JButton("Forget index and tree progress").apply { addActionListener {
                library.clear(key)
                project.service<WikiService>().restart()
                updateStatus()
            } })
            .addSeparator().addComponent(review)
            .addComponent(JLabel("After changing review access, confirm the PR Reviewer settings again."))
            .addComponentFillVertically(JPanel(), 0).panel
        panel.border = com.intellij.util.ui.JBUI.Borders.empty(10)
        return JBScrollPane(panel)
    }

    private fun updateStatus() {
        val data = library.index(key, library.get(key))
        val progress = project.service<WikiService>().status
        status.text = "Indexed pages: ${data.entries.size}    Paused scans: ${data.walks.size}"
        status.toolTipText = progress.takeIf { it.isNotBlank() }
    }

    override fun reset() {
        val o = library.get(key)
        enabled.isSelected = o.enabled
        tree.isSelected = o.tree
        links.isSelected = o.links
        files.isSelected = o.files
        vision.isSelected = o.vision
        index.isSelected = o.index
        background.isSelected = o.background
        review.isSelected = o.review
        updateStatus()
    }

    private fun value() = WikiOptions(enabled.isSelected,tree.isSelected,links.isSelected,files.isSelected,
        vision.isSelected,index.isSelected,background.isSelected,review.isSelected)

    override fun isModified() = library.get(key).copy(binding = "") != value()

    override fun apply() {
        val o = value()
        if (o.enabled) {
            val binding = try { wikiBinding(project,o) } catch (_: Exception) {
                throw ConfigurationException("Check Read, managed page IDs, tree roots and grants for each selected space. Check credential and address consistency. Images require attachments. Refresh requires indexing.")
            }
            val details = binding.summary + "\n" + o.features().joinToString() +
                "\nResearch may send excerpts to the selected internal model. The local index keeps IDs, versions, hashed keywords and traversal progress, without bodies." +
                if (o.vision) "\nImage evidence will be sent to the selected vision model." else ""
            if (Messages.showOkCancelDialog(project, details, "Enable Confluence Research", "Enable", "Cancel",
                    Messages.getWarningIcon()) != Messages.OK) throw ConfigurationException("Settings unchanged.")
            o.binding = binding.digest
        }
        library.save(key,o)
        project.service<WikiService>().restart()
        updateStatus()
    }
}
