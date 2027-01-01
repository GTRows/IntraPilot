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

internal data class WikiBinding(val connection: IntegrationConnection, val grant: ApprovedIntegration, val digest: String)

internal fun wikiBinding(project: Project, options: WikiOptions): WikiBinding {
    val connection = service<IntegrationSettings>().connection(IntegrationProvider.CONFLUENCE)
    require(connection.enabled && connection.readResource && connection.scope.isNotBlank())
    val grant = IntegrationPolicy.wiki(connection)
    options.verify(grant)
    return WikiBinding(connection, grant, fingerprint(listOf(project.locationHash, connection, grant.digest,
        grant.credentialVersion, options.features().sortedBy { it.name }).joinToString("\n")))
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
    private val tree = JBCheckBox("Include child pages recursively")
    private val links = JBCheckBox("Follow approved page references in this space")
    private val files = JBCheckBox("Read PDF, Word (.docx) and Excel (.xlsx) attachments")
    private val vision = JBCheckBox("Send PNG and JPEG attachments to the selected internal vision model")
    private val index = JBCheckBox("Keep a project index of page IDs, revisions and hashed keywords")
    private val background = JBCheckBox("Refresh indexed pages every 15 minutes while open, without a model")
    private val review = JBCheckBox("Include Confluence evidence in assigned Bitbucket reviews")
    private val status = JLabel()

    override fun getDisplayName() = "Confluence Research"

    override fun createComponent(): JComponent {
        reset()
        return JBScrollPane(FormBuilder.createFormBuilder()
            .addComponent(JLabel("Configure Confluence Read, a space and managed research grants in Internal Integrations."))
            .addComponent(enabled).addComponent(tree).addComponent(links).addComponent(files).addComponent(vision)
            .addComponent(JLabel("Search pages also enables topic research and title lookup. External links are ignored."))
            .addSeparator().addComponent(index).addComponent(background).addComponent(status)
            .addComponent(JButton("Forget local index").apply { addActionListener {
                library.clear(key)
                project.service<WikiService>().restart()
                updateStatus()
            } })
            .addSeparator().addComponent(review)
            .addComponent(JLabel("After changing review access, confirm the PR Reviewer settings again."))
            .addComponentFillVertically(JPanel(), 0).panel)
    }

    private fun updateStatus() {
        val count = library.index(key,library.get(key)).entries.size
        status.text = "$count pages indexed. " + project.service<WikiService>().status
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
                throw ConfigurationException("Check managed research grants, space, page IDs and Read. Images require attachments. Refresh requires indexing.")
            }
            val grant = binding.grant
            val details = grant.base.toASCIIString() + " / " + grant.scope + " / " + grant.pageIds.size +
                " approved pages\n" + o.features().joinToString() +
                "\nResearch may send excerpts to the selected internal model. The local index contains no page bodies." +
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
